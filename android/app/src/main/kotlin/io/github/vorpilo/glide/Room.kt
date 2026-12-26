package io.github.vorpilo.glide

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/** Everything the user can do with the list. */
class RoomActions(
    val sendText: (String) -> Boolean = { true },
    val sendFiles: (List<Uri>) -> Unit = {},
    val clear: () -> Unit = {},
    val remove: (Item) -> Unit = {},
    val undo: () -> Unit = {},
    val files: FileActions = FileActions(),
)

/** What the phone shows while it is let in. */
@Composable
fun Room(state: State, scanAgain: () -> Unit, actions: RoomActions) {
    AskForNotices()
    val items = state.visible
    Column(Modifier.fillMaxSize()) {
        if (!state.online) Away(scanAgain)
        Box(Modifier.weight(1f)) {
            if (items.isEmpty()) {
                Centred("You are connected", "Write a message or tap + to send files. Files from the PC are saved in Download/Glide.")
            } else {
                Feed(items, state, actions)
            }
        }
        when {
            state.undoable != null -> Pill("Taken off the list", "Undo", Icons.Undo, actions.undo)
            items.any { it.isFinished } -> Pill(null, "Clear finished", Icons.Bin, actions.clear)
        }
        Composer(actions)
    }
}

/** The notice about files on their way is the only one Glide shows. Everything works without it too. */
@Composable
private fun AskForNotices() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(RequestPermission()) {}
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (!asked && ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            asked = true
            ask.launch(permission)
        }
    }
}

@Composable
private fun Away(scanAgain: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Your PC is away. If the hotspot was restarted, scan the code again.",
            Modifier.weight(1f),
            color = palette.soft,
            fontSize = 14.sp,
        )
        IconButton(scanAgain) { Icon(Icons.Scan, "Scan a code", tint = palette.link) }
    }
}

@Composable
private fun Pill(words: String?, label: String, icon: ImageVector, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(bottom = 2.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.clip(Corner).background(palette.surface).border(keyLine(palette.ink), Corner)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            words?.let { Text(it, Modifier.padding(start = 18.dp).weight(1f, fill = false), palette.soft, fontSize = 14.sp) }
            TextButton(onClick, shape = Corner, contentPadding = PaddingValues(horizontal = 16.dp)) {
                Icon(icon, contentDescription = null, Modifier.size(18.dp), tint = palette.ink)
                Text(label, Modifier.padding(start = 8.dp), palette.ink, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Feed(items: List<Item>, state: State, actions: RoomActions) {
    val list = rememberLazyListState()
    LaunchedEffect(items.last().id) { list.animateScrollToItem(0) }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 16.dp),
        reverseLayout = true, // the newest one stays above the keyboard
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
    ) {
        items(items.asReversed(), key = { it.id }) { item ->
            val progress = state.files[item.id]
            Removable(item.isFinished || item.status == "ready" && progress == null, { actions.remove(item) }) {
                Card(item, progress, item.id in state.again, actions.files)
            }
        }
    }
}

/** Slides away to either side. Screen readers get an action for it. */
@Composable
private fun Removable(allowed: Boolean, remove: () -> Unit, content: @Composable () -> Unit) {
    val swipe = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    SwipeToDismissBox(
        state = swipe,
        backgroundContent = {
            if (swipe.dismissDirection == SwipeToDismissBoxValue.Settled) return@SwipeToDismissBox
            val side = when (swipe.dismissDirection) {
                SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                else -> Alignment.CenterEnd
            }
            Box(
                Modifier.fillMaxSize().clip(Round).background(Red).padding(horizontal = 24.dp),
                contentAlignment = side,
            ) { Icon(Icons.Bin, contentDescription = null, tint = Color.White) }
        },
        modifier = if (allowed) {
            Modifier.semantics {
                customActions = listOf(CustomAccessibilityAction("Take off the list") { remove(); true })
            }
        } else {
            Modifier
        },
        gesturesEnabled = allowed,
        onDismiss = {
            scope.launch {
                swipe.snapTo(SwipeToDismissBoxValue.Settled) // it may come back
                remove()
            }
        },
    ) { Box(Modifier.fillMaxWidth()) { content() } }
}

@Composable
private fun Card(item: Item, progress: Progress?, again: Boolean, files: FileActions) {
    val mine = item.from == Side.PHONE
    val ink = if (mine) Color.White else palette.ink
    val soft = if (mine) Color(0xFFF7E6F0) else palette.soft
    val shape = RoundedCornerShape(
        topStart = 12.dp,
        topEnd = 12.dp,
        bottomStart = if (mine) 12.dp else 3.dp,
        bottomEnd = if (mine) 3.dp else 12.dp,
    )
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier.padding(start = if (mine) 40.dp else 0.dp, end = if (mine) 0.dp else 40.dp)
                .widthIn(min = 96.dp, max = 560.dp).clip(shape)
                .then(if (mine) Modifier.background(palette.mine) else Modifier.background(palette.surface))
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            if (item.kind == Kind.TEXT) {
                val links = if (mine) Color.White else palette.link
                SelectionContainer { Text(linked(item.text, links), color = ink) }
            } else {
                FileDetails(item, progress, again, ink, soft, files)
            }
            Text(
                if (item.kind == Kind.TEXT && item.status == "waiting") "Waiting for the PC" else clock(item.time),
                Modifier.align(Alignment.End).padding(top = 4.dp),
                color = soft,
                fontSize = 12.sp,
            )
        }
    }
}

private val webLink = Regex("""https?://[^\s<>"']+[^\s<>"'.,;:!?)\]}]""")

private fun linked(text: String, color: Color) = buildAnnotatedString {
    val look = TextLinkStyles(SpanStyle(color, textDecoration = TextDecoration.Underline))
    var end = 0
    for (match in webLink.findAll(text)) {
        append(text.substring(end, match.range.first))
        withLink(LinkAnnotation.Url(match.value, look)) { append(match.value) }
        end = match.range.last + 1
    }
    append(text.substring(end))
}

/** The PC sends its own offset from UTC, which Instant only reads since Android 14. */
fun clock(time: String, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(zone).format(OffsetDateTime.parse(time))

@Composable
private fun Composer(actions: RoomActions) {
    var text by rememberSaveable { mutableStateOf("") }
    var tooLong by rememberSaveable { mutableStateOf(false) }
    if (tooLong) {
        val words = "This text is too long. Send it as a file instead."
        Text(words, Modifier.padding(horizontal = 26.dp), palette.bad, fontSize = 14.sp)
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 10.dp)
            .clip(Round).background(palette.surface).padding(4.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Attach(actions.sendFiles)
        TextField(
            value = text,
            onValueChange = {
                text = it
                tooLong = false
            },
            modifier = Modifier.weight(1f),
            placeholder = { Text("Write to your PC") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            maxLines = 5,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
        )
        IconButton(
            onClick = {
                tooLong = !actions.sendText(text)
                if (!tooLong) text = ""
            },
            modifier = Modifier.padding(4.dp).size(48.dp),
            enabled = text.isNotBlank(),
            shape = Corner,
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = Accent,
                contentColor = AccentInk,
                disabledContainerColor = palette.line,
                disabledContentColor = palette.soft,
            ),
        ) { Icon(Icons.Send, "Send") }
    }
}

/** The + button and the menu behind it. */
@Composable
private fun Attach(send: (List<Uri>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val pictures = rememberLauncherForActivityResult(PickMultipleVisualMedia(), send)
    val documents = rememberLauncherForActivityResult(OpenMultipleDocuments(), send)

    @Composable
    fun Choice(label: String, icon: ImageVector, choose: () -> Unit) = DropdownMenuItem(
        text = { Text(label, fontSize = 16.sp) },
        onClick = {
            open = false
            choose()
        },
        modifier = Modifier.heightIn(min = 52.dp),
        leadingIcon = { Icon(icon, contentDescription = null, tint = palette.link) },
    )

    Box(Modifier.padding(4.dp)) {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.size(48.dp).border(keyLine(palette.ink), Corner),
            shape = Corner,
            colors = IconButtonDefaults.iconButtonColors(keyFill(palette.ink), palette.ink),
        ) { Icon(Icons.Plus, "Send files") }
        DropdownMenu(open, { open = false }, shape = Round, containerColor = palette.surface) {
            Choice("Photos and videos", Icons.Photo) {
                pictures.launch(PickVisualMediaRequest(PickVisualMedia.ImageAndVideo))
            }
            Choice("Music and audio", Icons.Music) { documents.launch(arrayOf("audio/*")) }
            Choice("Documents and other files", Icons.Paper) { documents.launch(arrayOf("*/*")) }
            Text(
                "To choose several, hold the first one, then tap the others.",
                Modifier.widthIn(max = 260.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                palette.soft,
                fontSize = 13.sp,
            )
        }
    }
}
