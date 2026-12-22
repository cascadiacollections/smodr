package com.kevintcoughlin.smodr.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SmodrDataExceptionTest {

    @Test
    fun `SmodrHttpException carries correct code and message`() {
        val exception = SmodrHttpException(404, "/feed")
        assertEquals(404, exception.code)
        assertTrue(exception.message!!.contains("404"))
        assertTrue(exception.message!!.contains("/feed"))
    }

    @Test
    fun `SmodrEmptyBodyException message references endpoint`() {
        val exception = SmodrEmptyBodyException("/episodes")
        assertTrue(exception.message!!.contains("/episodes"))
    }

    @Test
    fun `SmodrDecodeException wraps cause and references endpoint`() {
        val cause = IllegalArgumentException("bad json")
        val exception = SmodrDecodeException("/feed.xml", cause)
        assertEquals(cause, exception.cause)
        assertTrue(exception.message!!.contains("/feed.xml"))
    }

    @Test
    fun `SmodrNetworkException wraps IOException and references endpoint`() {
        val cause = IOException("timeout")
        val exception = SmodrNetworkException("/feed", cause)
        assertEquals(cause, exception.cause)
        assertTrue(exception.message!!.contains("/feed"))
    }

    @Test
    fun `all subtypes are SmodrDataException`() {
        assertTrue(SmodrHttpException(500, "/feed") is SmodrDataException)
        assertTrue(SmodrEmptyBodyException("/feed") is SmodrDataException)
        assertTrue(SmodrDecodeException("/feed", RuntimeException()) is SmodrDataException)
        assertTrue(SmodrNetworkException("/feed", IOException()) is SmodrDataException)
    }

    @Test
    fun `exception messages redact credentials, tokens and secret path segments in endpoint URLs`() {
        val secretUrl = "https://listener:hunter2@feeds.example.com/private/a8F3k29Dq0LmZ7xY1bWc.rss?token=s3cr3t#frag"
        val exceptions = listOf(
            SmodrHttpException(503, secretUrl),
            SmodrEmptyBodyException(secretUrl),
            SmodrDecodeException(secretUrl, RuntimeException("bad xml")),
            SmodrNetworkException(secretUrl, IOException("timeout")),
            SmodrTooLargeException(secretUrl, 1_024L),
        )
        for (exception in exceptions) {
            val message = exception.message!!
            assertTrue("expected redacted host/path in: $message", message.contains("https://feeds.example.com/private/….rss?…"))
            listOf("listener", "hunter2", "a8F3k29Dq0LmZ7xY1bWc", "s3cr3t", "frag").forEach { secret ->
                assertFalse("$secret leaked in: $message", message.contains(secret))
            }
        }
    }
}
