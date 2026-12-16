package com.kevintcoughlin.smodr.views

import java.util.Locale
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ElapsedTimeFormatterTest {

    @Test
    fun `formats minutes, hours and days`() {
        assertEquals("0:00", Duration.ZERO.formatElapsedTime(Locale.US))
        assertEquals("0:00", 999.milliseconds.formatElapsedTime(Locale.US))
        assertEquals("0:42", 42.seconds.formatElapsedTime(Locale.US))
        assertEquals("59:59", (59.minutes + 59.seconds).formatElapsedTime(Locale.US))
        assertEquals("1:00:00", 1.hours.formatElapsedTime(Locale.US))
        assertEquals("2 days, 3:00:00", 51.hours.formatElapsedTime(Locale.US))
        assertEquals("0:00", (-5).seconds.formatElapsedTime(Locale.US))
    }

    @Test
    fun `property - the clock reads back to the whole seconds`() {
        val random = Random(42)
        repeat(10_000) {
            val ms = random.nextLong(0, 30L * 24 * 3_600_000)
            val text = defaultElapsedTimeFormatter(ms.milliseconds, Locale.US)
            val (days, clock) = if (", " in text) {
                text.substringBefore(" days").toLong() to text.substringAfter(", ")
            } else {
                0L to text
            }
            val parts = clock.split(":").map { it.toLong() }
            assertTrue(text, parts.drop(1).all { it in 0..59 })
            val seconds = days * 86_400 + parts.fold(0L) { acc, part -> acc * 60 + part }
            assertEquals(text, ms / 1000, seconds)
        }
    }
}
