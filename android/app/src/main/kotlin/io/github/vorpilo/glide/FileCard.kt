package io.github.vorpilo.glide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.TimeSource

/** What a file card can do. */
class FileActions(
    val save: (Item) -> Unit = {},
    val open: (Item) -> Unit = {},
    val hold: (Item) -> Unit = {},
    val goOn: (Item) -> Unit = {},
    val cancel: (Item) -> Unit = {},
    val again: (Item) -> Unit = {},
)

/**
 * The inside of a file's card. [progress] is what this phone knows about it, if anything, and
 * [again] tells whether it can be sent once more.
 */
@Composable
fun FileDetails(item: Item, progress: Progress?, again: Boolean, ink: Color, soft: Color, actions: FileActions) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Tile(item.name)
        Column(Modifier.weight(1f, fill = false)) {
            Text(item.name, color = ink, fontWeight = FontWeight.SemiBold)
            Text(note(item, progress), color = soft, fontSize = 14.sp)
            if (progress != null && (progress.step == Step.MOVING || progress.step == Step.PAUSED)) {
                LinearProgressIndicator(
                    progress = { if (item.size == 0L) 0f else progress.done.toFloat() / item.size },
                    modifier = Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 6.dp)
                        .semantics { contentDescription = "Progress of ${item.name}" },
                    color = if (item.from == Side.PHONE) Accent else palette.link,
                    trackColor = soft.copy(alpha = 0.4f),
                    drawStopIndicator = {},
                )
            }
            Buttons(item, progress, again, ink, actions)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(item: Item, progress: Progress?, again: Boolean, ink: Color, actions: FileActions) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    @Composable
    fun CardButton(label: String, icon: ImageVector, main: Boolean = false, onClick: () -> Unit) =
        CardButton(label, icon, ink, main, onClick)

    when (progress?.step) {
        Step.MOVING, Step.PAUSED -> {
            CardButton("Pause", Icons.Pause) { actions.hold(item) }
            CardButton("Cancel", Icons.Cross) { actions.cancel(item) }
        }
        Step.HELD -> {
            CardButton("Resume", Icons.Play, main = true) { actions.goOn(item) }
            CardButton("Cancel", Icons.Cross) { actions.cancel(item) }
        }
        Step.QUEUED -> CardButton("Cancel", Icons.Cross) { actions.cancel(item) }
        Step.SAVED -> CardButton("Open", Icons.Open) { actions.open(item) }
        Step.FAILED, null -> when {
            again -> CardButton("Send again", Icons.Retry, main = true) { actions.again(item) }
            item.from == Side.PHONE || progress != null -> Unit
            item.status == "done" -> CardButton("Save again", Icons.Download) { actions.save(item) }
            item.status == "ready" || item.status == "failed" ->
                CardButton("Save", Icons.Download, main = true) { actions.save(item) }
            item.status == "held" -> CardButton("Resume", Icons.Play, main = true) { actions.goOn(item) }
        }
    }
}

@Composable
private fun CardButton(label: String, icon: ImageVector, ink: Color, main: Boolean, onClick: () -> Unit) {
    val letters = LocalDensity.current.fontScale
    Button(
        onClick,
        // Pause and Resume take the same room, so nothing moves when one becomes the other.
        Modifier.padding(top = 6.dp)
            .defaultMinSize(minWidth = 46.dp + 52.dp * letters, minHeight = 44.dp),
        shape = Corner,
        colors = if (main) {
            ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk)
        } else {
            ButtonDefaults.buttonColors(containerColor = keyFill(ink), contentColor = ink)
        },
        border = if (main) null else keyLine(ink),
        contentPadding = PaddingValues(horizontal = 10.dp),
    ) {
        if (letters < 1.5f) { // very large letters need the room themselves
            Icon(icon, contentDescription = null, Modifier.padding(end = 6.dp).size(18.dp))
        }
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun note(item: Item, progress: Progress?): String {
    val size = fileSize(item.size)
    return when (progress?.step) {
        Step.QUEUED -> "$size · Waiting for its turn"
        Step.MOVING -> moving(item, progress.done)
        Step.PAUSED -> "$size · Goes on when the PC is back"
        Step.HELD -> "${fileSize(progress.done)} of $size · Paused"
        Step.SAVED -> "$size · Saved in Download/Glide"
        Step.FAILED -> progress.error
        null -> when (item.status) {
            "done" -> if (item.from == Side.PC) "$size · Saved" else "$size · On the PC"
            "held" -> "$size · Paused"
            "stopped" -> "$size · Cancelled"
            "failed" -> item.error
            else -> size
        }
    }
}

@Composable
private fun moving(item: Item, done: Long): String {
    val speed = remember(item.id) { Speed() }
    val perSecond = speed.note(done)
    val so = "${fileSize(done)} of ${fileSize(item.size)}"
    if (perSecond <= 0) return so
    val parts = listOf(so, "${fileSize(perSecond.toLong())}/s", timeLeft((item.size - done) / perSecond))
    return parts.joinToString(" · ") { it.replace(' ', '\u00A0') } // breaks only between the parts
}

/** Looks at the last few seconds, so the number stays calm. */
private class Speed {
    private class Sample(val time: TimeSource.Monotonic.ValueTimeMark, val done: Long)

    private val samples = ArrayDeque<Sample>()

    fun note(done: Long): Double {
        if (samples.lastOrNull()?.done != done) samples += Sample(TimeSource.Monotonic.markNow(), done)
        while (samples.size > 2 && samples.first().time.elapsedNow().inWholeSeconds >= 4) samples.removeFirst()
        val (first, last) = samples.first() to samples.last()
        val seconds = (last.time - first.time).inWholeMilliseconds / 1000.0
        return if (seconds < 0.5) 0.0 else (last.done - first.done) / seconds
    }
}

/** The same numbers as on the PC. */
fun fileSize(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var size = bytes.toDouble()
    var unit = 0
    while (size >= 1000 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    val number = if (unit > 0 && size < 10) String.format(Locale.ROOT, "%.1f", size) else size.roundToLong().toString()
    return "$number ${units[unit]}"
}

private fun timeLeft(seconds: Double) = when {
    seconds < 60 -> "${seconds.roundToInt().coerceAtLeast(1)} s left"
    seconds < 3600 -> "${(seconds / 60).roundToInt()} min left"
    else -> "${(seconds / 3600).toInt()} h ${(seconds % 3600 / 60).toInt()} min left"
}

private val tiles = listOf(
    Color(0xFFD02C66) to setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "svg", "dng"),
    Color(0xFF0B7A75) to setOf("mp4", "mkv", "mov", "webm", "3gp", "avi", "m4v"),
    Color(0xFFBD4708) to setOf("mp3", "m4a", "wav", "flac", "ogg", "opus", "aac", "amr"),
    Color(0xFF186CBC) to
        setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "odt", "ods", "epub"),
)

@Composable
private fun Tile(name: String) {
    val ending = name.substringAfterLast('.', "").lowercase()
    val color = tiles.firstOrNull { ending in it.second }?.first ?: Color(0xFF4D6470)
    val shape = RoundedCornerShape(topStart = 7.dp, topEnd = 15.dp, bottomEnd = 7.dp, bottomStart = 7.dp)
    Box(
        // The name says it all to a screen reader.
        Modifier.size(48.dp, 56.dp).background(color, shape).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val label = if (ending.length in 1..4) ending.uppercase() else "FILE"
        // The tile keeps its size when the user picks larger letters, so this does too.
        val size = with(LocalDensity.current) { 12.dp.toSp() }
        Text(label, color = Color.White, fontSize = size, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}
