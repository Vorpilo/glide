package io.github.vorpilo.glide

import java.time.ZoneId
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomTest {
    private val usual = Locale.getDefault()

    @After
    fun restore() = Locale.setDefault(usual)

    @Test
    fun showsTimesOfThePCAndThePhone() {
        Locale.setDefault(Locale.GERMANY)
        val zone = ZoneId.of("Asia/Kolkata")
        assertEquals("02:30", clock("2026-12-27T02:30:11.1234567+05:30", zone))
        assertEquals("02:30", clock("2026-12-26T21:00:11Z", zone))
    }

    @Test
    fun knowsWhenDisconnectingWouldCancelAFile() {
        for (step in listOf(Step.QUEUED, Step.MOVING, Step.PAUSED, Step.HELD)) assertTrue(with(step).hasMore)
        for (step in listOf(Step.SAVED, Step.FAILED)) assertFalse(with(step).hasMore)
    }

    private fun with(step: Step) = State(files = mapOf("a" to Progress(step)))
}
