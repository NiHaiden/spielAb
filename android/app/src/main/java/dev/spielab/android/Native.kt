package dev.spielab.android

import java.nio.ByteBuffer

/**
 * The shared Rust AirPlay sender (android/native, core). Every call blocks,
 * so make them off the main thread. Failures throw java.io.IOException.
 */
object Native {
    init {
        System.loadLibrary("spielab")
    }

    /** Pairings are saved in [stateDir]. Safe to call again. */
    @JvmStatic external fun setup(stateDir: String)

    /** JSON array of {id, name, model, address, paired}. Needs a multicast lock. */
    @JvmStatic external fun discover(seconds: Int): String

    /** JSON receiver at a known address, for networks mDNS cannot reach. */
    @JvmStatic external fun addByAddress(host: String, port: Int): String

    /** True when the receiver now shows a code to pass to [pair]. */
    @JvmStatic external fun connect(deviceId: String): Boolean

    @JvmStatic external fun pair(pin: String)

    /** [latency] is a [PlaybackBuffer] ordinal. Returns once the receiver is ready. */
    @JvmStatic external fun start(width: Int, height: Int, latency: Int, audio: Boolean)

    /** One encoder output buffer. False once the session has ended. */
    @JvmStatic external fun pushVideo(buffer: ByteBuffer, offset: Int, size: Int): Boolean

    /** 352 stereo frames of 16-bit PCM at 44.1 kHz. False once the session has ended. */
    @JvmStatic external fun pushAudio(pcm: ByteArray): Boolean

    /** Blocks until the session ends: null after [stop], else the error. */
    @JvmStatic external fun awaitEnd(): String?

    @JvmStatic external fun stop()

    @JvmStatic external fun disconnect()
}
