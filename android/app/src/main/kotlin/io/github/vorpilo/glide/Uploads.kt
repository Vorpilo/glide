package io.github.vorpilo.glide

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val CHUNK_SIZE = 256 shl 10
private const val WINDOW = 4 shl 20 // bytes on their way before waiting for the PC

/** A file on the phone that the user chose. */
interface Source {
    val name: String
    val size: Long

    @Throws(IOException::class)
    fun open(offset: Long): InputStream
}

/**
 * Sends files to the PC one after another. A file that was cut off or held goes on from the last
 * byte the PC has, and a held file lets the next one go.
 *
 * Like in [Downloads], all the work happens in order and away from the screen's thread.
 */
class Uploads(
    private val scope: CoroutineScope,
    private val say: (ToPC) -> Unit,
    private val changed: (id: String, progress: Progress?) -> Unit,
) {
    private class Upload(val id: String, val source: Source) {
        var step = Step.QUEUED
        var asked = false // the PC knows about it
        var holding = false // the PC has yet to agree to a pause
        var acked = 0L
        var sent = 0L
        var stream: InputStream? = null
    }

    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val files = LinkedHashMap<String, Upload>()
    private val chunk = ByteArray(HEADER_SIZE + CHUNK_SIZE) // used again and again
    private var online = false

    fun add(id: String, source: Source) = work {
        val file = Upload(id, source)
        files[id] = file
        show(file, Step.QUEUED)
        advance()
    }

    /** The PC described a file from this phone. */
    fun heard(item: Item) = work {
        val file = files[item.id]
        when {
            !item.isUnfinished -> end(item.id)
            // An earlier run of the app chose it, and Android does not let this one read it.
            file == null -> say(ToPC("stop", id = item.id))
            item.status == "held" -> {
                file.holding = false
                halt(file, Step.HELD)
                advance()
            }
            item.status == "paused" && file.step == Step.HELD && !file.holding -> ask(file)
        }
    }

    /** The PC wants a file from this byte on. [send] returns false once its connection is gone. */
    fun start(id: String, offset: Long, send: (ByteArray) -> Boolean) = work {
        val file = files[id]
        if (file == null || file.holding || offset !in 0..file.source.size) return@work
        attempt(file) {
            halt(file, Step.MOVING)
            file.acked = offset
            file.sent = offset
            show(file, Step.MOVING)
            if (offset < file.source.size) file.stream = file.source.open(offset)
            pump(file, send)
        }
    }

    /** The PC has everything up to this byte. */
    fun acknowledge(id: String, offset: Long, send: (ByteArray) -> Boolean) = work {
        val file = files[id]
        if (file == null || offset < file.acked || offset > file.source.size) return@work
        file.acked = offset
        show(file, file.step)
        attempt(file) { pump(file, send) }
    }

    fun hold(id: String) = work {
        val file = files[id] ?: return@work
        file.holding = true
        halt(file, Step.HELD)
        say(ToPC("hold", id = id))
        advance()
    }

    /** Takes back a file. */
    fun cancel(id: String) = work {
        if (files[id]?.asked == true) say(ToPC("stop", id = id))
        end(id)
    }

    /** The PC took it off its list. */
    fun drop(id: String) = work { end(id) }

    /** The PC is back. */
    fun resume() = work {
        online = true
        for (file in files.values.filter { it.asked }) {
            if (file.holding) say(ToPC("hold", id = file.id)) else if (file.step != Step.HELD) ask(file)
        }
        advance()
    }

    /** The PC is away. */
    fun pause() = work {
        online = false
        for (file in files.values) if (file.step == Step.MOVING) halt(file, Step.PAUSED)
    }

    /** This PC does not come back, so nothing can go on. */
    fun clear() = work {
        files.values.forEach { it.stream?.close() }
        files.clear()
    }

    private fun work(block: () -> Unit) {
        scope.launch(worker) { block() }
    }

    /** Offers the next file once nothing else is on its way. */
    private fun advance() {
        if (!online || files.values.any { it.asked && it.step != Step.HELD }) return
        files.values.firstOrNull { !it.asked && it.step != Step.HELD }?.let(::ask)
    }

    private fun ask(file: Upload) {
        file.asked = true
        say(ToPC("send", id = file.id, name = file.source.name, size = file.source.size))
        show(file, Step.MOVING)
    }

    /** Sends until the PC has enough to catch up with. */
    private fun pump(file: Upload, send: (ByteArray) -> Boolean) {
        val stream = file.stream ?: return
        while (file.sent < file.source.size && file.sent - file.acked < WINDOW) {
            val length = minOf(CHUNK_SIZE.toLong(), file.source.size - file.sent).toInt()
            val frame = if (length == CHUNK_SIZE) chunk else ByteArray(HEADER_SIZE + length)
            ByteBuffer.wrap(frame).put(FRAME_DATA).put(file.id.hexToByteArray()).putLong(file.sent)
            stream.readFully(frame, HEADER_SIZE)
            if (!send(frame)) return
            file.sent += length
        }
    }

    private fun InputStream.readFully(bytes: ByteArray, from: Int) {
        var at = from
        while (at < bytes.size) {
            val count = read(bytes, at, bytes.size - at)
            if (count < 0) throw IOException("the file got shorter")
            at += count
        }
    }

    private fun halt(file: Upload, step: Step) {
        file.stream?.close()
        file.stream = null
        show(file, step)
    }

    private fun end(id: String) {
        val file = files.remove(id) ?: return
        file.stream?.close()
        changed(id, null)
        advance()
    }

    private fun attempt(file: Upload, action: () -> Unit) {
        try {
            action()
        } catch (_: IOException) {
            say(ToPC("stop", id = file.id))
            end(file.id)
            val reason = "The phone could not read this file. It may have been moved or changed."
            changed(file.id, Progress(Step.FAILED, error = reason))
        }
    }

    private fun show(file: Upload, step: Step) {
        file.step = step
        changed(file.id, Progress(step, file.acked))
    }
}
