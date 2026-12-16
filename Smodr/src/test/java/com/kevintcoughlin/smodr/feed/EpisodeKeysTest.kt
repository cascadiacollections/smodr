package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.feed.EpisodeKeys.Source
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeKeysTest {

    private fun source(guid: String, audio: String = "", pubDate: String = "", title: String = "", link: String = "") =
        Source(guid = guid, audioUrl = audio, link = link, pubDate = pubDate, title = title)

    @Test
    fun `hashes match the other clients' SHA-256`() {
        // Expected values from Python's hashlib, which podr-service uses.
        assertEquals("06cf6bc9ef72", EpisodeKeys.sha256Hex("https://cdn.example.com/b.mp3").take(12))
        assertEquals("e3b0c44298fc", EpisodeKeys.sha256Hex("").take(12))
        assertEquals("043764df773a", EpisodeKeys.sha256Hex("café 😀").take(12))
        // A lone surrogate hashes as U+FFFD, as podr's TextEncoder does.
        assertEquals(EpisodeKeys.sha256Hex("�"), EpisodeKeys.sha256Hex("\uD800"))
        assertEquals("83d544ccc223", EpisodeKeys.sha256Hex("\uD800").take(12))
    }

    @Test
    fun `a repeat gets the hash of its audio URL, else its date, else its title`() {
        val keys = EpisodeKeys.assign(
            listOf(
                source("rerun", audio = "https://cdn.example.com/a.mp3"),
                source("rerun", audio = "https://cdn.example.com/b.mp3"),
                source("dated"),
                source("dated", pubDate = "Tue, 01 Jan 2024 00:00:00 GMT"),
                source("titled"),
                source("titled", title = "café 😀"),
            ),
        )
        assertEquals(
            listOf(
                "rerun", "rerun#06cf6bc9ef72",
                "dated", "dated#3db3fda94be0",
                "titled", "titled#043764df773a",
            ),
            keys,
        )
    }

    @Test
    fun `identical copies are numbered in feed order and the first keeps its bare guid`() {
        val copy = source("copy", audio = "https://cdn.example.com/b.mp3")
        assertEquals(
            listOf("copy", "copy#06cf6bc9ef72", "copy#06cf6bc9ef72-2", "copy#06cf6bc9ef72-3"),
            EpisodeKeys.assign(listOf(copy, copy, copy, copy)),
        )
    }

    @Test
    fun `without a guid the key is the audio URL, then the link, and empty keys are never taken`() {
        assertEquals(
            listOf("https://a/1.mp3", "https://site/ep", "", "", "https://a/1.mp3#${EpisodeKeys.sha256Hex("https://a/1.mp3").take(12)}"),
            EpisodeKeys.assign(
                listOf(
                    source("", audio = "https://a/1.mp3"),
                    source("", link = "https://site/ep"),
                    source(""),
                    source(""),
                    source("", audio = "https://a/1.mp3"),
                ),
            ),
        )
    }

    @Test
    fun `a suffix that collides with a real guid moves on to the next number`() {
        val stem = "x#${EpisodeKeys.sha256Hex("https://a/1.mp3").take(12)}"
        val keys = EpisodeKeys.assign(
            listOf(source(stem), source("x"), source("x", audio = "https://a/1.mp3")),
        )
        assertEquals(listOf(stem, "x", "$stem-2"), keys)
    }

    // --- Seeded properties ---------------------------------------------------------------

    /** A feed with many repeats: guids, URLs, dates and titles from small pools. */
    private fun randomFeed(random: Random, size: Int): List<Source> = List(size) {
        Source(
            guid = if (random.nextInt(6) == 0) "" else "g${random.nextInt(8)}",
            audioUrl = if (random.nextInt(4) == 0) "" else "https://cdn/${random.nextInt(5)}.mp3",
            link = if (random.nextBoolean()) "" else "https://site/${random.nextInt(4)}",
            pubDate = if (random.nextInt(3) == 0) "" else "day ${random.nextInt(3)}",
            title = if (random.nextInt(3) == 0) "" else "t${random.nextInt(3)}",
        )
    }

    @Test
    fun `property - keys are unique, stable under new episodes and under truncation`() {
        val seed = 2026_1216L
        val random = Random(seed)
        repeat(2_000) { iteration ->
            val feed = randomFeed(random, random.nextInt(0, 40))
            val keys = EpisodeKeys.assign(feed)
            val context = "seed $seed, iteration $iteration: $feed -> $keys"

            val named = keys.filter { it.isNotEmpty() }
            assertEquals(context, named.size, named.toSet().size)
            assertEquals(context, keys, EpisodeKeys.assign(feed))

            // An item keeps its own key unless an earlier item already has it; then it gets a suffix.
            feed.forEachIndexed { i, item ->
                val base = item.guid.ifEmpty { item.audioUrl }.ifEmpty { item.link }
                when {
                    base.isEmpty() -> assertEquals(context, "", keys[i])
                    base !in keys.subList(0, i) -> assertEquals(context, base, keys[i])
                    else -> assertTrue(context, keys[i].matches(Regex(Regex.escape(base) + "#[0-9a-f]{12}(-[0-9]+)?")))
                }
            }

            // New episodes at the top rename nothing.
            val newer = randomFeed(random, random.nextInt(1, 5)).map { it.copy(guid = "new-" + it.guid) }
            assertEquals(context, keys, EpisodeKeys.assign(newer + feed).drop(newer.size))

            // A capped parse keeps the keys of what it read.
            val cut = random.nextInt(0, feed.size + 1)
            assertEquals(context, keys.take(cut), EpisodeKeys.assign(feed.take(cut)))
        }
    }
}
