package io.github.vorpilo.glide

import kotlin.io.encoding.Base64

/** What a QR code from the PC holds: where Glide listens and the pairing key. */
class Code(val host: String, val port: Int, val key: ByteArray) {
    override fun toString() =
        "http://$host:$port/#${Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(key)}"

    companion object {
        private val shape = Regex("""http://(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})/#([A-Za-z0-9_-]{43})""")

        /** Returns null for anything that is not a code from Glide on a local network. */
        fun read(text: String): Code? {
            val (host, port, key) = shape.matchEntire(text)?.destructured ?: return null
            if (!isLocal(host.split('.').map(String::toInt)) || port.toInt() !in 1..65535) return null
            // The last of the 43 letters may carry bits that belong to no byte.
            val bytes = try {
                Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(key)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return Code(host, port.toInt(), bytes)
        }

        private fun isLocal(ip: List<Int>): Boolean {
            val (a, b) = ip
            return ip.all { it <= 255 } &&
                (a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b in 16..31 || a == 169 && b == 254)
        }
    }
}
