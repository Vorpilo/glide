package io.github.vorpilo.glide

import java.time.Instant
import java.util.UUID
import javax.net.SocketFactory
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_TEXT_BYTES = 200_000
private const val WAITING = "waiting"
private val undoTime = 5.seconds
private val partingTime = 2.seconds

/** What stands between the phone and the list. */
enum class Gate { SCAN, CONNECTING, UNREACHABLE, PIN, WAIT, DENIED, BUSY, ENDED, MOVED, OUTDATED }

data class State(
    val gate: Gate? = Gate.SCAN, // null once the phone is let in
    val pinTriesLeft: Int = 0, // after a wrong PIN
    val pc: String = "",
    val online: Boolean = false,
    val items: List<Item> = emptyList(),
    val files: Map<String, Progress> = emptyMap(), // files this phone moves or saved
    val again: Set<String> = emptySet(), // files from this phone that can be sent once more
    val removed: Set<String> = emptySet(), // out of sight, until the PC has removed them too
    val undoable: String? = null, // the last one of these, which can still come back
    val canGoBack: Boolean = false, // from scanning to the PC from before
) {
    val visible get() = items.filter { it.id !in removed }
    val isBusy get() = files.values.any { it.step == Step.MOVING }
    val hasMore get() = files.values.any { it.step != Step.SAVED && it.step != Step.FAILED }
}

fun newID(): String = UUID.randomUUID().toString().replace("-", "")

/**
 * Keeps the phone connected to the PC and holds what the screen shows. All of it runs on the one
 * thread of [scope]. The code is kept nowhere else, so once the app is gone only a new scan helps.
 */
class Session(
    private val scope: CoroutineScope,
    private val device: String,
    private val deviceName: String,
    folder: Folder,
    private val sockets: (host: String) -> SocketFactory,
) : Connection.Listener {
    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()

    private var code: Code? = null
    private var token = "" // lets this phone come back after a break
    private var connection: Connection? = null
    private var parting: Connection? = null // still has to tell the PC that it is over
    private var greeted = false
    private var retry: Job? = null
    private var failures = 0
    private var refusals = 0
    private val unsent = LinkedHashMap<String, Item>() // texts the PC has not confirmed
    private val synced = HashSet<String>()
    private val downloads = Downloads(
        scope = scope,
        folder = folder,
        say = { message -> scope.launch { if (current.value.online) connection?.send(message) } },
        changed = { id, progress -> scope.launch { mark(id, progress) } },
    )
    private val uploads = Uploads(
        scope = scope,
        say = { message -> scope.launch { if (current.value.online) connection?.send(message) } },
        changed = { id, progress -> scope.launch { mark(id, progress) } },
    )
    private val sources = HashMap<String, Source>() // files that are not on the PC yet
    private val cancelled = HashSet<String>() // the PC has yet to cancel these
    private var undoTimer: Job? = null

    /** Tries again at once after a break. */
    fun wake() {
        if (retry != null) connect()
    }

    /** Ends the session for good, so that the PC is free for another phone. */
    fun disconnect() {
        if (current.value.gate != null) return
        finishRemoval()
        if (say(ToPC("bye"))) parting = connection
        end()
    }

    /** Waits until the PC heard that the session is over, or cannot hear it any more. */
    suspend fun part() {
        withTimeoutOrNull(partingTime) { parting?.awaitEnd() }
        parting = null
    }

    fun scanned(code: Code) {
        leave()
        this.code = code
        unsent.clear()
        dropFiles()
        failures = 0
        refusals = 0
        current.value = State(gate = Gate.CONNECTING)
        connect()
    }

    fun scanAgain() {
        leave()
        current.update { it.copy(gate = Gate.SCAN, canGoBack = it.gate == null) }
    }

    fun tryAgain() {
        current.update { it.copy(gate = Gate.CONNECTING, canGoBack = false) }
        connect()
    }

    fun sendPIN(pin: String) {
        connection?.send(ToPC("pin", pin = pin))
    }

    /** Returns false for a text that is too long to send. */
    fun sendText(text: String): Boolean {
        if (text.toByteArray().size > MAX_TEXT_BYTES) return false
        val item = Item(newID(), Kind.TEXT, Side.PHONE, WAITING, Instant.now().toString(), text)
        unsent[item.id] = item
        put(item)
        if (current.value.online) deliver(item)
        return true
    }

    /** Saves a file that does not come by itself. */
    fun save(item: Item) = downloads.start(item)

    fun sendFiles(chosen: List<Source>) {
        for (source in chosen) {
            val time = Instant.now().toString()
            val item = Item(newID(), Kind.FILE, Side.PHONE, WAITING, time, name = source.name, size = source.size)
            sources[item.id] = source
            put(item)
            uploads.add(item.id, source)
        }
    }

    fun sendAgain(item: Item) {
        val source = sources[item.id] ?: return
        if (say(ToPC("remove", id = item.id))) {
            drop(item.id)
        } else {
            sources -= item.id
            current.update { it.copy(removed = it.removed + item.id) }
        }
        sendFiles(listOf(source))
    }

    fun hold(item: Item) = if (item.from == Side.PC) downloads.hold(item.id) else uploads.hold(item.id)

    /** Returns false while the PC is away. It is the one to say when a file goes on. */
    fun goOn(item: Item): Boolean = say(ToPC("resume", id = item.id))

    fun cancel(item: Item) {
        if (item.from == Side.PC) downloads.cancel(item.id) else uploads.cancel(item.id)
        if (item.status == WAITING) {
            drop(item.id) // the PC never heard of it
            return
        }
        cancelled += item.id
        put(item.copy(status = "stopped"))
        refreshAgain()
    }

    /** Takes everything finished off the list. Returns false while the PC is away. */
    fun clear(): Boolean = say(ToPC("clear"))

    /** Takes an item out of sight. The PC hears about it once there is no way back. */
    fun remove(item: Item) {
        finishRemoval()
        current.update { it.copy(removed = it.removed + item.id, undoable = item.id) }
        undoTimer = scope.launch {
            delay(undoTime)
            finishRemoval()
        }
    }

    fun undoRemoval() {
        undoTimer?.cancel()
        current.update { it.copy(removed = it.removed - setOfNotNull(it.undoable), undoable = null) }
    }

    private fun finishRemoval() {
        undoTimer?.cancel()
        val id = current.value.undoable ?: return
        current.update { it.copy(undoable = null) }
        say(ToPC("remove", id = id))
    }

    /** Returns false while the PC is away. */
    private fun say(message: ToPC): Boolean {
        if (!current.value.online) return false
        connection?.send(message)
        return true
    }

    override fun opened(connection: Connection) = onSession(connection) {
        greeted = true
        connection.send(
            ToPC("hello", PROTOCOL_VERSION, device, token, deviceName),
        )
    }

    override fun received(connection: Connection, message: ByteArray) {
        when (message.firstOrNull()) {
            FRAME_DATA -> downloads.receive(message)
            FRAME_JSON -> understand(connection, message)
        }
    }

    private fun understand(connection: Connection, message: ByteArray) {
        val said = try {
            decode(message)
        } catch (_: IllegalArgumentException) {
            connection.close()
            return
        }
        onSession(connection) {
            refusals = 0
            hear(said)
        }
    }

    override fun closed(connection: Connection, heard: Boolean) = onSession(connection) { lost(heard) }

    /** Runs [block] on the session's thread unless the connection was replaced by then. */
    private fun onSession(connection: Connection, block: () -> Unit) {
        scope.launch { if (connection === this@Session.connection) block() }
    }

    private fun connect() {
        val code = code ?: return
        retry?.cancel()
        retry = null
        greeted = false
        if (current.value.gate == Gate.SCAN) current.update { it.copy(gate = Gate.CONNECTING) }
        connection = Connection(code, sockets(code.host), this)
    }

    private fun lost(heard: Boolean) {
        connection = null
        // Greeted but never answered: the PC does not know this key any more.
        refusals = if (greeted && !heard) refusals + 1 else 0
        failures++
        goOffline()
        if (refusals >= 2) {
            end()
            return
        }
        if (current.value.gate != null && failures > 1) current.update { it.copy(gate = Gate.UNREACHABLE) }
        retry = scope.launch {
            delay(failures.coerceAtMost(4).seconds)
            connect()
        }
    }

    /** Forgets the PC. Only a new code helps. */
    private fun end() {
        leave()
        code = null
        token = ""
        unsent.clear()
        dropFiles()
        current.value = State(gate = Gate.ENDED)
    }

    /** Ends the connection for good, until the user does something. */
    private fun leave() {
        retry?.cancel()
        retry = null
        val old = connection
        connection = null
        goOffline()
        old?.close()
    }

    private fun goOffline() {
        current.update { it.copy(online = false) }
        downloads.pause()
        uploads.pause()
    }

    private fun dropFiles() {
        downloads.clear()
        uploads.clear()
        sources.clear()
        cancelled.clear()
        undoTimer?.cancel()
    }

    private fun hear(said: FromPC) {
        when (said.type) {
            "state" -> show(said)
            "item" -> said.item?.let {
                synced += it.id
                unsent -= it.id
                hearItem(it)
            }
            "synced" -> {
                keep { it.id in synced || it.id in unsent || it.id in sources }
                downloads.keep(synced.toSet())
            }
            "next" -> connection?.let { uploads.start(said.id, said.offset, it::send) }
            "ack" -> connection?.let { uploads.acknowledge(said.id, said.offset, it::send) }
            "resume" -> current.value.items.find { it.id == said.id }?.let(downloads::proceed)
            "remove" -> drop(said.id)
        }
    }

    private fun hearItem(item: Item) {
        if (item.id !in cancelled || !item.isUnfinished) {
            cancelled -= item.id
            put(item)
        }
        if (item.id in current.value.removed && item.id != current.value.undoable) say(ToPC("remove", id = item.id))
        if (item.kind != Kind.FILE) return
        if (item.from == Side.PC) downloads.heard(item) else uploads.heard(item)
        if (item.status == "done") sources -= item.id
        refreshAgain()
    }

    private fun drop(id: String) {
        sources -= id
        cancelled -= id
        downloads.drop(id)
        uploads.drop(id)
        if (current.value.undoable == id) undoTimer?.cancel()
        keep { it.id != id }
        refreshAgain()
    }

    private fun refreshAgain() = current.update { state ->
        val over = state.items.filter { it.status == "stopped" || it.status == "failed" }
        state.copy(again = over.mapNotNullTo(HashSet()) { item -> item.id.takeIf(sources::containsKey) })
    }

    private fun show(said: FromPC) {
        if (said.pc.isNotEmpty()) current.update { it.copy(pc = said.pc) }
        val gate = when (said.state) {
            "ready" -> return enter(said.token)
            "pin" -> Gate.PIN
            "wait" -> Gate.WAIT
            "busy" -> Gate.BUSY
            "denied" -> Gate.DENIED
            "moved" -> Gate.MOVED
            "outdated" -> Gate.OUTDATED
            else -> return end()
        }
        current.update { it.copy(gate = gate, pinTriesLeft = said.left) }
        if (gate != Gate.PIN && gate != Gate.WAIT) leave()
    }

    private fun enter(token: String) {
        this.token = token
        failures = 0
        synced.clear()
        current.update { it.copy(gate = null, online = true) }
        unsent.values.forEach(::deliver)
        downloads.resume()
        uploads.resume()
    }

    private fun deliver(item: Item) {
        connection?.send(ToPC("text", id = item.id, text = item.text))
    }

    private fun put(item: Item) = current.update { state ->
        val at = state.items.indexOfFirst { it.id == item.id }
        state.copy(items = if (at < 0) state.items + item else state.items.toMutableList().also { it[at] = item })
    }

    private fun mark(id: String, progress: Progress?) = current.update { state ->
        val known = progress != null && state.items.any { it.id == id }
        state.copy(files = if (known) state.files + (id to progress) else state.files - id)
    }

    private fun keep(wanted: (Item) -> Boolean) = current.update { state ->
        val items = state.items.filter(wanted)
        val ids = items.mapTo(HashSet()) { it.id }
        state.copy(
            items = items,
            files = state.files.filterKeys(ids::contains),
            removed = state.removed.filterTo(HashSet(), ids::contains),
            undoable = state.undoable?.takeIf(ids::contains),
        )
    }
}
