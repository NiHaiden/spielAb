package dev.spielab.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { requestCapture() }

    private val capture =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val consent = result.data
            if (result.resultCode != RESULT_OK || consent == null) return@registerForActivityResult
            val audio = Session.audio && granted(Manifest.permission.RECORD_AUDIO)
            startForegroundService(MirrorService.start(this, result.resultCode, consent, audio))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        try {
            Native.setup(File(filesDir, "pairings").path)
        } catch (error: IOException) {
            Session.error = error.message
        }
        setContent { SpielabTheme { SpielabApp(onShare = ::share) } }
    }

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun share() {
        val missing = buildList {
            if (Session.audio) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filterNot(::granted)
        if (missing.isEmpty()) requestCapture() else permissions.launch(missing.toTypedArray())
    }

    private fun requestCapture() {
        capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
}

/** Runs a blocking native call off the main thread, showing [busy] meanwhile. */
private fun CoroutineScope.background(busy: String, onError: Phase, call: () -> Phase) {
    Session.error = null
    Session.phase = Phase.Busy(busy)
    launch {
        Session.phase = try {
            withContext(Dispatchers.IO) { call() }
        } catch (error: IOException) {
            Session.error = error.message
            onError
        }
    }
}

private fun parseReceivers(json: String): List<Receiver> {
    val array = JSONArray(json)
    return List(array.length()) { Receiver.from(array.getJSONObject(it)) }
}

private fun search(scope: CoroutineScope, context: Context) =
    scope.background("Looking for AirPlay receivers…", Phase.Receivers) {
        // Android drops multicast (mDNS) packets unless an app holds this lock.
        val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("spielab")
        lock.setReferenceCounted(false)
        lock.acquire()
        try {
            val found = parseReceivers(Native.discover(5))
            // Keep receivers added by address; mDNS cannot see them.
            Session.receivers = found + Session.receivers.filter { old -> found.none { it.id == old.id } }
        } finally {
            lock.release()
        }
        Phase.Receivers
    }

private fun connectBlocking(receiver: Receiver): Phase =
    if (Native.connect(receiver.id)) Phase.Pin(receiver) else Phase.Connected(receiver)

private fun connect(scope: CoroutineScope, receiver: Receiver) =
    scope.background("Connecting to ${receiver.name}…", Phase.Receivers) { connectBlocking(receiver) }

private fun addByAddress(scope: CoroutineScope, address: String) {
    val host = address.trim().substringBeforeLast(':').ifEmpty { return }
    val port = address.trim().substringAfterLast(':', "7000").toIntOrNull() ?: 7000
    scope.background("Contacting $host…", Phase.Receivers) {
        val receiver = Receiver.from(JSONObject(Native.addByAddress(host, port)))
        Session.receivers = Session.receivers.filter { it.id != receiver.id } + receiver
        connectBlocking(receiver)
    }
}

private fun disconnect(scope: CoroutineScope) =
    scope.background("Disconnecting…", Phase.Receivers) {
        Native.disconnect()
        Phase.Receivers
    }

@Composable
private fun SpielabApp(onShare: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    LaunchedEffect(Unit) {
        if (Session.receivers.isEmpty() && Session.phase == Phase.Receivers) search(scope, context)
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Header()
                Session.error?.let { ErrorCard(it) }
                when (val phase = Session.phase) {
                    Phase.Receivers -> ReceiverList(
                        onSearch = { search(scope, context) },
                        onSelect = { connect(scope, it) },
                        onAdd = { addByAddress(scope, it) },
                    )
                    is Phase.Busy -> BusyCard(phase.message)
                    is Phase.Pin -> PinCard(
                        phase.receiver,
                        onPair = { pin ->
                            scope.background("Checking the code…", Phase.Receivers) {
                                Native.pair(pin)
                                Phase.Connected(phase.receiver.copy(paired = true))
                            }
                        },
                        onCancel = { disconnect(scope) },
                    )
                    is Phase.Connected -> SharingOptions(
                        phase.receiver,
                        onShare = onShare,
                        onDisconnect = { disconnect(scope) },
                    )
                    is Phase.Sharing -> SharingCard(phase, onStop = { MirrorService.stop(context) })
                }
            }
        }
    }
}

@Composable
private fun Header() {
    Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
        Text("Spielab", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Share this phone's screen and sound with an Apple TV or other AirPlay receiver.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun PanelTitle(text: String, action: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        action?.invoke()
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ErrorCard(message: String) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
            TextButton(onClick = { Session.error = null }) { Text("Dismiss") }
        }
    }
}

@Composable
private fun BusyCard(message: String) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
        Spacer(Modifier.size(16.dp))
        Text(message, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ReceiverList(onSearch: () -> Unit, onSelect: (Receiver) -> Unit, onAdd: (String) -> Unit) {
    Panel {
        PanelTitle("AirPlay receivers") { TextButton(onClick = onSearch) { Text("Search again") } }
        if (Session.receivers.isEmpty()) {
            Hint("No receivers found. Make sure AirPlay is on and both devices share a network, or add one by address.")
        }
        Session.receivers.forEach { receiver ->
            ListItem(
                supportingContent = { Text(listOf(receiver.model, receiver.address).filter { it.isNotEmpty() }.joinToString(" · ")) },
                trailingContent = if (receiver.paired) ({ Text("Paired", color = MaterialTheme.colorScheme.primary) }) else null,
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable(onClickLabel = "Connect") { onSelect(receiver) },
            ) { Text(receiver.name) }
        }
    }
    var address by rememberSaveable { mutableStateOf("") }
    Panel {
        PanelTitle("Add by address")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                placeholder = { Text("192.168.1.20 or tv.local") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (address.isNotBlank()) onAdd(address) }),
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { onAdd(address) }, enabled = address.isNotBlank()) { Text("Add") }
        }
        Hint("For receivers search can't reach. From the Android emulator, 10.0.2.2 is the computer running it.")
    }
}

@Composable
private fun PinCard(receiver: Receiver, onPair: (String) -> Unit, onCancel: () -> Unit) = Panel {
    var pin by remember { mutableStateOf("") }
    PanelTitle("Pair with ${receiver.name}")
    Hint("Enter the four-digit code shown on the receiver. Spielab remembers this pairing.")
    OutlinedTextField(
        value = pin,
        onValueChange = { pin = it.filter(Char::isDigit).take(4) },
        label = { Text("Code") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (pin.length == 4) onPair(pin) }),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onCancel) { Text("Cancel") }
        Button(onClick = { onPair(pin) }, enabled = pin.length == 4) { Text("Pair") }
    }
}

@Composable
private fun <T> Choice(option: T, selected: Boolean, label: String, detail: String?, onSelect: (T) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(option) })
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.size(12.dp))
        Column {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Hint(it) }
        }
    }
}

@Composable
private fun SharingOptions(receiver: Receiver, onShare: () -> Unit, onDisconnect: () -> Unit) {
    Panel {
        PanelTitle("Connected to ${receiver.name}") { TextButton(onClick = onDisconnect) { Text("Disconnect") } }
        Hint(listOf(receiver.model, receiver.address).filter { it.isNotEmpty() }.joinToString(" · "))
    }
    Panel {
        PanelTitle("Quality")
        Quality.entries.forEach { Choice(it, Session.quality == it, it.label, it.detail) { q -> Session.quality = q } }
    }
    Panel {
        PanelTitle("Playback buffer")
        PlaybackBuffer.entries.forEach { Choice(it, Session.buffer == it, it.label, null) { b -> Session.buffer = b } }
        Hint("A buffer target on the receiver, not the total display latency.")
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("System audio", style = MaterialTheme.typography.bodyLarge)
                Hint("Sound from apps that allow capture. Others stay silent.")
            }
            Switch(checked = Session.audio, onCheckedChange = { Session.audio = it })
        }
    }
    Button(onClick = onShare, modifier = Modifier.fillMaxWidth()) { Text("Start sharing") }
}

@Composable
private fun SharingCard(phase: Phase.Sharing, onStop: () -> Unit) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!phase.live) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 3.dp)
            Spacer(Modifier.size(12.dp))
        }
        Text(
            if (phase.live) "Sharing to ${phase.receiver.name}" else "Starting sharing to ${phase.receiver.name}…",
            style = MaterialTheme.typography.titleMedium,
        )
    }
    Hint("${Session.quality.label} · ${Session.buffer.label}${if (Session.audio) " · with audio" else ""}")
    Button(
        onClick = onStop,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) { Text("Stop sharing") }
}

// The desktop app's palette (desktop/src/main.rs).
private val DarkColors = darkColorScheme(
    primary = Color(0xFF9EE4B1),
    onPrimary = Color(0xFF101817),
    background = Color(0xFF101817),
    onBackground = Color(0xFFEDF5EF),
    surface = Color(0xFF101817),
    onSurface = Color(0xFFEDF5EF),
    surfaceContainerHighest = Color(0xFF1A2522),
    onSurfaceVariant = Color(0xFFA1B5A9),
    outline = Color(0xFF34473E),
    secondaryContainer = Color(0xFF283D32),
    error = Color(0xFFA73443),
    onError = Color.White,
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF206838),
    onPrimary = Color.White,
    background = Color(0xFFF3F6F3),
    onBackground = Color(0xFF192C20),
    surface = Color(0xFFF3F6F3),
    onSurface = Color(0xFF192C20),
    surfaceContainerHighest = Color.White,
    onSurfaceVariant = Color(0xFF526859),
    outline = Color(0xFFCDD9D0),
    secondaryContainer = Color(0xFFE2EEE5),
    error = Color(0xFFB3273A),
    onError = Color.White,
)

@Composable
private fun SpielabTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, content = content)
}
