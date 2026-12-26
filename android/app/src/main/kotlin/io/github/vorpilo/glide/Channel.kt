package io.github.vorpilo.glide

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

const val KEY_SIZE = 32
private const val TAG_SIZE = 16
private const val NONCE_SIZE = 12

/**
 * The phone side of the encrypted connection. It matches internal/secure on the PC: HKDF-SHA512
 * turns the key from the QR code and a fresh X25519 secret into two one-time keys, and every
 * message is sealed with ChaCha20-Poly1305 under its own number.
 */
class Channel private constructor(private val incoming: Stream, private val outgoing: Stream) {
    /** Leaves [room] free bytes in front of the sealed message. */
    fun seal(message: ByteArray, room: Int = 0): ByteArray = outgoing.seal(message, room)

    /** Returns null for a message that was not sealed by the PC at this position. */
    fun open(sealed: ByteArray): ByteArray? = incoming.open(sealed)

    class Started(val channel: Channel, val publicKey: ByteArray)

    companion object {
        /**
         * Answers the PC's public key. The returned public key has to be sent to the PC as it is.
         * Throws IllegalArgumentException or IllegalStateException for a key nobody honest sends.
         */
        fun start(
            pairingKey: ByteArray,
            theirs: ByteArray,
            private: X25519PrivateKeyParameters = X25519PrivateKeyParameters(SecureRandom()),
        ): Started {
            require(theirs.size == KEY_SIZE) { "a public key has $KEY_SIZE bytes" }
            val shared = ByteArray(KEY_SIZE)
            X25519Agreement().apply { init(private) }
                .calculateAgreement(X25519PublicKeyParameters(theirs, 0), shared, 0)
            val ours = private.generatePublicKey().encoded
            val secret = pairingKey + shared
            val salt = theirs + ours
            val channel = Channel(
                incoming = Stream(derive(secret, salt, "glide/2 app pc to phone")),
                outgoing = Stream(derive(secret, salt, "glide/2 app phone to pc")),
            )
            return Started(channel, ours)
        }

        private fun derive(secret: ByteArray, salt: ByteArray, direction: String): ByteArray {
            val key = ByteArray(KEY_SIZE)
            HKDFBytesGenerator(SHA512Digest()).apply {
                init(HKDFParameters(secret, salt, direction.toByteArray()))
                generateBytes(key, 0, key.size)
            }
            return key
        }
    }
}

/** One direction of a channel. Android's own cipher is many times faster than one in Kotlin. */
private class Stream(key: ByteArray) {
    private val key = SecretKeySpec(key, "ChaCha20")
    private var next = 0L

    fun seal(message: ByteArray, room: Int): ByteArray {
        val sealed = ByteArray(room + message.size + TAG_SIZE)
        cipher(Cipher.ENCRYPT_MODE).doFinal(message, 0, message.size, sealed, room)
        return sealed
    }

    fun open(sealed: ByteArray): ByteArray? {
        val cipher = cipher(Cipher.DECRYPT_MODE)
        return try {
            if (sealed.size < TAG_SIZE) null else cipher.doFinal(sealed)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun cipher(mode: Int): Cipher {
        val nonce = ByteBuffer.allocate(NONCE_SIZE).putLong(NONCE_SIZE - Long.SIZE_BYTES, next++).array()
        return Cipher.getInstance("ChaCha20/Poly1305/NoPadding").apply { init(mode, key, IvParameterSpec(nonce)) }
    }
}
