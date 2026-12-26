package io.github.vorpilo.glide

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeTest {
    private val key = "A".repeat(43)

    @Test
    fun readsACodeFromThePC() {
        val text = "http://10.194.156.113:47821/#$key"
        val code = Code.read(text)!!
        assertEquals("10.194.156.113", code.host)
        assertEquals(47821, code.port)
        assertArrayEquals(ByteArray(KEY_SIZE), code.key)
        assertEquals(text, code.toString())
    }

    @Test
    fun refusesEverythingElse() {
        val others = listOf(
            "", "hello", "https://example.com/", "http://example.com:47821/#$key", "http://8.8.8.8:47821/#$key",
            "http://172.32.0.1:47821/#$key", "http://10.0.0.999:47821/#$key", "http://10.0.0.1:0/#$key",
            "http://10.0.0.1:99999/#$key", "http://10.0.0.1:47821/#${key}A", "http://10.0.0.1:47821/#",
            "http://10.0.0.1:47821/#$key?x",
        )
        for (text in others) assertNull(text, Code.read(text))
    }
}
