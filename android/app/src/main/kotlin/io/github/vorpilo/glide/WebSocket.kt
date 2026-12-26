package io.github.vorpilo.glide

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.experimental.xor
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel as Queue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private const val CONNECT_TIME = 5_000
private const val SILENCE = 25_000 // the PC asks for a sign of life every 10 seconds
private const val MAX_RECEIVED = (512 shl 10) + 16 // like internal/secure on the PC
private const val MAX_ANSWER = 8 shl 10
private const val MAX_CONTROL = 125
private const val ACCEPT_SUFFIX = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11" // from RFC 6455

/** What a message has to leave free at its start. */
const val HEADER_ROOM = 14
private const val MASK_SIZE = 4
private const val BLOCK = 1024 // numbers that fit the fastest memory of the processor

private const val FINAL = 0x80
private const val MASKED = 0x80
private const val BINARY = 2
private const val CLOSE = 8
private const val PING = 9
private const val PONG = 10
private val goodbye = byteArrayOf(0x03, 0xE8.toByte()) // 1000, a normal end

private val random = SecureRandom()

/**
 * The part of a WebSocket client (RFC 6455) that Glide needs: whole binary messages to and from the
 * PC. It works in large pieces, because Android gives an app little processor time while its files
 * move in the background. The PC never splits a message, so a split one ends the connection.
 *
 * The listener is called from one thread, closed exactly once at the end.
 */
class WebSocket(private val sockets: SocketFactory, private val listener: Listener) {
    interface Listener {
        fun received(message: ByteArray)
        fun closed()
    }

    private val outgoing = Queue<Frame>(Queue.UNLIMITED)

    fun open(host: String, port: Int, path: String) {
        thread(name = "glide-socket", isDaemon = true) {
            try {
                sockets.createSocket().use { talk(it, InetSocketAddress(host, port), path) }
            } catch (_: IOException) {
                // The PC is away or the connection broke, and closed says so.
            } finally {
                outgoing.close()
                listener.closed()
            }
        }
    }

    /**
     * Queues the message that starts at [HEADER_ROOM] and takes over the array. Returns false once
     * the connection is over.
     */
    fun send(message: ByteArray): Boolean = outgoing.trySend(frame(BINARY, message)).isSuccess

    /** Says goodbye after everything queued. The PC ends the connection then. */
    fun close() {
        outgoing.trySend(control(CLOSE, goodbye))
        outgoing.close()
    }

    private fun talk(socket: Socket, address: InetSocketAddress, path: String) {
        socket.tcpNoDelay = true
        socket.soTimeout = SILENCE
        socket.connect(address, CONNECT_TIME)
        val input = DataInputStream(socket.getInputStream().buffered(64 shl 10))
        greet(socket, input, "${address.hostString}:${address.port}", path)
        val writing = CoroutineScope(Dispatchers.IO).launch { write(socket) }
        listen(input)
        close()
        runBlocking { withTimeoutOrNull(1.seconds) { writing.join() } }
    }

    private fun greet(socket: Socket, input: DataInputStream, host: String, path: String) {
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        val request = listOf(
            "GET $path HTTP/1.1",
            "Host: $host",
            "Connection: Upgrade",
            "Upgrade: websocket",
            "Sec-WebSocket-Version: 13",
            "Sec-WebSocket-Key: $key",
        )
        socket.getOutputStream().write(request.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())

        val answer = StringBuilder()
        while (!answer.endsWith("\r\n\r\n")) {
            if (answer.length == MAX_ANSWER) throw IOException("the answer is too long")
            answer.append(Char(input.readUnsignedByte()))
        }
        val lines = answer.lines()
        val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val digest = MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_SUFFIX).toByteArray())
        val isAccepted = lines.first().startsWith("HTTP/1.1 101 ") &&
            headers["sec-websocket-accept"] == Base64.getEncoder().encodeToString(digest)
        if (!isAccepted) throw IOException("the PC did not accept the connection")
    }

    private suspend fun write(socket: Socket) {
        try {
            val output = socket.getOutputStream()
            for (frame in outgoing) output.write(frame.bytes, frame.from, frame.bytes.size - frame.from)
        } catch (_: IOException) {
            socket.close() // wakes up the reader
        }
    }

    /** Hands out messages until the PC says goodbye. */
    private fun listen(input: DataInputStream) {
        while (true) {
            val kind = input.readUnsignedByte() - FINAL // negative for a part of a message
            val payload = ByteArray(readLength(input, if (kind == BINARY) MAX_RECEIVED else MAX_CONTROL))
            input.readFully(payload)
            when (kind) {
                BINARY -> listener.received(payload)
                PING -> outgoing.trySend(control(PONG, payload))
                PONG -> Unit
                CLOSE -> return
                else -> throw IOException("unexpected frame")
            }
        }
    }

    private fun readLength(input: DataInputStream, limit: Int): Int {
        val length = when (val short = input.readUnsignedByte()) {
            126 -> input.readUnsignedShort().toLong()
            127 -> input.readLong()
            in MASKED..0xFF -> throw IOException("only a client masks")
            else -> short.toLong()
        }
        if (length !in 0..limit) throw IOException("a frame of $length bytes")
        return length.toInt()
    }
}

private class Frame(val bytes: ByteArray, val from: Int)

/** Packs the payload in [bytes] from [HEADER_ROOM] on the way a client has to, with a random mask. */
private fun frame(kind: Int, bytes: ByteArray): Frame {
    val size = bytes.size - HEADER_ROOM
    val from = HEADER_ROOM - MASK_SIZE - if (size < 126) 2 else if (size <= 0xFFFF) 4 else 10
    val header = ByteBuffer.wrap(bytes, from, HEADER_ROOM - from).put((FINAL or kind).toByte())
    when {
        size < 126 -> header.put((MASKED or size).toByte())
        size <= 0xFFFF -> header.put((MASKED or 126).toByte()).putShort(size.toShort())
        else -> header.put((MASKED or 127).toByte()).putLong(size.toLong())
    }
    val mask = ByteArray(MASK_SIZE).also(random::nextBytes)
    header.put(mask)
    cover(bytes, mask)
    return Frame(bytes, from)
}

private fun control(kind: Int, payload: ByteArray) = frame(kind, ByteArray(HEADER_ROOM) + payload)

/** Works on whole blocks of numbers. Going byte by byte costs more than the encryption. */
private fun cover(bytes: ByteArray, mask: ByteArray) {
    val order = ByteOrder.nativeOrder()
    val wide = ByteBuffer.wrap(mask + mask).order(order).getLong()
    val size = bytes.size - HEADER_ROOM
    val whole = size - size % Long.SIZE_BYTES
    val numbers = ByteBuffer.wrap(bytes, HEADER_ROOM, whole).slice().order(order).asLongBuffer()
    val block = LongArray(minOf(BLOCK, numbers.remaining()))
    while (numbers.hasRemaining()) {
        val count = minOf(block.size, numbers.remaining())
        numbers.mark()
        numbers.get(block, 0, count)
        for (i in 0 until count) block[i] = block[i] xor wide
        numbers.reset()
        numbers.put(block, 0, count)
    }
    for (i in whole until size) bytes[HEADER_ROOM + i] = bytes[HEADER_ROOM + i] xor mask[i % MASK_SIZE]
}
