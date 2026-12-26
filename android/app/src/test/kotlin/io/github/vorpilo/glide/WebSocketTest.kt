package io.github.vorpilo.glide

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.experimental.xor
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test plays the PC, byte by byte. */
class WebSocketTest {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val events = LinkedBlockingQueue<Any>()
    private val client = WebSocket(
        SocketFactory.getDefault(),
        object : WebSocket.Listener {
            override fun received(message: ByteArray) = events.put(message)
            override fun closed() = events.put("closed")
        },
    )
    private lateinit var pc: Socket
    private lateinit var input: DataInputStream

    @After
    fun hangUp() {
        if (::pc.isInitialized) pc.close()
        server.close()
    }

    private fun send(message: ByteArray) = client.send(ByteArray(HEADER_ROOM) + message)

    private fun next(): Any? = events.poll(5, TimeUnit.SECONDS)

    private fun connect(accept: (key: String) -> String = ::acceptFor) {
        client.open("127.0.0.1", server.localPort, "/connect")
        pc = server.accept().apply { soTimeout = 5_000 }
        input = DataInputStream(pc.getInputStream())
        val lines = generateSequence { readLine() }.takeWhile(String::isNotEmpty).toList()
        assertEquals("GET /connect HTTP/1.1", lines.first())
        val key = lines.first { it.startsWith("Sec-WebSocket-Key: ") }.substringAfter(": ")
        val answer = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: ${accept(key)}\r\n\r\n"
        pc.getOutputStream().write(answer.toByteArray())
    }

    private fun readLine() = buildString {
        while (!endsWith("\r\n")) append(Char(input.readUnsignedByte()))
    }.trimEnd()

    private fun acceptFor(key: String): String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
    )

    private fun say(vararg bytes: Int) = pc.getOutputStream().write(ByteArray(bytes.size) { bytes[it].toByte() })

    /** Reads one frame from the phone and takes its mask off. */
    private fun hear(): Pair<Int, ByteArray> {
        val first = input.readUnsignedByte()
        val second = input.readUnsignedByte()
        assertTrue("a client has to mask", second >= 0x80)
        val size = when (val short = second - 0x80) {
            126 -> input.readUnsignedShort()
            127 -> input.readLong().toInt()
            else -> short
        }
        val mask = ByteArray(4).also(input::readFully)
        val payload = ByteArray(size).also(input::readFully)
        return first to ByteArray(size) { payload[it] xor mask[it % 4] }
    }

    @Test
    fun carriesMessagesOfAllSizesBothWays() {
        connect()
        for (size in listOf(0, 1, 7, 125, 126, 65_535, 65_536, 300_001)) {
            val message = ByteArray(size) { (it * 31).toByte() }
            assertTrue(send(message))
            val (kind, payload) = hear()
            assertEquals(0x82, kind)
            assertArrayEquals(message, payload)

            when {
                size < 126 -> say(0x82, size)
                size <= 0xFFFF -> say(0x82, 126, size shr 8, size)
                else -> say(0x82, 127, 0, 0, 0, 0, size shr 24, size shr 16, size shr 8, size)
            }
            pc.getOutputStream().write(message)
            assertArrayEquals(message, next() as ByteArray)
        }
    }

    @Test
    fun answersSignsOfLife() {
        connect()
        say(0x89, 2, 5, 6)
        val (kind, payload) = hear()
        assertEquals(0x8A, kind)
        assertArrayEquals(byteArrayOf(5, 6), payload)
    }

    @Test
    fun saysGoodbyeAfterTheLastMessage() {
        connect()
        send(byteArrayOf(1))
        client.close()
        assertFalse(send(byteArrayOf(2)))
        assertEquals(0x82, hear().first)
        assertEquals(0x88, hear().first)
        assertNull(events.peek())
        say(0x88, 0)
        assertEquals("closed", next())
        assertEquals(-1, pc.getInputStream().read())
    }

    @Test
    fun answersAGoodbye() {
        connect()
        say(0x88, 2, 3, 0xE8)
        assertEquals(0x88, hear().first)
        assertEquals("closed", next())
        assertFalse(send(byteArrayOf(1)))
    }

    @Test
    fun endsWhenTheConnectionBreaks() {
        connect()
        pc.close()
        assertEquals("closed", next())
        assertFalse(send(byteArrayOf(1)))
    }

    @Test
    fun refusesAnybodyElse() {
        connect { "something else" }
        assertEquals("closed", next())
    }

    @Test
    fun refusesFramesThePCNeverSends() {
        val tooLong = intArrayOf(0x82, 127, 0, 0, 0, 0, 0, 9, 0, 0)
        val part = intArrayOf(0x02, 1, 1)
        val masked = intArrayOf(0x82, 0x81, 0, 0, 0, 0, 1)
        val text = intArrayOf(0x81, 1, 65)
        val longPing = intArrayOf(0x89, 126, 0, 126)
        for (frame in listOf(tooLong, part, masked, text, longPing)) {
            connect()
            say(*frame)
            assertEquals("closed", next())
            pc.close()
        }
    }
}
