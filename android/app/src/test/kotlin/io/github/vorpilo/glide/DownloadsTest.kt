package io.github.vorpilo.glide

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MIB = 1 shl 20

class DownloadsTest {
    private class MemoryFolder : Folder {
        val saved = HashMap<String, ByteArray>()
        val unfinished = HashSet<String>()
        var problem: IOException? = null

        override fun tidy() = unfinished.clear()

        override fun create(id: String, name: String, size: Long): Part {
            val bytes = ByteArrayOutputStream()
            unfinished += id
            return object : Part {
                override fun write(bytes: ByteArray, from: Int) {
                    problem?.let { throw it }
                    bytesOf(bytes, from)
                }

                override fun finish() {
                    unfinished -= id
                    saved[id] = bytes.toByteArray()
                }

                override fun discard() {
                    unfinished -= id
                }

                private fun bytesOf(frame: ByteArray, from: Int) = bytes.write(frame, from, frame.size - from)
            }
        }

        override fun holds(id: String) = id in saved

        override fun keep(ids: Set<String>) {
            saved.keys.retainAll(ids)
        }
    }

    private val job = Job()
    private val folder = MemoryFolder()
    private val said = mutableListOf<String>()
    private val progress = HashMap<String, Progress?>()
    private val downloads = Downloads(
        scope = CoroutineScope(job),
        folder = folder,
        say = { said += "${it.type} ${it.id.last()} ${it.offset}" },
        changed = { id, now -> progress[id] = now },
    )

    private fun file(digit: Int, size: Int = 3 * MIB, status: String = "ready", ask: Boolean = false) =
        Item("$digit".repeat(32), Kind.FILE, Side.PC, status, name = "$digit.pdf", size = size.toLong(), ask = ask)

    private fun send(item: Item, offset: Int, length: Int) {
        val head = ByteBuffer.allocate(25).put(FRAME_DATA).put(item.id.hexToByteArray()).putLong(offset.toLong())
        downloads.receive(head.array() + ByteArray(length) { (offset + it).toByte() })
    }

    /** Lets the work so far finish and returns what was said to the PC. */
    private fun heard(): List<String> = runBlocking {
        job.children.forEach { it.join() }
        said.toList().also { said.clear() }
    }

    private fun step(item: Item) = progress[item.id]?.step

    @Test
    fun savesFilesOneAfterAnother() {
        val (first, empty, last) = listOf(file(1), file(2, size = 0), file(3, size = 10))
        downloads.resume()
        listOf(first, empty, last).forEach(downloads::heard)
        assertEquals(listOf("fetch 1 0"), heard())
        assertEquals(Step.QUEUED, step(last))
        for (part in 0 until 6) send(first, part * MIB / 2, MIB / 2)
        assertEquals(
            listOf("got 1 $MIB", "got 1 ${2 * MIB}", "got 1 ${3 * MIB}", "saved 1 0", "fetch 2 0", "saved 2 0", "fetch 3 0"),
            heard(),
        )
        send(last, 0, 10)
        assertEquals(listOf("saved 3 0"), heard())
        assertArrayEquals(ByteArray(3 * MIB) { it.toByte() }, folder.saved[first.id])
        assertEquals(setOf(first.id, empty.id, last.id), folder.saved.keys)
        assertEquals(Step.SAVED, step(first))
    }

    @Test
    fun goesOnAfterABreak() {
        val item = file(1)
        downloads.resume()
        downloads.heard(item)
        send(item, 0, 100)
        downloads.pause()
        send(item, 100, 50) // was still on its way
        heard()
        assertEquals(Step.PAUSED, step(item))
        downloads.resume()
        downloads.heard(file(1, status = "paused"))
        assertEquals(listOf("fetch 1 150"), heard())
        send(item, 100, 50)
        send(item, 150, 3 * MIB - 150)
        heard()
        assertArrayEquals(ByteArray(3 * MIB) { it.toByte() }, folder.saved[item.id])
    }

    @Test
    fun aHeldFileLetsTheNextOneGo() {
        val (first, second) = listOf(file(1), file(2))
        downloads.resume()
        downloads.heard(first)
        downloads.heard(second)
        send(first, 0, 70)
        downloads.heard(file(1, status = "held"))
        assertEquals(listOf("fetch 1 0", "got 1 70", "fetch 2 0"), heard())
        assertEquals(Step.HELD, step(first))
        downloads.heard(file(1, status = "paused"))
        downloads.proceed(first)
        assertEquals(listOf("fetch 1 70"), heard())
    }

    @Test
    fun saysAgainWhatTheBreakSwallowed() {
        val item = file(1, size = 5)
        downloads.resume()
        downloads.heard(item)
        send(item, 0, 5)
        heard()
        downloads.heard(file(1, size = 5, status = "paused"))
        assertEquals(listOf("saved 1 0"), heard())
    }

    @Test
    fun leavesFilesForAnEarlierPhoneAlone() {
        val item = file(1, ask = true)
        downloads.resume()
        downloads.heard(item)
        assertEquals(emptyList<String>(), heard())
        downloads.start(item)
        assertEquals(listOf("fetch 1 0"), heard())
    }

    @Test
    fun cleansUpWhatIsNotWanted() {
        val (cancelled, removed, unlisted) = listOf(file(1), file(2), file(3))
        downloads.resume()
        listOf(cancelled, removed, unlisted).forEach(downloads::heard)
        send(cancelled, 0, 9)
        heard()
        assertTrue(cancelled.id in folder.unfinished)
        downloads.heard(file(1, status = "stopped"))
        downloads.drop(removed.id)
        assertEquals(listOf("fetch 2 0", "fetch 3 0"), heard())
        downloads.keep(emptySet())
        send(cancelled, 9, 9)
        assertEquals(emptyList<String>(), heard())
        assertTrue(folder.unfinished.isEmpty())
        assertNull(progress[unlisted.id])
    }

    @Test
    fun tellsWhyAFileFailed() {
        val (item, next) = listOf(file(1), file(2))
        downloads.resume()
        downloads.heard(item)
        downloads.heard(next)
        folder.problem = NoSpaceException()
        send(item, 0, 9)
        assertEquals(listOf("fetch 1 0", "stop 1 0", "fetch 2 0"), heard())
        downloads.heard(file(1, status = "stopped"))
        heard()
        assertEquals(Step.FAILED, step(item))
        assertTrue("free space" in progress[item.id]!!.error)
        assertFalse(item.id in folder.unfinished)
    }

    @Test
    fun holdsAndCancelsFromThePhone() {
        val (item, next) = listOf(file(1), file(2))
        downloads.resume()
        downloads.heard(item)
        downloads.heard(next)
        downloads.hold(item.id)
        assertEquals(listOf("fetch 1 0", "hold 1 0", "fetch 2 0"), heard())
        downloads.proceed(item) // said before the PC heard of the pause
        assertEquals(emptyList<String>(), heard())
        downloads.heard(file(1, status = "held"))
        downloads.proceed(item)
        assertEquals(listOf("got 1 0", "fetch 1 0"), heard())
        downloads.cancel(item.id)
        downloads.heard(file(1, status = "moving"))
        assertEquals(listOf("stop 1 0", "stop 1 0"), heard())
        downloads.heard(file(1, status = "stopped"))
        assertEquals(emptyList<String>(), heard())
        assertNull(progress[item.id])
    }

    @Test
    fun ignoresFramesThatMakeNoSense() {
        val item = file(1, size = 10)
        downloads.resume()
        downloads.heard(item)
        downloads.receive(byteArrayOf(FRAME_DATA))
        send(item, 0, 11)
        send(item, 5, 5)
        heard()
        assertEquals(0L, progress[item.id]?.done)
    }

    @Test
    fun shortensNamesButKeepsTheEnding() {
        assertEquals("photo.jpg", shorten("photo.jpg"))
        val long = shorten("நீளமான பெயர் ".repeat(20) + ".pdf")
        assertTrue(long.toByteArray().size in 190..200)
        assertTrue(long.endsWith(".pdf"))
        assertFalse('\uFFFD' in long)
    }
}
