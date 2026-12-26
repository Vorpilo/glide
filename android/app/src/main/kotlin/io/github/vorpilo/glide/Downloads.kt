package io.github.vorpilo.glide

import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val ID_SIZE = 16
const val HEADER_SIZE = 1 + ID_SIZE + Long.SIZE_BYTES
private const val ACK_EVERY = 1 shl 20

/** Where files from the PC end up. */
interface Folder {
    /** Removes what an earlier run left unfinished. */
    fun tidy()

    /** Starts a file that stays out of sight until it is complete. */
    @Throws(IOException::class)
    fun create(id: String, name: String, size: Long): Part

    /** Tells whether this file was saved before and is still there. */
    fun holds(id: String): Boolean

    /** Forgets which files were saved, except for these. The files themselves stay. */
    fun keep(ids: Set<String>)
}

/** A file on its way into the folder. */
interface Part {
    @Throws(IOException::class)
    fun write(bytes: ByteArray, from: Int)

    @Throws(IOException::class)
    fun finish()

    fun discard()
}

class NoSpaceException(cause: Throwable? = null) : IOException("the phone is full", cause)

enum class Step { QUEUED, MOVING, PAUSED, HELD, SAVED, FAILED }

/** How far this phone is with a file. */
data class Progress(val step: Step, val done: Long = 0, val error: String = "")

/**
 * Collects files from the PC one after another. A file that was cut off or held goes on from the
 * last byte this phone has, and a held file lets the next one go.
 *
 * All the work happens in order, away from the screen's thread. [say] and [changed] are called from
 * there.
 */
class Downloads(
    private val scope: CoroutineScope,
    private val folder: Folder,
    private val say: (ToPC) -> Unit,
    private val changed: (id: String, progress: Progress?) -> Unit,
) {
    private class Download(val item: Item) {
        var step = Step.QUEUED
        var done = 0L
        var acked = 0L
        var part: Part? = null
        var holding = false // the PC has yet to agree to a pause
    }

    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val files = LinkedHashMap<String, Download>()
    private val refused = HashSet<String>() // the PC has yet to hear that these are not wanted
    private var online = false

    init {
        work(folder::tidy)
    }

    /** The PC described a file it has for the phone. */
    fun heard(item: Item) = work {
        val file = files[item.id]
        when {
            item.id in refused -> if (item.isUnfinished) refuse(item.id) else refused -= item.id
            item.status == "done" || item.isUnfinished && file == null -> when {
                folder.holds(item.id) -> {
                    changed(item.id, Progress(Step.SAVED, item.size))
                    if (item.status != "done") say(ToPC("saved", id = item.id))
                }
                item.isUnfinished && item.status != "held" && !item.ask -> add(item)
            }
            !item.isUnfinished -> end(item.id)
            item.status == "held" -> {
                file!!.holding = false
                acknowledge(file)
                halt(file)
            }
            item.status == "paused" && file!!.step == Step.HELD && !file.holding -> ask(file)
        }
    }

    /** The user wants a file that does not come by itself. */
    fun start(item: Item) = work { if (item.id !in files) add(item) }

    /** The PC no longer holds a file. */
    fun proceed(item: Item) = work {
        val file = files[item.id]
        if (file == null) add(item) else if (file.step == Step.HELD && !file.holding) ask(file)
    }

    fun hold(id: String) = work {
        val file = files[id] ?: return@work
        file.holding = true
        say(ToPC("hold", id = id))
        halt(file)
    }

    fun cancel(id: String) = work {
        refuse(id)
        end(id)
    }

    fun receive(frame: ByteArray) = work {
        if (frame.size <= HEADER_SIZE) return@work
        val file = files[frame.toHexString(1, 1 + ID_SIZE)] ?: return@work // stopped meanwhile
        val length = frame.size - HEADER_SIZE
        val offset = ByteBuffer.wrap(frame).getLong(1 + ID_SIZE)
        // Anything else was on its way before the file was asked for again.
        if (offset == file.done && length <= file.item.size - file.done) store(file, frame, length)
    }

    /** The PC is back. */
    fun resume() = work {
        online = true
        files.values.filter { it.holding }.forEach { say(ToPC("hold", id = it.item.id)) }
        files.values.filter { it.step == Step.PAUSED }.forEach(::ask)
        advance()
    }

    /** The PC is away. */
    fun pause() = work {
        online = false
        files.values.filter { it.step == Step.MOVING }.forEach { show(it, Step.PAUSED) }
    }

    /** Drops an item the PC took off its list. A saved file stays. */
    fun drop(id: String) = work {
        refused -= id
        end(id)
    }

    /** Drops everything the PC no longer lists. */
    fun keep(ids: Set<String>) = work {
        files.keys.filterNot(ids::contains).forEach(::discard)
        folder.keep(ids)
        advance()
    }

    /** This PC does not come back, so nothing unfinished can go on. */
    fun clear() = work {
        refused.clear()
        files.keys.toList().forEach(::discard)
    }

    private fun work(block: () -> Unit) {
        scope.launch(worker) { block() }
    }

    private fun add(item: Item) {
        val file = Download(item)
        files[item.id] = file
        show(file, Step.QUEUED)
        advance()
    }

    /** Asks for the next file once nothing else is on its way. */
    private fun advance() {
        if (files.values.any { it.step == Step.MOVING || it.step == Step.PAUSED }) return
        files.values.firstOrNull { it.step == Step.QUEUED }?.let(::ask)
    }

    private fun ask(file: Download) {
        if (!online) {
            show(file, Step.PAUSED)
            return
        }
        attempt(file) {
            if (file.part == null) file.part = folder.create(file.item.id, file.item.name, file.item.size)
            file.acked = file.done
            say(ToPC("fetch", id = file.item.id, offset = file.done))
            show(file, Step.MOVING)
            finishIfComplete(file)
        }
    }

    private fun store(file: Download, frame: ByteArray, length: Int) = attempt(file) {
        file.part!!.write(frame, HEADER_SIZE)
        file.done += length
        if (file.done - file.acked >= ACK_EVERY || file.step == Step.HELD) acknowledge(file)
        show(file, file.step)
        finishIfComplete(file)
    }

    private fun acknowledge(file: Download) {
        file.acked = file.done
        say(ToPC("got", id = file.item.id, offset = file.done))
    }

    private fun finishIfComplete(file: Download) {
        if (file.done < file.item.size) return
        file.part!!.finish()
        files -= file.item.id
        say(ToPC("saved", id = file.item.id))
        changed(file.item.id, Progress(Step.SAVED, file.done))
        advance()
    }

    private fun halt(file: Download) {
        show(file, Step.HELD)
        advance()
    }

    private fun end(id: String) {
        discard(id)
        advance()
    }

    private fun discard(id: String) {
        val file = files.remove(id) ?: return
        file.part?.discard()
        changed(id, null)
    }

    private fun attempt(file: Download, action: () -> Unit) {
        try {
            action()
        } catch (error: IOException) {
            refuse(file.item.id)
            end(file.item.id)
            changed(file.item.id, Progress(Step.FAILED, error = explain(error)))
        }
    }

    private fun refuse(id: String) {
        refused += id
        say(ToPC("stop", id = id))
    }

    private fun show(file: Download, step: Step) {
        file.step = step
        changed(file.item.id, Progress(step, file.done))
    }

    private fun explain(error: IOException) = when (error) {
        is NoSpaceException -> "There is not enough free space on this phone. Make some room, then send it again."
        else -> "This phone could not save it. Send it again. (${error.message})"
    }
}
