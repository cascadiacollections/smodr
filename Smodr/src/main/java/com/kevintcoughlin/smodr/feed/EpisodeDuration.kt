package com.kevintcoughlin.smodr.feed

/** Longest duration taken at face value; anything longer is a broken tag, not an episode. */
private const val MAX_SECONDS = 1_000L * 60 * 60

private val SECONDS = Regex("""^(\d{1,10})(?:\.\d{1,6})?$""")
private val CLOCK = Regex("""^(?:(\d{1,4}):)?(\d{1,4}):(\d{1,2})(?:\.\d{1,6})?$""")

/**
 * Reads an `itunes:duration`: whole or fractional seconds (`"22717"`, `"93.5"`), `MM:SS`
 * (minutes may pass 59, `"62:03"`) or `H:MM:SS`. Returns null when the value is missing,
 * zero, out of range or not a duration.
 */
fun parseDurationSeconds(text: String?): Long? {
    val value = text?.trim().orEmpty()
    if (value.isEmpty()) return null
    val seconds = SECONDS.matchEntire(value)?.let { it.groupValues[1].toLong() }
        ?: CLOCK.matchEntire(value)?.let { match ->
            val (hours, minutes, secs) = match.destructured
            val m = minutes.toLong()
            val s = secs.toLong()
            when {
                s > 59 -> return null
                hours.isNotEmpty() && m > 59 -> return null
                else -> hours.ifEmpty { "0" }.toLong() * 3600 + m * 60 + s
            }
        }
        ?: return null
    return seconds.takeIf { it in 1..MAX_SECONDS }
}
