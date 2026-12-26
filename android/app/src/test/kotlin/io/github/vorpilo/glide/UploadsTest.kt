package io.github.vorpilo.glide

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MIB = 1 shl 20

class UploadsTest {
    private class MemorySource(override val name: String, val bytes: ByteArray, val told: Int = bytes.size) : Source {
        override val size get() = told.toLong()
        var open = 0

        override fun open(offset: Long): InputStream {
            open++
            val stream = bytes.inputStream(offset.toInt(), bytes.size - offset.toInt())
            return object : InputStream() {
                override fun read() = stream.read()
                override fun read(into: ByteArray, at: Int, length: Int) = stream.read(into, at, minOf(length, 100_000))
                override fun close() {
                    open--
                }
            }
        }
    }

    private val job = Job()
    private val said = mutableListOf<String>()
    private val got = HashMap<Char, ByteArray>()
    private val progress = HashMap<String, Progress?>()
    private var connected = true
    private val uploads = Uploads(
        scope = CoroutineScope(job),
        say = { said += "${it.type} ${it.id.last()}" + if (it.type == "send") " ${it.name} ${it.size}" else "" },
        changed = { id, now -> progress[id] = now },
    )

    private fun id(digit: Int) = "$digit".repeat(32)

    private fun file(digit: Int, size: Int, told: Int = size) =
        MemorySource("$digit.jpg", ByteArray(size) { (it * digit).toByte() }, told)

    private fun item(digit: Int, status: String) = Item(id(digit), Kind.FILE, Side.PHONE, status)

    /** Puts frames together like the PC and insists on their order. */
    private fun take(frame: ByteArray): Boolean {
        if (!connected) return false
        val head = ByteBuffer.wrap(frame)
        assertEquals(FRAME_DATA, head.get())
        val digit = frame.toHexString(1, 17).last()
        val before = got[digit] ?: ByteArray(0)
        assertEquals(before.size.toLong(), head.getLong(17))
        got[digit] = before + frame.copyOfRange(HEADER_SIZE, frame.size)
        return true
    }

    private fun size(digit: Char) = got[digit]?.size ?: 0

    private fun start(digit: Int, offset: Int = 0) = uploads.start(id(digit), offset.toLong(), ::take)

    private fun acknowledge(digit: Int, offset: Int) = uploads.acknowledge(id(digit), offset.toLong(), ::take)

    private fun heard(): List<String> = runBlocking {
        job.children.forEach { it.join() }
        said.toList().also { said.clear() }
    }

    @Test
    fun sendsFilesOneAfterAnotherWithinTheWindow() {
        val (first, second) = listOf(file(1, 9 * MIB + 7), file(2, 0))
        uploads.resume()
        uploads.add(id(1), first)
        uploads.add(id(2), second)
        assertEquals(listOf("send 1 1.jpg ${9 * MIB + 7}"), heard())
        start(1)
        heard()
        assertEquals(4 * MIB, size('1'))
        acknowledge(1, 3 * MIB)
        heard()
        assertEquals(7 * MIB, size('1'))
        acknowledge(1, 7 * MIB)
        heard()
        assertArrayEquals(first.bytes, got['1'])
        assertEquals(Progress(Step.MOVING, 7L * MIB), progress[id(1)])
        uploads.heard(item(1, "done"))
        assertEquals(listOf("send 2 2.jpg 0"), heard())
        start(2)
        uploads.heard(item(2, "done"))
        heard()
        assertNull(progress[id(2)])
        assertEquals(0, first.open)
    }

    @Test
    fun goesOnWhereThePCStopped() {
        val source = file(1, 6 * MIB)
        uploads.resume()
        uploads.add(id(1), source)
        start(1)
        heard()
        connected = false
        acknowledge(1, MIB)
        uploads.pause()
        heard()
        assertEquals(Step.PAUSED, progress[id(1)]?.step)
        assertEquals(0, source.open)
        connected = true
        uploads.resume()
        assertEquals(listOf("send 1 1.jpg ${6 * MIB}"), heard())
        got['1'] = got.getValue('1').copyOf(2 * MIB) // the rest was lost on the way
        start(1, 2 * MIB)
        acknowledge(1, 4 * MIB)
        heard()
        assertArrayEquals(source.bytes, got['1'])
    }

    @Test
    fun aHeldFileLetsTheNextOneGo() {
        uploads.resume()
        uploads.add(id(1), file(1, 6 * MIB))
        uploads.add(id(2), file(2, 10))
        start(1)
        uploads.hold(id(1))
        assertEquals(listOf("send 1 1.jpg ${6 * MIB}", "hold 1", "send 2 2.jpg 10"), heard())
        start(1, 4 * MIB) // the PC said this before it heard of the pause
        heard()
        assertEquals(4 * MIB, size('1'))
        uploads.heard(item(1, "held"))
        start(1, 4 * MIB)
        heard()
        assertEquals(6 * MIB, size('1'))
    }

    @Test
    fun repeatsAPauseThatTheBreakSwallowed() {
        uploads.resume()
        uploads.add(id(1), file(1, 10))
        heard()
        uploads.pause()
        uploads.hold(id(1))
        heard()
        uploads.resume()
        assertEquals(listOf("hold 1"), heard())
    }

    @Test
    fun cancelsFiles() {
        val source = file(1, 6 * MIB)
        uploads.resume()
        uploads.add(id(1), source)
        uploads.add(id(2), file(2, 1))
        uploads.add(id(3), file(3, 1))
        start(1)
        heard()
        uploads.cancel(id(3)) // the PC does not know it yet
        uploads.cancel(id(1))
        assertEquals(listOf("stop 1", "send 2 2.jpg 1"), heard())
        assertEquals(0, source.open)
        uploads.heard(item(1, "moving"))
        assertEquals(listOf("stop 1"), heard())
    }

    @Test
    fun tellsWhenAFileCannotBeRead() {
        uploads.resume()
        uploads.add(id(1), file(1, 10, told = 20))
        start(1)
        assertEquals(listOf("send 1 1.jpg 20", "stop 1"), heard())
        assertEquals(Step.FAILED, progress[id(1)]?.step)
        uploads.add(
            id(2),
            object : Source {
                override val name = "2.jpg"
                override val size = 5L
                override fun open(offset: Long) = throw IOException("gone")
            },
        )
        start(2)
        heard()
        assertTrue("moved" in progress[id(2)]!!.error)
    }

    @Test
    fun namesPicturesByTheTimeTheyWereTaken() {
        val taken = 1_798_290_000_000
        assertEquals("Photo 2026-12-26 13.00.00.jpg", nameFor("1000012345.jpg", "image/jpeg", taken, ZoneOffset.UTC))
        assertEquals("Video 2026-12-26 13.00.00.mp4", nameFor("77.mp4", "video/mp4", taken, ZoneOffset.UTC))
        assertEquals("1000012345.jpg", nameFor("1000012345.jpg", "image/jpeg", 0, ZoneOffset.UTC))
        assertEquals("beach.day.jpg", nameFor("beach.day.jpg", "image/jpeg", taken, ZoneOffset.UTC))
    }
}
