package com.kevintcoughlin.smodr.models

import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import com.kevintcoughlin.smodr.UrlRedaction

/**
 * Sealed interface representing any media that can be played.
 */
sealed interface MediaPlayback {
    val uri: Uri?
}

/**
 * Extension function to convert any object to a Bundle using a mapper function.
 *
 * @param T The type of the object to convert
 * @param mapper Lambda function that defines how to map object properties to Bundle entries
 * @return A Bundle containing the mapped data
 */
inline fun <reified T> T.toBundle(mapper: Bundle.(T) -> Unit): Bundle {
    return Bundle().apply { mapper(this@toBundle) }
}

/**
 * Represents a podcast episode or media item.
 *
 * @property guid Unique identifier for the item
 * @property title The title of the episode
 * @property pubDate Publication date string
 * @property description Full description of the episode
 * @property duration Duration string (e.g., "45 min")
 * @property summary HTML summary of the episode
 * @property origEnclosureLink URL to the media file
 * @property completed Whether the episode has been fully played
 */
data class Item(
    val guid: String = "",
    val title: String? = null,
    val pubDate: String? = null,
    val description: String? = null,
    val duration: String? = null,
    val summary: String? = null,
    val origEnclosureLink: String? = null,
    val completed: Boolean = false,
) : MediaPlayback {

    /**
     * Parses the origEnclosureLink and returns a valid HTTPS Uri, or null if invalid.
     * HTTP links are automatically upgraded to HTTPS.
     */
    override val uri: Uri?
        get() = secureEnclosureUrl(origEnclosureLink)?.toUri()

    /**
     * The analytics parameters for this episode. Addresses are redacted (an enclosure URL can
     * carry a listener's `?token=`, and a guid is often the audio URL), and the show notes are
     * left out: they hold links too, and analytics keeps only their first 100 characters.
     */
    fun eventParams(): Map<String, Any> = buildMap {
        put("guid", UrlRedaction.redactUrl(guid))
        title?.let { put("title", it) }
        pubDate?.let { put("pubDate", it) }
        duration?.let { put("duration", it) }
        origEnclosureLink?.let { put("origEnclosureLink", UrlRedaction.redactUrl(it.trim())) }
        put("completed", completed)
    }

    /** [eventParams] as a Bundle, for Firebase Analytics. */
    fun toEventBundle(): Bundle = toBundle {
        eventParams().forEach { (key, value) ->
            when (value) {
                is Boolean -> putBoolean(key, value)
                else -> putString(key, value.toString())
            }
        }
    }
}

/**
 * Returns [link] as an `https://` URL, or null when it cannot be played safely.
 *
 * - The scheme is matched in any case, and surrounding whitespace (a CDATA newline) is dropped.
 * - `http://` and scheme-relative `//host/...` links are upgraded to HTTPS.
 * - Anything else is rejected: relative paths (there is no base URL to resolve them against),
 *   other schemes such as `file:` or `javascript:`, and URLs without a host, such as `http://`.
 */
fun secureEnclosureUrl(link: String?): String? {
    val text = link?.trim().orEmpty()
    val rest = when {
        text.startsWith("https://", ignoreCase = true) -> text.substring(8)
        text.startsWith("http://", ignoreCase = true) -> text.substring(7)
        text.startsWith("//") -> text.substring(2)
        else -> return null
    }
    val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
    val host = authority.substringAfterLast('@').substringBefore(':')
    if (host.isBlank() || host.any { it.isWhitespace() }) return null
    return "https://$rest"
}

/**
 * Returns [link] when it can be shown as artwork: an `https://` URL with a host, as written.
 * Unlike [secureEnclosureUrl] nothing is upgraded: an image is fetched by the app itself,
 * never over plain HTTP, and any other scheme (`file:`, `data:`, `javascript:`) is refused.
 */
fun secureArtworkUrl(link: String?): String? {
    val text = link?.trim().orEmpty()
    if (!text.startsWith("https://", ignoreCase = true)) return null
    return secureEnclosureUrl(text)
}
