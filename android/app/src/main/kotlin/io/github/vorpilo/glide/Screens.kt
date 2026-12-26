package io.github.vorpilo.glide

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val PIN_LENGTH = 6
private const val away = "Your PC is not connected right now. Try again in a moment."
private val widest = 860.dp

private class Words(val title: String, val text: String, val button: String? = "Scan a code")

private val gates = mapOf(
    Gate.CONNECTING to Words("Connecting to your PC", "This takes a moment.", null),
    Gate.UNREACHABLE to Words(
        "Looking for your PC",
        "Check that Glide is open on the PC and that both are on the same Wi-Fi or hotspot. It connects by " +
            "itself. If the hotspot was restarted, scan the code again.",
    ),
    Gate.PIN to Words("Type the PIN", "Your PC shows six digits next to the QR code.", null),
    Gate.WAIT to Words("Now look at your PC", "Choose Allow there to let this phone in.", null),
    Gate.DENIED to Words("Not allowed", "The PC turned this phone away. To try again, make a new code on the PC."),
    Gate.BUSY to Words("Another phone is connected", "Disconnect it on the PC first, then try again.", "Try again"),
    Gate.ENDED to Words("Disconnected", "Scan the code on the PC to connect again."),
    Gate.MOVED to Words("Glide is open somewhere else", "This phone is already connected in its browser.", "Try again"),
    Gate.OUTDATED to Words("Update needed", "This app and Glide on the PC are too far apart. Update both."),
)

@Composable
fun GlideScreen(session: Session, open: (Item) -> Unit, sendFiles: (List<Uri>) -> Unit, say: (String) -> Unit) {
    val state by session.state.collectAsStateWithLifecycle()
    var licences by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { session.wake() }
    if (licences) {
        LicencesScreen { licences = false }
        return
    }
    GlideContent(
        state = state,
        scanner = { ScanGate(session::scanned) },
        scanAgain = session::scanAgain,
        disconnect = session::disconnect,
        tryAgain = session::tryAgain,
        sendPIN = session::sendPIN,
        goBack = session::tryAgain,
        showLicences = { licences = true },
        actions = RoomActions(
            sendText = session::sendText,
            sendFiles = sendFiles,
            clear = { if (!session.clear()) say(away) },
            remove = session::remove,
            undo = session::undoRemoval,
            files = FileActions(
                save = session::save,
                open = open,
                hold = session::hold,
                goOn = { if (!session.goOn(it)) say(away) },
                cancel = session::cancel,
                again = session::sendAgain,
            ),
        ),
    )
}

@Composable
fun GlideContent(
    state: State,
    scanner: @Composable () -> Unit,
    scanAgain: () -> Unit,
    disconnect: () -> Unit,
    tryAgain: () -> Unit,
    sendPIN: (String) -> Unit,
    goBack: () -> Unit,
    showLicences: () -> Unit,
    actions: RoomActions,
) {
    BackHandler(state.canGoBack, goBack)
    Frame({ Header(state, scanAgain, disconnect, goBack, showLicences) }) {
        when (state.gate) {
            null -> Room(state, scanAgain, actions)
            Gate.SCAN -> scanner()
            else -> Waiting(state, scanAgain, tryAgain, sendPIN)
        }
    }
}

/** What every screen has in common: the header, and below it as much room as the phone gives. */
@Composable
fun Frame(header: @Composable () -> Unit, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(palette.water).imePadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        header()
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(Modifier.widthIn(max = widest).fillMaxSize()) { content() }
        }
    }
}

@Composable
private fun Header(
    state: State,
    scanAgain: () -> Unit,
    disconnect: () -> Unit,
    goBack: () -> Unit,
    showLicences: () -> Unit,
) = TopBar(
    title = state.pc.ifEmpty { "Glide" },
    below = {
        Row(
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(9.dp).background(if (state.online) Online else Accent, CircleShape))
            Text(
                status(state),
                color = Color.White,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    },
) {
    when {
        state.canGoBack -> HeaderButton("Back", Icons.Cross, goBack)
        state.gate == null -> DisconnectButton(state.hasMore, disconnect)
        state.gate == Gate.SCAN -> HeaderButton("Licences", Icons.Info, showLicences)
        else -> HeaderButton("Scan a code", Icons.Scan, scanAgain)
    }
}

@Composable
fun TopBar(title: String, below: @Composable () -> Unit, button: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(palette.header)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(Corner).background(palette.mine)) {
            Image(painterResource(R.drawable.plane), contentDescription = null, Modifier.fillMaxSize())
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                Modifier.semantics { heading() },
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            below()
        }
        button()
    }
}

/** Asks first while files are on their way, because they do not go on after this. */
@Composable
private fun DisconnectButton(hasMore: Boolean, disconnect: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    if (!hasMore) asking = false
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            shape = Round,
            containerColor = palette.surface,
            title = { Text("A file is still moving") },
            text = { Text("Wait until it is finished. If you disconnect now, it is cancelled.") },
            confirmButton = {
                Button(
                    { asking = false },
                    shape = Corner,
                    colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk),
                ) { Text("Wait") }
            },
            dismissButton = {
                TextButton(disconnect, shape = Corner) { Text("Disconnect anyway", color = palette.bad) }
            },
        )
    }
    val press = { if (hasMore) asking = true else disconnect() }
    // On a narrow phone or with large letters, the word would squeeze the status next to it.
    val needed = 96.dp + 215.dp * LocalDensity.current.fontScale
    if (LocalWindowInfo.current.containerDpSize.width < needed) {
        HeaderButton("Disconnect", Icons.Power, press)
        return
    }
    TextButton(
        press,
        Modifier.heightIn(min = 48.dp),
        shape = Corner,
        colors = ButtonDefaults.textButtonColors(keyFill(Color.White), Color.White),
        border = keyLine(Color.White),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Icon(Icons.Power, contentDescription = null, Modifier.size(16.dp))
        Text("Disconnect", Modifier.padding(start = 6.dp), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun HeaderButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = IconButtonDefaults.iconButtonColors(keyFill(Color.White), Color.White)
    IconButton(onClick, Modifier.size(48.dp).border(keyLine(Color.White), Corner), colors = colors, shape = Corner) {
        Icon(icon, label)
    }
}

private fun status(state: State) = when {
    state.online -> "Connected"
    state.gate == null -> "Reconnecting"
    state.gate == Gate.CONNECTING || state.gate == Gate.UNREACHABLE -> "Connecting"
    else -> "Not connected"
}

/** The middle of a screen that has nothing but a few words on it. */
@Composable
fun Centred(title: String, text: String, content: @Composable ColumnScope.() -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            title,
            Modifier.semantics { heading() },
            color = palette.ink,
            fontSize = 26.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(text, Modifier.widthIn(max = 340.dp), color = palette.soft, textAlign = TextAlign.Center)
        content()
    }
}

@Composable
private fun MainButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    Button(
        onClick,
        Modifier.heightIn(min = 48.dp),
        shape = Corner,
        colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk),
        contentPadding = PaddingValues(horizontal = 22.dp),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(20.dp))
        Text(label, Modifier.padding(start = 10.dp), fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Waiting(state: State, scanAgain: () -> Unit, tryAgain: () -> Unit, sendPIN: (String) -> Unit) {
    val words = gates.getValue(state.gate!!)
    val left = state.pinTriesLeft
    val wrong = state.gate == Gate.PIN && left > 0
    val text = "That was not the PIN. You can try $left more ${if (left == 1) "time" else "times"}."
    Centred(words.title, if (wrong) text else words.text) {
        if (state.gate == Gate.PIN) PinField(left, sendPIN)
        when (words.button) {
            null -> Unit
            "Try again" -> MainButton(words.button, Icons.Retry, tryAgain)
            else -> MainButton(words.button, Icons.Scan, scanAgain)
        }
    }
}

/** Sends the PIN once it is complete. [triesLeft] changes after a wrong one, which empties the field. */
@Composable
private fun PinField(triesLeft: Int, send: (String) -> Unit) {
    var pin by remember(triesLeft) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(triesLeft) { focus.requestFocus() }
    OutlinedTextField(
        value = pin,
        onValueChange = { typed ->
            val digits = typed.filter { it in '0'..'9' }.take(PIN_LENGTH)
            if (pin.length < PIN_LENGTH) {
                pin = digits
                if (digits.length == PIN_LENGTH) send(digits)
            }
        },
        modifier = Modifier.widthIn(max = 280.dp).focusRequester(focus)
            .semantics { contentDescription = "PIN shown on the PC" },
        textStyle = TextStyle(
            fontSize = 34.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 6.sp,
            textAlign = TextAlign.Center,
        ),
        isError = triesLeft > 0 && pin.isEmpty(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        singleLine = true,
        shape = Round,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = palette.surface,
            unfocusedContainerColor = palette.surface,
            errorContainerColor = palette.surface,
        ),
    )
}

/** Asks for what scanning needs, then shows the camera. */
@Composable
private fun ScanGate(found: (Code) -> Unit) {
    val context = LocalContext.current
    fun allowed(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    val needed = buildList {
        add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }
    var missing by remember { mutableStateOf(needed.filterNot(::allowed)) }
    var refused by rememberSaveable { mutableStateOf(false) }
    var noCamera by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = needed.filterNot(::allowed)
        refused = missing.isNotEmpty()
    }
    // The user may come back from the phone's settings.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { missing = needed.filterNot(::allowed) }

    when {
        noCamera -> Centred("No camera found", "Glide needs a camera to scan the code on your PC.")
        missing.isEmpty() -> Centred("Scan the code", "Open Glide on the PC and point the camera at its QR code.") {
            Box(
                Modifier.widthIn(max = 340.dp).fillMaxWidth().aspectRatio(1f).clip(Round)
                    .background(Color.Black).border(3.dp, palette.link, Round),
            ) { Scanner(found, { noCamera = true }, Modifier.fillMaxSize()) }
        }
        refused -> Centred(
            "Glide needs your OK",
            "The camera scans the code on your PC. Nearby devices lets Glide reach the PC on your Wi-Fi. Allow " +
                "them under Permissions in the settings.",
        ) {
            MainButton("Open settings", Icons.Scan) {
                val page = Uri.fromParts("package", context.packageName, null)
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, page))
            }
        }
        else -> Centred("Welcome to Glide", "Open Glide on your PC, then scan the QR code it shows.") {
            MainButton("Scan the code", Icons.Scan) { ask.launch(missing.toTypedArray()) }
        }
    }
}
