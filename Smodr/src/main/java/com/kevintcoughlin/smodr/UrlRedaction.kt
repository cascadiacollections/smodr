package com.kevintcoughlin.smodr

/**
 * Takes credentials out of web addresses before they leave the app's own memory: logcat,
 * Crashlytics logs and analytics. Podcast hosts put listener keys in audio and feed addresses
 * (`?token=`, `user:pass@`, `/feeds/<key>.mp3`), and those must not be reported.
 *
 * The rule is podr's `redactUrl` (cascadiacollections/podr#233): keep the scheme, host and
 * path; drop the user and password, the query and the fragment, and any path segment that
 * looks like a key (long unbroken letters mixed with digits, or a UUID). What remains still
 * says which host and which file.
 */
object UrlRedaction {

    /** A path segment that reads like a credential rather than a name. */
    private val SECRET_SEGMENT = Regex("""^(?=.*\d)(?=.*[A-Za-z])[A-Za-z\d_]{20,}$""")
    private val UUID_SEGMENT = Regex("""^[\da-fA-F]{8}-[\da-fA-F]{4}-[\da-fA-F]{4}-[\da-fA-F]{4}-[\da-fA-F]{12}$""")

    /** A file extension, kept so the redacted address still says what it was. */
    private val EXTENSION = Regex("""\.[A-Za-z\d]{1,5}$""")

    /** A web address inside free text; it runs to the next whitespace or quote. */
    private val URL_IN_TEXT = Regex("""(?i)\bhttps?://[^\s"'<>]+""")

    private const val ELLIPSIS = "…"

    /**
     * [value] without its credentials when it is an http(s) or scheme-relative (`//host/...`)
     * address; anything else, such as a guid, is returned as it is.
     */
    fun redactUrl(value: String): String {
        val trimmed = value.trim()
        val (prefix, rest) = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "https://" to trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "http://" to trimmed.substring(7)
            trimmed.startsWith("//") && !trimmed.startsWith("///") -> "//" to trimmed.substring(2)
            else -> return value
        }
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val host = authority.substringAfterLast('@')
        if (prefix == "//" && (host.isEmpty() || authority.any { it.isWhitespace() })) return value
        val afterAuthority = rest.substring(authorityEnd)
        val pathEnd = afterAuthority.indexOfFirst { it == '?' || it == '#' }
            .let { if (it < 0) afterAuthority.length else it }
        val path = redactPath(afterAuthority.substring(0, pathEnd))
        val hasQuery = afterAuthority.getOrNull(pathEnd) == '?'
        return "$prefix$host$path${if (hasQuery) "?$ELLIPSIS" else ""}"
    }

    /** [text] with every http(s) address in it redacted, for log lines and error messages. */
    fun redactUrlsIn(text: String): String =
        if (!text.contains("://")) {
            text
        } else {
            URL_IN_TEXT.replace(text) { match ->
                val raw = match.value
                val end = trimTrailingPunctuation(raw)
                redactUrl(raw.substring(0, end)) + raw.substring(end)
            }
        }

    /**
     * Index past the URL portion of [raw], leaving trailing sentence punctuation and unbalanced
     * closing delimiters (`)`, `]`, `}`) outside the URL so secret path segments aren't masked
     * by adjacent prose punctuation and balanced IPv6 hosts like `[::1]` stay intact.
     */
    private fun trimTrailingPunctuation(raw: String): Int {
        var end = raw.length
        while (end > 0) {
            val ch = raw[end - 1]
            val strip = when (ch) {
                '.', ',', ';', ':' -> true
                ')' -> hasUnmatchedClose(raw, end, '(', ')')
                ']' -> hasUnmatchedClose(raw, end, '[', ']')
                '}' -> hasUnmatchedClose(raw, end, '{', '}')
                else -> false
            }
            if (!strip) break
            end--
        }
        return end
    }

    private fun hasUnmatchedClose(text: String, end: Int, open: Char, close: Char): Boolean {
        var opens = 0
        var closes = 0
        for (i in 0 until end) {
            when (text[i]) {
                open -> opens++
                close -> closes++
            }
        }
        return closes > opens
    }

    private fun redactPath(path: String): String {
        val segments = path.split('/')
        return segments.mapIndexed { index, segment ->
            val cleaned = if (isEmbeddedHttpAuthority(segments, index)) {
                segment.substringAfterLast('@')
            } else {
                segment
            }
            redactSegment(cleaned)
        }.joinToString("/")
    }

    private fun isEmbeddedHttpAuthority(segments: List<String>, index: Int): Boolean =
        index >= 2 &&
            segments[index - 1].isEmpty() &&
            (segments[index - 2].equals("http:", ignoreCase = true) ||
                segments[index - 2].equals("https:", ignoreCase = true))

    private fun redactSegment(segment: String): String {
        val extension = EXTENSION.find(segment)?.value.orEmpty()
        val stem = segment.dropLast(extension.length)
        return if (SECRET_SEGMENT.matches(stem) || UUID_SEGMENT.matches(stem)) "$ELLIPSIS$extension" else segment
    }
}
