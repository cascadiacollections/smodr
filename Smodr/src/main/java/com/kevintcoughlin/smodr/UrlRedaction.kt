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
     * [value] without its credentials when it is an http(s) address; anything else, such as a
     * guid, is returned as it is.
     */
    fun redactUrl(value: String): String {
        val schemeEnd = value.indexOf("://")
        if (schemeEnd <= 0) return value
        val scheme = value.substring(0, schemeEnd)
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) return value
        val rest = value.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) rest.length else it }
        val host = rest.substring(0, authorityEnd).substringAfterLast('@')
        val afterAuthority = rest.substring(authorityEnd)
        val pathEnd = afterAuthority.indexOfFirst { it == '?' || it == '#' }
            .let { if (it < 0) afterAuthority.length else it }
        val path = afterAuthority.substring(0, pathEnd).split('/').joinToString("/", transform = ::redactSegment)
        val hasQuery = afterAuthority.getOrNull(pathEnd) == '?'
        return "${scheme.lowercase()}://$host$path${if (hasQuery) "?$ELLIPSIS" else ""}"
    }

    /** [text] with every http(s) address in it redacted, for log lines and error messages. */
    fun redactUrlsIn(text: String): String =
        if (!text.contains("://")) text else URL_IN_TEXT.replace(text) { redactUrl(it.value) }

    private fun redactSegment(segment: String): String {
        val extension = EXTENSION.find(segment)?.value.orEmpty()
        val stem = segment.dropLast(extension.length)
        return if (SECRET_SEGMENT.matches(stem) || UUID_SEGMENT.matches(stem)) "$ELLIPSIS$extension" else segment
    }
}
