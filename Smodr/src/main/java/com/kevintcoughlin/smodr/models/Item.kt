package com.kevintcoughlin.smodr.models

import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri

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
     * Converts this Item into a Bundle for event logging or serialization.
     *
     * @return Bundle containing all item properties
     */
    fun toEventBundle(): Bundle = toBundle {
        putString("guid", guid)
        putString("title", title)
        putString("pubDate", pubDate)
        putString("description", description)
        putString("duration", duration)
        putString("summary", summary)
        putString("origEnclosureLink", origEnclosureLink)
        putBoolean("completed", completed)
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
