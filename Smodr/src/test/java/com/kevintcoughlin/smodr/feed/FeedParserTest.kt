package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.viewholders.EpisodeView
import java.time.ZoneOffset
import java.util.Locale
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.kxml2.io.KXmlParser

class FeedParserTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private fun parse(bytes: ByteArray): ParsedFeed = FeedParser.parse(bytes, KXmlParser())

    private fun parse(xml: String) = parse(xml.toByteArray(Charsets.UTF_8))

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/feeds/$name")) { "missing fixture $name" }.use { it.readBytes() }

    private fun rss(items: String, channelTitle: String = "Show") =
        """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:media="http://search.yahoo.com/mrss/">
          <channel><title>$channelTitle</title>$items</channel>
        </rss>"""

    private fun item(guid: String, url: String = "https://cdn.example.com/$guid.mp3", extra: String = "") =
        """<item><guid>$guid</guid><title>Episode $guid</title>
           <enclosure url="$url" type="audio/mpeg" length="1"/>$extra</item>"""

    /** Runs [block] and fails if it takes longer than [limitMs]; hostile inputs must stay cheap. */
    private fun <T> within(limitMs: Long, block: () -> T): T {
        val start = System.nanoTime()
        val result = block()
        val elapsed = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $elapsed ms, limit $limitMs ms", elapsed < limitMs)
        return result
    }

    // --- The real feed ---------------------------------------------------------------------

    @Test
    fun `the saved Tell 'Em Steve-Dave feed parses with titles, dates, durations and audio`() {
        val feed = parse(fixture("tellemstevedave.xml"))
        assertEquals("Tell Em Steve-Dave", feed.title)
        assertEquals(12, feed.episodes.size)
        assertEquals(0, feed.skipped)
        assertFalse(feed.truncated)

        val newest = feed.episodes.first()
        assertEquals("2c15a656-f736-11f1-a673-b3da43a10b01", newest.guid)
        assertEquals("#700: Making Hay 4: Do You Partake?", newest.title)
        assertEquals("Mon, 14 Dec 2026 00:13:00 -0000", newest.pubDate)
        assertEquals(22_717L, parseDurationSeconds(newest.duration))
        assertTrue(newest.origEnclosureLink!!.startsWith("https://"))
        assertTrue(newest.origEnclosureLink!!.endsWith(".mp3"))
        assertEquals("14 Dec", EpisodeView.formatDate(newest.pubDate, ZoneOffset.UTC, Locale.UK))

        val oldest = feed.episodes.last()
        assertEquals("tag:soundcloud,2010:tracks/276994274", oldest.guid)
        assertEquals("#299: Walking Over Hot Coals To 300", oldest.title)
        assertEquals("05 Aug 2016", EpisodeView.formatDate(oldest.pubDate, ZoneOffset.UTC, Locale.UK, today = java.time.LocalDate.of(2026, 12, 16)))
        // Every item has its own guid in this feed, so every key is the guid itself.
        assertEquals(feed.episodes.size, feed.episodes.map { it.guid }.toSet().size)
        assertTrue(feed.episodes.none { '#' in it.guid })
        // The summary is the description, outer whitespace (from CDATA) trimmed.
        assertTrue(feed.episodes.all { it.summary.isNullOrEmpty() || it.summary == it.summary!!.trim() })
    }

    // --- Fields ------------------------------------------------------------------------------

    @Test
    fun `CDATA, entities and itunes fallbacks are read`() {
        val feed = parse(
            rss(
                """<item>
                     <itunes:title>Only &amp; itunes</itunes:title>
                     <guid isPermaLink="false">  <![CDATA[ id-1 ]]>  </guid>
                     <itunes:summary>Notes &#x2014; &lt;b&gt;bold&lt;/b&gt;</itunes:summary>
                     <itunes:duration>1:02:03</itunes:duration>
                     <pubDate>Tue, 15 Aug 2023 10:00:00 -0400</pubDate>
                     <enclosure url="http://cdn.example.com/a.mp3?x=1&amp;y=2" type="audio/mpeg"/>
                   </item>""",
                channelTitle = "<![CDATA[My &amp; Show]]>",
            ),
        )
        assertEquals("My &amp; Show", feed.title)
        val item = feed.episodes.single()
        assertEquals("id-1", item.guid)
        assertEquals("Only & itunes", item.title)
        assertEquals("Notes — <b>bold</b>", item.summary)
        assertEquals(3_723L, parseDurationSeconds(item.duration))
        assertEquals("http://cdn.example.com/a.mp3?x=1&y=2", item.origEnclosureLink)
    }

    @Test
    fun `the item title wins over itunes title, and description over itunes summary`() {
        val item = parse(
            rss(
                """<item><title>Plain</title><itunes:title>iTunes</itunes:title>
                   <description>Desc</description><itunes:summary>Sum</itunes:summary>
                   <enclosure url="https://a.example/1.mp3"/></item>""",
            ),
        ).episodes.single()
        assertEquals("Plain", item.title)
        assertEquals("Desc", item.summary)
    }

    @Test
    fun `media content stands in for a missing enclosure`() {
        val item = parse(
            rss("""<item><guid>m</guid><media:content url="https://a.example/m.m4a" type="audio/mp4"/></item>"""),
        ).episodes.single()
        assertEquals("https://a.example/m.m4a", item.origEnclosureLink)
    }

    @Test
    fun `RSS 1_0 items are read`() {
        val feed = parse(
            """<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns="http://purl.org/rss/1.0/">
                 <channel><title>One</title></channel>
                 <item><title>First</title><link>https://site/1</link>
                   <enclosure url="https://a.example/1.mp3" type="audio/mpeg"/></item>
               </rdf:RDF>""",
        )
        assertEquals("One", feed.title)
        assertEquals("First", feed.episodes.single().title)
        // No guid: the key is the audio URL (then the link).
        assertEquals("https://a.example/1.mp3", feed.episodes.single().guid)
    }

    // --- Enclosures --------------------------------------------------------------------------

    @Test
    fun `items without playable audio are left out and counted`() {
        val feed = parse(
            rss(
                item("ok") +
                    item("relative", url = "/media/a.mp3") +
                    item("js", url = "javascript:alert(1)") +
                    item("file", url = "file:///sdcard/a.mp3") +
                    item("hostless", url = "https:///a.mp3") +
                    """<item><guid>none</guid><title>No audio</title></item>""" +
                    """<item><guid>pdf</guid><enclosure url="https://a.example/a.pdf" type="application/pdf"/></item>""" +
                    """<item><guid>image</guid><enclosure url="https://a.example/a.jpg" type="image/jpeg"/></item>""" +
                    """<item><guid>untyped</guid><enclosure url="https://a.example/u"/></item>""" +
                    """<item><guid>video</guid><enclosure url="https://a.example/v.mp4" type="video/mp4"/></item>""" +
                    """<item><guid>second</guid><enclosure url="https://a.example/a.pdf" type="application/pdf"/>
                       <enclosure url="https://a.example/2.mp3" type="Audio/MPEG; codecs=mp3"/></item>""",
            ),
        )
        assertEquals(listOf("ok", "untyped", "video", "second"), feed.episodes.map { it.guid })
        assertEquals("https://a.example/2.mp3", feed.episodes.last().origEnclosureLink)
        assertEquals(7, feed.skipped)
    }

    // --- Keys --------------------------------------------------------------------------------

    @Test
    fun `repeated guids get stable keys, also across left-out items`() {
        val older = item("rerun", url = "https://cdn.example.com/a.mp3") +
            """<item><guid>rerun</guid><title>No audio</title></item>""" +
            item("rerun", url = "https://cdn.example.com/b.mp3") +
            item("rerun", url = "https://cdn.example.com/b.mp3")
        val before = parse(rss(older)).episodes.map { it.guid }
        val stem = "rerun#" + EpisodeKeys.sha256Hex("https://cdn.example.com/b.mp3").take(12)
        assertEquals("rerun", before[0])
        assertEquals(listOf(stem, "$stem-2"), before.drop(1))

        val after = parse(rss(item("brand-new") + older)).episodes.map { it.guid }
        assertEquals(listOf("brand-new") + before, after)
    }

    // --- Bad dates and durations -----------------------------------------------------------

    @Test
    fun `bad dates keep the episode and show no date`() {
        val dates = listOf(
            "garbage", "", "Wed, 31 Feb 2024 10:00:00 +0000", "+12026-12-16T00:00:00Z", "32 Dec 2024 10:00:00 GMT",
            "Mon, 14 Dec 2026 25:61:00 -0000", "1734134400", "2026-13-45", "Mon, 14 Dec 2026", "9".repeat(5_000),
        )
        val feed = parse(rss(dates.mapIndexed { i, d -> item("d$i", extra = "<pubDate>$d</pubDate>") }.joinToString("")))
        assertEquals(dates.size, feed.episodes.size)
        feed.episodes.forEach { episode ->
            assertEquals(episode.pubDate.toString(), "", EpisodeView.formatDate(episode.pubDate, ZoneOffset.UTC, Locale.UK))
        }
    }

    @Test
    fun `durations in seconds, clock forms and junk`() {
        assertEquals(22_717L, parseDurationSeconds("22717"))
        assertEquals(93L, parseDurationSeconds(" 93.5 "))
        assertEquals(3_723L, parseDurationSeconds("62:03"))
        // Loose forms podr's parseInt took as lengths (podr#233) stay unread here.
        listOf("+16", "12abc", "1:2x", "1:75:00", "0x10", "16.", ".5", "1:00:60", "Episode 12")
            .forEach { assertNull(it, parseDurationSeconds(it)) }
        assertEquals(3_723L, parseDurationSeconds("1:02:03"))
        assertEquals(3_723L, parseDurationSeconds("01:02:03.250"))
        listOf(null, "", "0", "00:00", "abc", "-5", "1:60", "1:61:00", "1:2:3:4", "99999999999", "4000000", "1e3", "١٢")
            .forEach { assertNull(it, parseDurationSeconds(it)) }
    }

    // --- Hostile feeds -----------------------------------------------------------------------

    @Test
    fun `a DOCTYPE is refused before its entities expand`() {
        val laughs = buildString {
            append("""<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY lol "lol">""")
            for (i in 1..9) append("""<!ENTITY lol$i "${"&lol${if (i == 1) "" else i - 1};".repeat(10)}">""")
            append("]>")
            append(rss(item("x", extra = "<description>&lol9;</description>")).substringAfter("?>"))
        }
        within(2_000) { assertThrows(FeedParseException::class.java) { parse(laughs) } }

        val external = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>""" +
            rss(item("x", extra = "<description>&xxe;</description>")).substringAfter("?>")
        assertThrows(FeedParseException::class.java) { parse(external) }
    }

    @Test
    fun `an entity-heavy description is cut to the cap quickly`() {
        val heavy = "&amp;&#x2014;&lt;&#38;".repeat(250_000)
        val feed = within(5_000) { parse(rss(item("e", extra = "<description>$heavy</description>"))) }
        val summary = feed.episodes.single().summary!!
        assertTrue(summary.length <= FeedParser.MAX_TEXT_CHARS)
        assertTrue(summary.startsWith("&\u2014<&"))
    }

    @Test
    fun `an undeclared entity is dropped, not a crash`() {
        val item = parse(rss(item("x", extra = "<description>a&nbsp;b</description>"))).episodes.single()
        assertEquals("x", item.guid)
    }

    @Test
    fun `broken and cut-off markup are parse errors, not crashes`() {
        val whole = rss(item("x"))
        listOf(
            whole.replace("</channel>", ""),
            whole.substring(0, whole.indexOf("</channel>")),
            whole.substring(0, whole.indexOf("</item>")),
            "",
            "not xml at all",
            "<html><body>Error 502</body></html>",
            """<feed xmlns="http://www.w3.org/2005/Atom"><entry/></feed>""",
            "<rss><channel><item><title>open",
        ).forEach { xml -> assertThrows(xml.take(60), FeedParseException::class.java) { parse(xml) } }
    }

    @Test
    fun `a huge feed is capped at the item limit`() {
        val items = (0 until FeedParser.MAX_ITEMS + 500).joinToString("") { item("g$it") }
        val feed = within(10_000) { parse(rss(items)) }
        assertEquals(FeedParser.MAX_ITEMS, feed.episodes.size)
        assertTrue(feed.truncated)
        assertEquals("g0", feed.episodes.first().guid)
        assertEquals("g${FeedParser.MAX_ITEMS - 1}", feed.episodes.last().guid)
    }

    @Test
    fun `an element bomb is refused at the node limit`() {
        val bomb = rss(item("b", extra = "<description>${"<x/>".repeat(FeedParser.MAX_NODES + 10)}</description>"))
        within(10_000) { assertThrows(FeedParseException::class.java) { parse(bomb) } }

        // One tag with half a million attributes: refused before the pull parser builds it.
        val attributes = (0 until FeedParser.MAX_NODES).joinToString(" ") { "a$it=\"1\"" }
        val wide = rss("<item><guid>w</guid><enclosure url=\"https://a/1.mp3\" $attributes/></item>")
        within(2_000) { assertThrows(FeedParseException::class.java) { parse(wide) } }

        // Many tags with a few attributes each still count towards the node limit.
        val tag = "<x " + ('a'..'u').joinToString(" ") { "$it=\"1\"" } + "/>"
        val many = tag.repeat(FeedParser.MAX_NODES / 20)
        within(10_000) {
            assertThrows(FeedParseException::class.java) { parse(rss(item("m", extra = "<description>$many</description>"))) }
        }
    }

    @Test
    fun `huge text fields and URLs are capped`() {
        val long = "t".repeat(1_000_000)
        val feed = parse(rss("<item><guid>$long</guid><title>$long</title><enclosure url=\"https://a/1.mp3\"/></item>"))
        val item = feed.episodes.single()
        assertEquals(FeedParser.MAX_TITLE_CHARS, item.title!!.length)
        assertEquals(FeedParser.MAX_URL_CHARS, item.guid.length)
    }

    @Test
    fun `fuzz - mutated feeds parse or fail with FeedParseException`() {
        val seed = 2026_1216L
        val random = Random(seed)
        val base = fixture("tellemstevedave.xml")
        val tokens = listOf("<", ">", "&", "]]>", "<![CDATA[", "<item>", "</item>", "&#0;", "&#xD800;", "\u0000", "\"", "<!DOCTYPE x>")
        repeat(400) { iteration ->
            val bytes = base.copyOf()
            val mutated = when (random.nextInt(3)) {
                0 -> bytes.also { repeat(random.nextInt(1, 8)) { _ -> it[random.nextInt(it.size)] = random.nextInt(256).toByte() } }
                1 -> bytes.copyOf(random.nextInt(bytes.size))
                else -> String(bytes, Charsets.UTF_8).let { text ->
                    val at = random.nextInt(text.length)
                    (text.substring(0, at) + tokens.random(random) + text.substring(at)).toByteArray()
                }
            }
            try {
                val feed = parse(mutated)
                val keys = feed.episodes.map { it.guid }
                assertEquals("seed $seed iteration $iteration", keys.size, keys.toSet().size)
            } catch (_: FeedParseException) {
                // Expected for most mutations.
            }
        }
    }

    @Test
    fun `encodings come from the BOM or the declaration`() {
        val latin1 = """<?xml version="1.0" encoding="ISO-8859-1"?><rss><channel><title>Caf${'é'}</title>
            <item><guid>1</guid><title>Pi${'ñ'}a</title><enclosure url="https://a/1.mp3"/></item></channel></rss>"""
        val feed = parse(latin1.toByteArray(Charsets.ISO_8859_1))
        assertEquals("Café", feed.title)
        assertEquals("Piña", feed.episodes.single().title)

        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + rss(item("bom")).toByteArray()
        assertEquals("bom", parse(bom).episodes.single().guid)
    }

    @Test
    fun `ordinary text with many equals signs is not mistaken for an attribute bomb`() {
        val notes = "&lt;a href=&quot;https://x/?a=1&amp;b=2&quot;&gt;".repeat(2_000)
        assertFalse(FeedParser.hasAttributeBomb(rss(item("n", extra = "<description>$notes</description>")).toByteArray()))
        assertTrue(FeedParser.hasAttributeBomb(("<x " + "a=1 ".repeat(FeedParser.MAX_ATTRIBUTES_PER_TAG + 1)).toByteArray()))
    }

    @Test
    fun `a parse that runs past its time limit stops`() {
        var clock = 0L
        val items = (0 until 200).joinToString("") { item("g$it") }
        assertThrows(FeedParseException::class.java) {
            FeedParser.parse(rss(items).toByteArray(), KXmlParser(), now = { clock.also { clock += 10_000_000_000 } })
        }
    }
}
