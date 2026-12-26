package io.github.vorpilo.glide

import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred

/**
 * One encrypted connection to the PC. The listener is called from one background thread: opened once
 * messages can be sent, received for each message, and closed once at the end.
 */
class Connection(private val code: Code, sockets: SocketFactory, private val listener: Listener) {
    interface Listener {
        fun opened(connection: Connection)
        fun received(connection: Connection, message: ByteArray)

        /** [heard] tells whether the PC ever answered with the right key. */
        fun closed(connection: Connection, heard: Boolean)
    }

    private val lock = Any()
    private var channel: Channel? = null
    private var heard = false
    private val ended = CompletableDeferred<Unit>()

    private val socket = WebSocket(
        sockets,
        object : WebSocket.Listener {
            override fun received(message: ByteArray) = receive(message)
            override fun closed() {
                ended.complete(Unit)
                listener.closed(this@Connection, heard)
            }
        },
    )

    init {
        socket.open(code.host, code.port, "/connect")
    }

    fun send(message: ToPC) = send(message.encode())

    /** Returns false once the connection is gone. The array is free again right away. */
    fun send(message: ByteArray): Boolean = synchronized(lock) {
        // Messages are numbered, so they have to leave in the order they are sealed.
        channel?.let { socket.send(it.seal(message, HEADER_ROOM)) } ?: false
    }

    /** Ends the connection after everything that was sent. */
    fun close() = socket.close()

    suspend fun awaitEnd() = ended.await()

    private fun receive(bytes: ByteArray) {
        val open = channel
        if (open == null) {
            start(bytes)
            return
        }
        val message = open.open(bytes)
        if (message == null) {
            close()
            return
        }
        heard = true
        listener.received(this, message)
    }

    private fun start(theirs: ByteArray) {
        val started = try {
            Channel.start(code.key, theirs)
        } catch (_: IllegalArgumentException) {
            return close()
        } catch (_: IllegalStateException) {
            return close()
        }
        synchronized(lock) {
            socket.send(ByteArray(HEADER_ROOM) + started.publicKey)
            channel = started.channel
        }
        listener.opened(this)
    }
}
