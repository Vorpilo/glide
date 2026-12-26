package io.github.vorpilo.glide

import java.security.Security
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.conscrypt.Conscrypt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.BeforeClass
import org.junit.Test

/** The expected values come from internal/secure on the PC. */
class ChannelTest {
    private val pcPublic = "7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13".hexToByteArray()

    private fun filled(byte: Int) = ByteArray(KEY_SIZE) { byte.toByte() }

    private fun start() = Channel.start(filled(0x33), pcPublic, X25519PrivateKeyParameters(filled(0x22), 0))

    @Test
    fun matchesThePC() {
        val started = start()
        assertEquals(
            "0faa684ed28867b97f4a6a2dee5df8ce974e76b7018e3f22a1c4cf2678570f20",
            started.publicKey.toHexString(),
        )
        assertEquals(
            "dcb0a9d7baeb77114a2fac91aba95fbf3125b91a716c1ae77c7de3050c8af92259c39413",
            started.channel.seal("hello from the phone".toByteArray()).toHexString(),
        )
        assertEquals("0cb50d3c709aac6dc7e8c02de5376f10", started.channel.seal(ByteArray(0)).toHexString())
        assertArrayEquals("hello from the PC".toByteArray(), started.channel.open(fromPC))
        assertArrayEquals(ByteArray(0), started.channel.open("d31b01dd536ab7881b1fccaba3f091b4".hexToByteArray()))
    }

    @Test
    fun refusesChangedShortAndRepeatedMessages() {
        for (at in fromPC.indices) {
            val changed = fromPC.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertNull(start().channel.open(changed))
        }
        assertNull(start().channel.open(ByteArray(15)))
        val channel = start().channel
        channel.open(fromPC)
        assertNull(channel.open(fromPC))
    }

    @Test
    fun refusesBadPublicKeys() {
        assertThrows(IllegalArgumentException::class.java) { Channel.start(filled(0x33), ByteArray(31)) }
        assertThrows(IllegalStateException::class.java) { Channel.start(filled(0x33), ByteArray(KEY_SIZE)) }
    }

    companion object {
        private val fromPC = "50b50e2acefa35c9c1e078144eebe9dd99ebddf89c9cb172103bfe135b6d9eaa76".hexToByteArray()

        @BeforeClass
        @JvmStatic
        fun useTheCiphersOfAndroid() {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }
    }
}
