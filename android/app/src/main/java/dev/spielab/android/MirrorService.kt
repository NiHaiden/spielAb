package dev.spielab.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlin.concurrent.thread

/**
 * Captures the screen (MediaProjection → VirtualDisplay → hardware H.264
 * encoder) and, when allowed, app audio (AudioPlaybackCapture), and hands
 * both to the Rust session. Runs as a mediaProjection foreground service.
 */
class MirrorService : Service() {
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            Native.stop()
            return START_NOT_STICKY
        }
        val receiver = (Session.phase as? Phase.Connected)?.receiver
        @Suppress("DEPRECATION")
        val consent = intent.getParcelableExtra<Intent>(EXTRA_CONSENT)
        if (receiver == null || consent == null || running) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Android 14+ requires the foreground service before getMediaProjection.
        startForeground(1, notification(receiver), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        running = true
        Session.error = null
        Session.phase = Phase.Sharing(receiver, live = false)
        val resultCode = intent.getIntExtra(EXTRA_RESULT, 0)
        val audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
        thread(name = "spielab-session") {
            share(receiver, resultCode, consent, Session.quality, Session.buffer, audio)
        }
        return START_NOT_STICKY
    }

    private fun share(
        receiver: Receiver,
        resultCode: Int,
        consent: Intent,
        quality: Quality,
        buffer: PlaybackBuffer,
        audio: Boolean,
    ) {
        var projection: MediaProjection? = null
        var record: AudioRecord? = null
        var codec: MediaCodec? = null
        val workers = mutableListOf<Thread>()
        try {
            val active = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(resultCode, consent)
                ?: error("Screen capture permission was withdrawn")
            projection = active
            active.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() = Native.stop()
                },
                Handler(Looper.getMainLooper()),
            )
            record = if (audio) audioRecord(active) else null
            // Start capture only once the receiver is ready, so session setup
            // does not accumulate stale frames.
            Native.start(quality.width, quality.height, buffer.ordinal, record != null)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(videoFormat(quality), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            // The projection scales the screen into this size, keeping its
            // aspect ratio, so rotation is letterboxed rather than restarted.
            active.createVirtualDisplay(
                "Spielab", quality.width, quality.height, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            )
            workers += thread(name = "spielab-video") { sendVideo(codec) }
            record?.let { workers += thread(name = "spielab-audio") { sendAudio(it) } }
            Session.phase = Phase.Sharing(receiver, live = true)
            Session.error = Native.awaitEnd()
        } catch (error: Exception) {
            Log.e(TAG, "Sharing failed", error)
            Session.error = error.message ?: error.toString()
            Native.stop()
            Native.awaitEnd()
        } finally {
            running = false
            record?.runCatching { stop() } // unblocks a pending read
            workers.forEach { it.join(2000) }
            record?.release()
            codec?.runCatching { stop() }
            codec?.release()
            projection?.stop()
            Session.phase = Phase.Connected(receiver)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun sendVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 100_000)
                if (index < 0) continue
                val buffer = codec.getOutputBuffer(index)
                val delivered = buffer == null || info.size == 0 ||
                    Native.pushVideo(buffer, info.offset, info.size)
                codec.releaseOutputBuffer(index, false)
                if (!delivered) break
            }
        } catch (error: Exception) {
            if (running) {
                Log.e(TAG, "Video capture failed", error)
                Native.stop()
            }
        }
    }

    private fun sendAudio(record: AudioRecord) {
        val pcm = ByteArray(AUDIO_PACKET_BYTES)
        record.startRecording()
        while (running) {
            val read = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
            if (read < 0) {
                Log.e(TAG, "Audio capture failed: $read")
                Native.stop()
                break
            }
            if (read == pcm.size && !Native.pushAudio(pcm)) break
        }
    }

    /** Null when capture is unavailable; the receiver then gets silence. */
    private fun audioRecord(projection: MediaProjection): AudioRecord? = try {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(44100)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val minimum = AudioRecord.getMinBufferSize(
            44100, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum, AUDIO_PACKET_BYTES * 16))
            .setAudioPlaybackCaptureConfig(capture)
            .build()
            .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
    } catch (error: Exception) {
        Log.w(TAG, "System audio capture unavailable", error)
        null
    }

    private fun videoFormat(quality: Quality) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, quality.width, quality.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.maxKbps * 1000 * 3 / 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, quality.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            setInteger(MediaFormat.KEY_LATENCY, 1)
            // A still screen produces no new frames; keep the stream alive.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }

    private fun notification(receiver: Receiver): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentTitle("Sharing to ${receiver.name}")
            .setContentText("Your screen and app audio are visible on the receiver")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "Spielab"
        private const val CHANNEL = "sharing"
        private const val ACTION_STOP = "dev.spielab.android.STOP"
        private const val EXTRA_RESULT = "result"
        private const val EXTRA_CONSENT = "consent"
        private const val EXTRA_AUDIO = "audio"
        private const val AUDIO_PACKET_BYTES = 352 * 2 * 2

        fun start(context: Context, resultCode: Int, consent: Intent, audio: Boolean): Intent =
            Intent(context, MirrorService::class.java)
                .putExtra(EXTRA_RESULT, resultCode)
                .putExtra(EXTRA_CONSENT, consent)
                .putExtra(EXTRA_AUDIO, audio)

        fun stop(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
