package com.kevintcoughlin.smodr.viewholders

import java.time.OffsetDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeViewDateTest {

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, offsetHours: Int) =
        OffsetDateTime.of(year, month, day, hour, minute, second, 0, ZoneOffset.ofHours(offsetHours))

    @Test
    fun `a wrong weekday still parses`() {
        // 15 Aug 2023 was a Tuesday; the strict RFC 1123 parser rejected this.
        assertEquals(at(2023, 8, 15, 10, 0, 0, -4), EpisodeView.parsePubDate("Mon, 15 Aug 2023 10:00:00 -0400"))
    }

    @Test
    fun `zone names, short years, whitespace and missing seconds parse`() {
        assertEquals(at(2072, 4, 6, 11, 9, 31, -5), EpisodeView.parsePubDate("Wed, 06 Apr 2072 11:09:31 EST"))
        assertEquals(at(2072, 4, 6, 11, 9, 31, -7), EpisodeView.parsePubDate("Wed, 06 Apr 2072 11:09:31 PDT"))
        assertEquals(at(2072, 4, 6, 11, 9, 31, 0), EpisodeView.parsePubDate("Wed, 06 Apr 2072 11:09:31 UT"))
        assertEquals(at(2072, 4, 6, 11, 9, 31, 0), EpisodeView.parsePubDate(" Wed, 06 Apr 2072 11:09:31 GMT\n"))
        assertEquals(at(1985, 7, 12, 7, 28, 0, 1), EpisodeView.parsePubDate("12 jul 85 07:28 +0100"))
        assertEquals(at(2024, 1, 2, 3, 4, 5, 0), EpisodeView.parsePubDate("Tue, 2 Jan 24 03:04:05 Z"))
    }

    @Test
    fun `ISO 8601 parses`() {
        assertEquals(at(2072, 4, 6, 17, 25, 31, 1), EpisodeView.parsePubDate("2072-04-06T17:25:31+01:00"))
    }

    @Test
    fun `non-dates are null`() {
        assertNull(EpisodeView.parsePubDate(null))
        assertNull(EpisodeView.parsePubDate("   "))
        assertNull(EpisodeView.parsePubDate("not a date"))
        assertNull(EpisodeView.parsePubDate("Wed, 31 Feb 2024 10:00:00 +0000"))
        assertNull(EpisodeView.parsePubDate("Wed, 06 Foo 2024 10:00:00 +0000"))
        assertNull(EpisodeView.parsePubDate("Wed, 06 Apr 2024 25:00:00 +0000"))
    }

    @Test
    fun `ISO dates with a +0000 offset are read strictly`() {
        assertEquals(at(2026, 12, 16, 10, 0, 0, 0), EpisodeView.parsePubDate("2026-12-16T10:00:00+0000"))
        // The "+0000" formatter resolved leniently: Feb 30 read as Feb 28, 24:00 as the next day.
        assertNull(EpisodeView.parsePubDate("2026-02-30T10:00:00+0000"))
        assertNull(EpisodeView.parsePubDate("2026-04-31T10:00:00+0000"))
        assertNull(EpisodeView.parsePubDate("2026-12-16T24:00:00+0000"))
        assertNull(EpisodeView.parsePubDate("2026-02-30T10:00:00+00:00"))
    }

    @Test
    fun `titles, numbers and signed years are not dates`() {
        // What podr's Date() read loosely (podr#233): "Episode 12" as December 2001, and so on.
        assertNull(EpisodeView.parsePubDate("Episode 12"))
        assertNull(EpisodeView.parsePubDate("12"))
        assertNull(EpisodeView.parsePubDate("1e3"))
        assertNull(EpisodeView.parsePubDate("+12026-12-16T10:00:00+00:00"))
        assertNull(EpisodeView.parsePubDate("Wed, 30 Feb 2026 10:00:00 GMT"))
    }
}
