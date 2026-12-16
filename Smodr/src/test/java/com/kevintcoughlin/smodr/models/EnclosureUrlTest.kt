package com.kevintcoughlin.smodr.models

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnclosureUrlTest {

    @Test
    fun `http and https links come back as https in any case and with whitespace trimmed`() {
        assertEquals("https://cdn.example.com/a.mp3", secureEnclosureUrl("https://cdn.example.com/a.mp3"))
        assertEquals("https://cdn.example.com/a.mp3", secureEnclosureUrl("http://cdn.example.com/a.mp3"))
        assertEquals("https://cdn.example.com/a.mp3", secureEnclosureUrl("HTTP://cdn.example.com/a.mp3"))
        assertEquals(
            "https://cdn.example.com/a.mp3?x=1#t",
            secureEnclosureUrl("\n  Https://cdn.example.com/a.mp3?x=1#t \n"),
        )
        assertEquals(
            "https://user@cdn.example.com:8443/a.mp3",
            secureEnclosureUrl("http://user@cdn.example.com:8443/a.mp3"),
        )
    }

    @Test
    fun `scheme-relative links are upgraded to https`() {
        assertEquals("https://cdn.example.com/a.mp3", secureEnclosureUrl("//cdn.example.com/a.mp3"))
    }

    @Test
    fun `missing, relative, hostless and unsafe links are rejected`() {
        assertNull(secureEnclosureUrl(null))
        assertNull(secureEnclosureUrl(""))
        assertNull(secureEnclosureUrl("   "))
        assertNull(secureEnclosureUrl("/media/a.mp3"))
        assertNull(secureEnclosureUrl("media/a.mp3"))
        assertNull(secureEnclosureUrl("http://"))
        assertNull(secureEnclosureUrl("https:///a.mp3"))
        assertNull(secureEnclosureUrl("https://?x=1"))
        assertNull(secureEnclosureUrl("https://user@/a.mp3"))
        assertNull(secureEnclosureUrl("https://bad host/a.mp3"))
        assertNull(secureEnclosureUrl("//"))
        assertNull(secureEnclosureUrl("ftp://example.com/a.mp3"))
        assertNull(secureEnclosureUrl("file:///sdcard/a.mp3"))
        assertNull(secureEnclosureUrl("javascript:alert(1)"))
        assertNull(secureEnclosureUrl("data:audio/mpeg;base64,AAAA"))
    }

    @Test
    fun `fuzz - the result is null or an https URL with a host`() {
        val seed = 7_2026_1215L
        val random = Random(seed)
        val alphabet = "htpsHTPS:/ ?#@.%-_ab1\n\t "
        val prefixes = listOf("", "http://", "https://", "HTTP://", "//", " http://", "javascript:", "file://")
        repeat(20_000) { iteration ->
            val text = prefixes.random(random) +
                String(CharArray(random.nextInt(0, 24)) { alphabet[random.nextInt(alphabet.length)] })
            val result = secureEnclosureUrl(text)
            if (result != null) {
                val context = "seed=$seed iteration=$iteration input='$text' result='$result'"
                assertTrue(context, result.startsWith("https://"))
                val host = result.removePrefix("https://")
                    .takeWhile { it != '/' && it != '?' && it != '#' }
                    .substringAfterLast('@').substringBefore(':')
                assertTrue(context, host.isNotBlank() && host.none { it.isWhitespace() })
            }
        }
    }
}
