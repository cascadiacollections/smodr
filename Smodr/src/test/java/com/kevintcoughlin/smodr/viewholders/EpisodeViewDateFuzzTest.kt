package com.kevintcoughlin.smodr.viewholders

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Seeded property and fuzz tests for [EpisodeView.parsePubDate] and [EpisodeView.formatDate].
 * Each loop prints nothing on success; a failure names the seed and the input.
 */
class EpisodeViewDateFuzzTest {

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, offset: String) =
        OffsetDateTime.of(year, month, day, hour, minute, second, 0, ZoneOffset.of(offset))

    @Test
    fun `offsets written with a colon parse`() {
        // WordPress and other generators emit RFC 822 dates with ISO-style offsets.
        assertEquals(
            at(2023, 8, 15, 10, 0, 0, "+00:00"),
            EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 +00:00"),
        )
        assertEquals(
            at(2023, 8, 15, 10, 0, 0, "+05:30"),
            EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 +05:30"),
        )
    }

    @Test
    fun `ISO 8601 with a compact offset parses`() {
        assertEquals(at(2023, 8, 15, 10, 0, 0, "-04:00"), EpisodeView.parsePubDate("2023-08-15T10:00:00-0400"))
        assertEquals(
            at(2023, 8, 15, 10, 0, 0, "+00:00"),
            EpisodeView.parsePubDate("2023-08-15T10:00:00.250+0000")?.withNano(0),
        )
    }

    @Test
    fun `full weekday and month names and a trailing zone comment parse`() {
        val expected = at(2023, 8, 15, 10, 0, 0, "-07:00")
        assertEquals(expected, EpisodeView.parsePubDate("Tuesday, 15 Aug 2023 10:00:00 -0700"))
        assertEquals(expected, EpisodeView.parsePubDate("Tue, 15 August 2023 10:00:00 -0700"))
        assertEquals(expected, EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 -0700 (PDT)"))
        assertEquals(at(2023, 9, 15, 10, 0, 0, "-07:00"), EpisodeView.parsePubDate("Fri, 15 Sept 2023 10:00:00 -0700"))
    }

    @Test
    fun `out of range offsets and unknown months are not dates`() {
        assertNull(EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 +2500"))
        assertNull(EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 +01:99"))
        assertNull(EpisodeView.parsePubDate("Tue, 15 Augu 2023 10:00:00 +0000"))
        assertNull(EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 +0000 trailing"))
    }

    @Test
    fun `the shown date is the listener's day, not the feed's`() {
        // 23:30 in Los Angeles is already the next day in New York and London.
        val pubDate = "Tue, 15 Aug 2023 23:30:00 -0700"
        assertEquals("15 Aug", EpisodeView.formatDate(pubDate, ZoneId.of("America/Los_Angeles"), Locale.UK))
        assertEquals("16 Aug", EpisodeView.formatDate(pubDate, ZoneId.of("America/New_York"), Locale.UK))
        assertEquals("16 Aug", EpisodeView.formatDate(pubDate, ZoneOffset.UTC, Locale.UK))
        assertEquals("", EpisodeView.formatDate("garbage", ZoneOffset.UTC, Locale.UK))
    }

    @Test
    fun `property - every RFC 822 and ISO rendering of an instant parses back to that instant`() {
        val seed = 0x5_30DC_A57L
        val random = Random(seed)
        val offsets = listOf("Z", "+00:00", "-04:00", "-07:00", "+05:30", "+09:45", "-11:00", "+14:00")
        val names = mapOf("EST" to "-05:00", "EDT" to "-04:00", "PST" to "-08:00", "PDT" to "-07:00", "GMT" to "Z")
        repeat(5_000) { iteration ->
            val instant = Instant.ofEpochSecond(random.nextLong(-2_000_000_000L, 4_000_000_000L))
            val useName = random.nextInt(4) == 0
            val zoneName = names.keys.random(random)
            val offset = ZoneOffset.of(if (useName) names.getValue(zoneName) else offsets.random(random))
            val expected = instant.atOffset(offset)
            val rendered = render(expected, if (useName) zoneName else null, random)
            val parsed = EpisodeView.parsePubDate(rendered)
            assertEquals(
                "seed=$seed iteration=$iteration input='$rendered'",
                expected.toInstant(),
                parsed?.toInstant(),
            )
        }
    }

    @Test
    fun `fuzz - arbitrary text never throws and parses only to a real date`() {
        val seed = 20261215L
        val random = Random(seed)
        val alphabet = "0123456789 ,:+-TZtz()ADEFGJMNOPSTUWabcdeghilnoprstuvy\t\n ​�/."
        val seeds = listOf(
            "Tue, 15 Aug 2023 10:00:00 -0400",
            "2023-08-15T10:00:00+01:00",
            "15 Aug 23 10:00 EST",
        )
        repeat(20_000) { iteration ->
            val text = when (random.nextInt(3)) {
                0 -> String(CharArray(random.nextInt(0, 48)) { alphabet[random.nextInt(alphabet.length)] })
                else -> mutate(seeds.random(random), random, alphabet)
            }
            val parsed = runCatching { EpisodeView.parsePubDate(text) }
                .getOrElse { throw AssertionError("seed=$seed iteration=$iteration threw on '$text'", it) }
            if (parsed != null) {
                // Whatever parses must be a date a feed could mean: years 1900..2100 survive the format.
                runCatching { EpisodeView.formatDate(text, ZoneOffset.UTC, Locale.US) }
                    .getOrElse { throw AssertionError("seed=$seed iteration=$iteration format threw on '$text'", it) }
            }
        }
    }

    @Test
    fun `huge and hostile inputs return quickly`() {
        val started = System.nanoTime()
        assertNull(EpisodeView.parsePubDate(" ".repeat(1_000_000)))
        assertNull(EpisodeView.parsePubDate("1".repeat(1_000_000)))
        assertNull(EpisodeView.parsePubDate("Tue, " + " ".repeat(200_000) + "x"))
        assertNull(EpisodeView.parsePubDate("Tue, 15 Aug 2023 10:00:00 " + "(".repeat(100_000)))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assert(elapsedMs < 5_000) { "took $elapsedMs ms" }
    }

    private fun render(date: OffsetDateTime, zoneName: String?, random: Random): String {
        val englishDays = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        val englishMonths = listOf(
            "January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December",
        )
        if (zoneName == null && random.nextInt(3) == 0) {
            return when (random.nextInt(3)) {
                0 -> date.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                1 -> date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx", Locale.ROOT))
                else -> date.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT))
            }
        }
        val dayName = englishDays[date.dayOfWeek.value - 1].let { if (random.nextBoolean()) it.take(3) else it }
        val weekday = when (random.nextInt(3)) {
            0 -> ""
            1 -> "$dayName, "
            else -> "${dayName.take(3)},"
        }
        val day = if (random.nextBoolean()) "%02d".format(date.dayOfMonth) else date.dayOfMonth.toString()
        val monthName = englishMonths[date.monthValue - 1].let { if (random.nextInt(4) == 0) it else it.take(3) }
        val month = if (random.nextBoolean()) monthName else monthName.uppercase()
        val year = date.year.toString()
        val time = "%02d:%02d:%02d".format(date.hour, date.minute, date.second)
        val zone = zoneName ?: when (random.nextInt(3)) {
            0 -> date.offset.id.let { if (it == "Z") "+0000" else it.replace(":", "") }
            1 -> date.offset.id.let { if (it == "Z") "+00:00" else it }
            else -> date.offset.id.let { if (it == "Z") "GMT" else it.replace(":", "") }
        }
        val comment = if (random.nextInt(5) == 0) " (${zoneName ?: "local"})" else ""
        val pad = if (random.nextBoolean()) " " else "  "
        return "$weekday$day$pad$month $year $time $zone$comment"
    }

    private fun mutate(text: String, random: Random, alphabet: String): String {
        val chars = StringBuilder(text)
        repeat(random.nextInt(1, 4)) {
            if (chars.isEmpty()) return@repeat
            val at = random.nextInt(chars.length)
            when (random.nextInt(3)) {
                0 -> chars.deleteCharAt(at)
                1 -> chars.insert(at, alphabet[random.nextInt(alphabet.length)])
                else -> chars.setCharAt(at, alphabet[random.nextInt(alphabet.length)])
            }
        }
        return chars.toString()
    }
}
