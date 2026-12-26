package io.github.vorpilo.glide

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val PROTOCOL_VERSION = 1
const val FRAME_JSON: Byte = 1
const val FRAME_DATA: Byte = 2

/** One entry of the list, as the PC describes it. */
@Serializable
data class Item(
    val id: String,
    val kind: Kind,
    val from: Side,
    val status: String,
    val time: String = "",
    val text: String = "",
    val name: String = "",
    val size: Long = 0,
    val done: Long = 0,
    val error: String = "",
    val ask: Boolean = false, // meant for an earlier phone, so this one only saves it on request
) {
    val isFinished get() = status == "done" || status == "failed" || status == "stopped"
    val isUnfinished get() = status == "ready" || status == "moving" || status == "paused" || status == "held"
}

@Serializable
enum class Kind {
    @SerialName("text") TEXT,
    @SerialName("file") FILE,
}

@Serializable
enum class Side {
    @SerialName("pc") PC,
    @SerialName("phone") PHONE,
}

/** Any JSON message from the PC. */
@Serializable
class FromPC(
    val type: String,
    val state: String = "",
    val pc: String = "",
    val token: String = "",
    val left: Int = 0,
    val item: Item? = null,
    val id: String = "",
    val offset: Long = 0,
)

/** Any JSON message to the PC. Fields without a value are left out. */
@Serializable
class ToPC(
    val type: String,
    val version: Int = 0,
    val device: String = "",
    val token: String = "",
    val name: String = "",
    val pin: String = "",
    val id: String = "",
    val text: String = "",
    val offset: Long = 0,
    val size: Long = 0,
)

private val json = Json { ignoreUnknownKeys = true }

fun ToPC.encode(): ByteArray = byteArrayOf(FRAME_JSON) + json.encodeToString(this).toByteArray()

/** Throws IllegalArgumentException for a message that makes no sense. */
fun decode(message: ByteArray): FromPC = json.decodeFromString(message.decodeToString(startIndex = 1))
