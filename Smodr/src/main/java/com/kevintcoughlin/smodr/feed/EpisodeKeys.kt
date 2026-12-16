package com.kevintcoughlin.smodr.feed

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * Stable keys for a feed's episodes. Saved positions are stored under these keys, so a key
 * must not change when new episodes come out or the feed is cut short.
 *
 * The rule is shared with podr (#232), podr-service (#734) and podcast.koplugin (#27):
 * - An episode's key is its guid, else its audio URL, else its link.
 * - A repeated key (a rerun, a copied item) becomes `key#` plus the first 12 hex digits of
 *   the SHA-256 of its audio URL, else its date, else its title.
 * - Identical copies after that get `-2`, `-3`, in feed order.
 * - The first occurrence keeps the bare key, and a repeat's key depends only on the items
 *   before it, so prepending episodes or capping the list never renames one.
 */
object EpisodeKeys {

    /** The fields the key rule reads, as written in the feed (outer whitespace trimmed). */
    data class Source(
        val guid: String,
        val audioUrl: String,
        val link: String,
        val pubDate: String,
        val title: String,
    )

    /** The keys for [sources], in the same order. An empty key means the item has nothing to key by. */
    fun assign(sources: List<Source>): List<String> {
        val used = HashSet<String>()
        return sources.map { source ->
            var key = source.guid.ifEmpty { source.audioUrl }.ifEmpty { source.link }
            if (key in used) {
                val what = source.audioUrl.ifEmpty { source.pubDate }.ifEmpty { source.title }
                val stem = "$key#${sha256Hex(what).take(SUFFIX_HEX_DIGITS)}"
                key = stem
                var n = 1
                while (key in used) {
                    n += 1
                    key = "$stem-$n"
                }
            }
            if (key.isNotEmpty()) used += key
            key
        }
    }

    /** SHA-256 of [text] as UTF-8; a lone surrogate counts as U+FFFD, as podr hashes it. */
    internal fun sha256Hex(text: String): String {
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .replaceWith(REPLACEMENT_UTF8)
        val buffer = encoder.encode(CharBuffer.wrap(text))
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private const val SUFFIX_HEX_DIGITS = 12
    private val REPLACEMENT_UTF8 = byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte())
}
