package dev.spielab.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

data class Receiver(
    val id: String,
    val name: String,
    val model: String,
    val address: String,
    val paired: Boolean,
) {
    companion object {
        fun from(json: JSONObject) = Receiver(
            id = json.getString("id"),
            name = json.getString("name"),
            model = json.getString("model"),
            address = if (json.isNull("address")) "" else json.getString("address"),
            paired = json.getBoolean("paired"),
        )
    }
}

/** Mirrors VideoQuality in core/src/settings.rs. */
enum class Quality(
    val label: String,
    val detail: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val maxKbps: Int,
) {
    Efficient("720p / 30", "Lower bandwidth and battery use · up to 8 Mbps", 1280, 720, 30, 8000),
    High("1080p / 30", "Sharper text and detail · up to 20 Mbps", 1920, 1080, 30, 20000),
    Smooth("1080p / 60", "Smoother motion · up to 30 Mbps", 1920, 1080, 60, 30000),
}

/** Mirrors LatencyMode in core/src/settings.rs; the ordinal is passed to Native.start. */
enum class PlaybackBuffer(val label: String) {
    Interactive("Interactive · 50 ms"),
    Responsive("Responsive · 100 ms"),
    Buffered("Buffered · 500 ms"),
}

sealed interface Phase {
    data object Receivers : Phase
    data class Busy(val message: String) : Phase
    data class Pin(val receiver: Receiver) : Phase
    data class Connected(val receiver: Receiver) : Phase
    data class Sharing(val receiver: Receiver, val live: Boolean) : Phase
}

/** UI state shared by the activity and the sharing service (one process). */
object Session {
    var phase by mutableStateOf<Phase>(Phase.Receivers)
    var receivers by mutableStateOf(emptyList<Receiver>())
    var error by mutableStateOf<String?>(null)
    var quality by mutableStateOf(Quality.High)
    var buffer by mutableStateOf(PlaybackBuffer.Interactive)
    var audio by mutableStateOf(true)
}
