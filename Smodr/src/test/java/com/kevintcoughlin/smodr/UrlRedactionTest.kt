package com.kevintcoughlin.smodr

import com.kevintcoughlin.smodr.UrlRedaction.redactUrl
import com.kevintcoughlin.smodr.UrlRedaction.redactUrlsIn
import com.kevintcoughlin.smodr.models.Item
import com.kevintcoughlin.smodr.services.opensDirectly
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlRedactionTest {

    @Test
    fun `query, fragment and login are dropped, host and path kept`() {
        assertEquals(
            "https://cdn.example.com/show/ep12.mp3?…",
            redactUrl("https://cdn.example.com/show/ep12.mp3?token=s3cr3t&exp=99#t=30"),
        )
        assertEquals("https://cdn.example.com/a.mp3", redactUrl("https://listener:hunter2@cdn.example.com/a.mp3"))
        assertEquals("http://cdn.example.com:8080/a.mp3", redactUrl("HTTP://u:p@cdn.example.com:8080/a.mp3#x"))
        assertEquals("https://cdn.example.com?…", redactUrl("https://cdn.example.com?key=1"))
    }

    @Test
    fun `path segments that look like keys are dropped, names are kept`() {
        assertEquals(
            "https://feeds.example.com/private/….mp3",
            redactUrl("https://feeds.example.com/private/a8F3k29Dq0LmZ7xY1bWc.mp3"),
        )
        assertEquals(
            "https://example.com/u/…/feed.rss",
            redactUrl("https://example.com/u/2c15a656-f736-11f1-a673-b3da43a10b01/feed.rss"),
        )
        // The real feed's tracking-prefixed enclosures stay readable.
        val real = "https://pdst.fm/e/pscrb.fm/rss/p/claritaspod.com/measure/mgln.ai/e/27/traffic.megaphone.fm/TPC8030670750.mp3"
        assertEquals(real, redactUrl(real))
        assertEquals(
            "https://example.com/2026-12-16-episode-title-with-words.mp3",
            redactUrl("https://example.com/2026-12-16-episode-title-with-words.mp3"),
        )
    }

    @Test
    fun `anything that isn't a web address is left alone`() {
        assertEquals("2c15a656-f736-11f1-a673-b3da43a10b01", redactUrl("2c15a656-f736-11f1-a673-b3da43a10b01"))
        assertEquals("tag:example.com,2026:12", redactUrl("tag:example.com,2026:12"))
        assertEquals("", redactUrl(""))
        assertEquals("//", redactUrl("//"))
        assertEquals("///local/path?a=1", redactUrl("///local/path?a=1"))
        assertEquals("// not a url?token=1", redactUrl("// not a url?token=1"))
    }

    @Test
    fun `scheme-relative enclosure urls are redacted in redactUrl and analytics`() {
        assertEquals(
            "//cdn.example.com/private/….mp3?…",
            redactUrl("//listener:hunter2@cdn.example.com/private/a8F3k29Dq0LmZ7xY1bWc.mp3?token=s3cr3t#t=30"),
        )
        assertEquals(
            "//cdn.example.com/show/ep12.mp3?…",
            redactUrl("  //cdn.example.com/show/ep12.mp3?token=s3cr3t  "),
        )
        assertEquals(
            "//tracker.example/e/https://cdn.example/….mp3?…",
            redactUrl("//tracker.example/e/https://cdn.example/a8F3k29Dq0LmZ7xY1bWc.mp3?token=s3cr3t"),
        )
        assertEquals(
            "//cdn.example.com/play?…",
            redactUrl("//cdn.example.com/play?next=https://other.example/x?token=s3cr3t"),
        )
        val item = Item(
            guid = "//user:guidpass@cdn.example.com/ep1.mp3?token=guidsecret",
            title = "Episode 1",
            origEnclosureLink = "//user:urlpass@cdn.example.com/private/a8F3k29Dq0LmZ7xY1bWc.mp3?token=urlsecret",
        )
        val params = item.eventParams()
        assertEquals("//cdn.example.com/ep1.mp3?…", params["guid"])
        assertEquals("//cdn.example.com/private/….mp3?…", params["origEnclosureLink"])
        val all = params.values.joinToString(" ")
        listOf("guidpass", "guidsecret", "urlpass", "urlsecret", "a8F3k29Dq0LmZ7xY1bWc").forEach {
            assertFalse("$it leaked: $all", all.contains(it))
        }
    }

    @Test
    fun `embedded http and https urls in redirect paths have userinfo redacted while ordinary @ segments stay`() {
        assertEquals(
            "https://tracker.example/e/https://cdn.example/….mp3?…",
            redactUrl("https://tracker.example/e/https://listener:hunter2@cdn.example/a8F3k29Dq0LmZ7xY1bWc.mp3?token=s3cr3t"),
        )
        assertEquals(
            "https://t1.example/e/https://t2.example/r/http://cdn.example/ep1.mp3",
            redactUrl("https://u1:p1@t1.example/e/https://u2:p2@t2.example/r/http://u3:p3@cdn.example/ep1.mp3"),
        )
        assertEquals(
            "//tracker.example/e/HTTPS://cdn.example/ep1.mp3",
            redactUrl("//tracker.example/e/HTTPS://listener:hunter2@cdn.example/ep1.mp3"),
        )
        assertEquals(
            "GET https://tracker.example/e/https://cdn.example/ep1.mp3",
            redactUrlsIn("GET https://tracker.example/e/https://listener:hunter2@cdn.example/ep1.mp3"),
        )
        assertEquals(
            "https://example.com/@show/ep1.mp3",
            redactUrl("https://example.com/@show/ep1.mp3"),
        )
        val item = Item(
            guid = "https://tracker.example/e/https://guiduser:guidpass@cdn.example/ep1.mp3",
            origEnclosureLink = "https://tracker.example/e/https://urluser:urlpass@cdn.example/ep1.mp3",
        )
        val params = item.eventParams()
        assertEquals("https://tracker.example/e/https://cdn.example/ep1.mp3", params["guid"])
        assertEquals("https://tracker.example/e/https://cdn.example/ep1.mp3", params["origEnclosureLink"])
    }

    @Test
    fun `addresses inside log lines are redacted`() {
        assertEquals(
            "--> GET https://feeds.example.com/feed.rss?… (12ms), then https://b.example/x.mp3",
            redactUrlsIn("--> GET https://feeds.example.com/feed.rss?auth=abc (12ms), then https://u:p@b.example/x.mp3"),
        )
        assertEquals("no address here", redactUrlsIn("no address here"))
    }

    @Test
    fun `addresses followed by punctuation in free text still redact secret path segments and preserve delimiters`() {
        assertEquals(
            "failed (https://feeds.example.com/private/…)",
            redactUrlsIn("failed (https://feeds.example.com/private/a8F3k29Dq0LmZ7xY1bWc)"),
        )
        assertEquals(
            "failed (https://feeds.example.com/ep.mp3?…)",
            redactUrlsIn("failed (https://feeds.example.com/ep.mp3?token=s3cr3t)"),
        )
        assertEquals(
            "see https://example.com/u/….",
            redactUrlsIn("see https://example.com/u/2c15a656-f736-11f1-a673-b3da43a10b01."),
        )
        assertEquals(
            "url=[https://feeds.example.com/private/….mp3], retrying",
            redactUrlsIn("url=[https://feeds.example.com/private/a8F3k29Dq0LmZ7xY1bWc.mp3], retrying"),
        )
        assertEquals(
            "https://[::1]/ep.mp3?…",
            redactUrlsIn("https://[::1]/ep.mp3?token=s3cr3t"),
        )
        assertEquals(
            "https://[::1]",
            redactUrlsIn("https://[::1]"),
        )
    }

    @Test
    fun `log events redact their message and attributes`() {
        val line = AppLogger.format(
            AppLogger.Event("play", mapOf("url" to "https://a.example/x.mp3?token=abc")),
            "starting https://u:pw@a.example/x.mp3",
        )
        assertEquals("play: starting https://a.example/x.mp3 | url=https://a.example/x.mp3?…", line)
    }

    @Test
    fun `log events with multiple attributes redact secret urls without swallowing following attributes`() {
        val line = AppLogger.format(
            AppLogger.Event(
                "play",
                linkedMapOf(
                    "url" to "https://feeds.example.com/private/a8F3k29Dq0LmZ7xY1bWc.mp3",
                    "status" to "500",
                ),
            ),
            "failed",
        )
        assertEquals(
            "play: failed | url=https://feeds.example.com/private/….mp3,status=500",
            line,
        )

        val queryLine = AppLogger.format(
            AppLogger.Event(
                "play",
                linkedMapOf(
                    "url" to "https://a.example/x.mp3?token=s3cr3t",
                    "status" to "500",
                ),
            ),
            "failed",
        )
        assertEquals(
            "play: failed | url=https://a.example/x.mp3?…,status=500",
            queryLine,
        )
    }

    @Test
    fun `analytics never carry an episode's token, login or notes`() {
        val item = Item(
            guid = "https://cdn.example.com/ep1.mp3?token=guidsecret",
            title = "Episode 1",
            pubDate = "Tue, 15 Dec 2026 10:00:00 GMT",
            duration = "3600",
            summary = "Notes with https://example.com/?code=notessecret",
            description = "more https://example.com/?code=descsecret",
            origEnclosureLink = "https://user:passsecret@cdn.example.com/ep1.mp3?token=urlsecret",
        )
        val params = item.eventParams()
        assertEquals("https://cdn.example.com/ep1.mp3?…", params["guid"])
        assertEquals("https://cdn.example.com/ep1.mp3?…", params["origEnclosureLink"])
        assertEquals("Episode 1", params["title"])
        assertEquals(false, params["completed"])
        val all = params.values.joinToString(" ")
        listOf("guidsecret", "passsecret", "urlsecret", "notessecret", "descsecret").forEach {
            assertFalse("$it leaked: $all", all.contains(it))
        }
    }

    @Test
    fun `no secret survives in random addresses`() {
        val random = Random(20261216)
        val secret = "SeCrEt"
        repeat(5_000) {
            val host = listOf("a.example", "cdn.example.com:8443", "[::1]", "x").random(random)
            val login = listOf("", "$secret@", "u:$secret@", "$secret:x@").random(random)
            val path = List(random.nextInt(0, 4)) { listOf("ep", "2026", "a-b", "f.mp3").random(random) }.joinToString("/")
            val tail = listOf("", "?t=$secret", "#$secret", "?a=1#$secret", "?$secret").random(random)
            val scheme = listOf("http", "https", "HTTPS").random(random)
            val url = "$scheme://$login$host/$path$tail"
            val redacted = redactUrl(url)
            assertFalse("$url -> $redacted", redacted.contains(secret))
            assertFalse(redactUrlsIn("x $url y").contains(secret))
        }
    }

    @Test
    fun `web audio skips the content resolver, which logs the whole URL`() {
        // MediaPlayer.setDataSource(Context, Uri) logged "No content provider: http://…?token=…"
        // on a Pixel 10 for every episode.
        assertTrue(opensDirectly("https"))
        assertTrue(opensDirectly("HTTP"))
        assertFalse(opensDirectly("content"))
        assertFalse(opensDirectly("file"))
        assertFalse(opensDirectly(null))
    }
}
