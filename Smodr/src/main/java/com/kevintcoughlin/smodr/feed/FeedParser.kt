package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.models.Item
import com.kevintcoughlin.smodr.models.secureArtworkUrl
import com.kevintcoughlin.smodr.models.secureEnclosureUrl
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.min

/** A parsed podcast feed: its title and its playable episodes, in feed order. */
data class ParsedFeed(
    val title: String,
    val episodes: List<Item>,
    /** Items left out because they have no playable audio. */
    val skipped: Int = 0,
    /** Whether the feed had more than [FeedParser.MAX_ITEMS] items and the rest were not read. */
    val truncated: Boolean = false,
    /** The podcast's `itunes:image`, when it is an https URL with a host (see [secureArtworkUrl]). */
    val artworkUrl: String? = null,
)

/** The document is not an RSS feed this app can read, or it breaks one of the parser's limits. */
class FeedParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Reads an RSS 2.0 (or RSS 1.0) podcast feed with a pull parser, within fixed limits, so a
 * hostile or broken feed can cost at most a bounded amount of time and memory:
 *
 * - A `<!DOCTYPE>` is refused before any entity it declares can be expanded (billion laughs,
 *   external entities). A podcast feed has no use for one.
 * - Elements plus attributes are counted; past [MAX_NODES] the feed is refused.
 * - A tag with more than [MAX_ATTRIBUTES_PER_TAG] attributes is refused before the pull
 *   parser reads it: its attribute table grows a few slots at a time, so one tag with half a
 *   million attributes took minutes. A tag can't contain `<`, so any stretch without `<` that
 *   holds more `=` than that is refused (podr-service#734 does the same).
 * - Parsing stops after [MAX_PARSE_MILLIS].
 * - A document that ends inside an element (a cut-off download) is refused.
 * - At most [MAX_ITEMS] items are read; the rest of the document is ignored.
 * - Each text field keeps at most a few thousand characters.
 *
 * The caller bounds the document's size (see [FeedFetcher]). An item is kept only when it has
 * an enclosure (or `media:content`) that can be played: an http(s) URL with a host and an
 * audio, video or unspecified type. Keys come from [EpisodeKeys] and are assigned over every
 * item, playable or not, so leaving one out never renames another.
 */
object FeedParser {
    const val MAX_ITEMS = 3_000
    const val MAX_NODES = 500_000
    const val MAX_TITLE_CHARS = 500
    const val MAX_TEXT_CHARS = 4_000
    const val MAX_URL_CHARS = 4_096
    const val MAX_ATTRIBUTES_PER_TAG = 50_000
    const val MAX_PARSE_MILLIS = 15_000L

    private const val DEADLINE_CHECK_EVERY = 64
    private const val RSS1 = "http://purl.org/rss/1.0/"
    private const val ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"
    private const val MEDIA = "http://search.yahoo.com/mrss/"

    /**
     * Parses [document] with [parser], a fresh XmlPullParser (Android's `Xml.newPullParser()`).
     * The encoding comes from a byte order mark or the XML declaration, UTF-8 by default.
     *
     * @throws FeedParseException when the document isn't a readable feed.
     */
    fun parse(document: ByteArray, parser: XmlPullParser, now: () -> Long = System::nanoTime): ParsedFeed {
        if (hasAttributeBomb(document)) throw FeedParseException("A tag has too many attributes")
        try {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(ByteArrayInputStream(document), null)
            return Reader(parser, now).read()
        } catch (e: XmlPullParserException) {
            throw FeedParseException("Malformed feed: ${e.message}", e)
        } catch (e: IOException) {
            throw FeedParseException("Unreadable feed: ${e.message}", e)
        } catch (e: RuntimeException) {
            // A parser bug on hostile input must not crash the app.
            throw FeedParseException("Unreadable feed: $e", e)
        }
    }

    /** Whether a stretch of [document] without `<` holds more than [MAX_ATTRIBUTES_PER_TAG] `=`. */
    internal fun hasAttributeBomb(document: ByteArray): Boolean {
        var equals = 0
        for (byte in document) {
            when (byte) {
                LT -> equals = 0
                EQ -> if (++equals > MAX_ATTRIBUTES_PER_TAG) return true
            }
        }
        return false
    }

    private const val LT = '<'.code.toByte()
    private const val EQ = '='.code.toByte()

    /** Whether an enclosure's MIME type can be played; an empty type is given the benefit of the doubt. */
    internal fun isPlayableType(type: String): Boolean {
        val mime = type.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime.isEmpty() || mime.startsWith("audio/") || mime.startsWith("video/") ||
            mime == "application/octet-stream" || mime == "application/ogg"
    }

    private class Media(val url: String, val type: String)

    private class RawItem {
        var guid = ""
        var title = ""
        var itunesTitle = ""
        var pubDate = ""
        var link = ""
        var description = ""
        var itunesSummary = ""
        var duration = ""
        val enclosures = ArrayList<Media>(1)
        val mediaContents = ArrayList<Media>(1)

        /** The audio URL the key rule reads: the first enclosure's, else the first media:content's. */
        val keyAudioUrl: String
            get() = (enclosures.firstOrNull() ?: mediaContents.firstOrNull())?.url.orEmpty()

        /** The first candidate that can be played, enclosures first. */
        val playable: Media?
            get() = (enclosures.asSequence() + mediaContents.asSequence())
                .firstOrNull { isPlayableType(it.type) && secureEnclosureUrl(it.url) != null }
    }

    private class Reader(private val xml: XmlPullParser, private val now: () -> Long) {
        private var nodes = 0
        private var open = 0
        private var tags = 0
        private val deadline = now() + MAX_PARSE_MILLIS * 1_000_000

        fun read(): ParsedFeed {
            var channelTitle = ""
            var artwork: String? = null
            val items = ArrayList<RawItem>()
            var item: RawItem? = null
            var itemDepth = 0
            var truncated = false
            var sawRoot = false
            loop@ while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> {
                        if (open != 0) throw FeedParseException("The feed ends inside an element")
                        break@loop
                    }
                    XmlPullParser.START_TAG -> {
                        val depth = xml.depth
                        val ns = xml.namespace.orEmpty()
                        val name = xml.name
                        val current = item
                        when {
                            depth == 1 -> {
                                if (name != "rss" && name != "RDF") throw FeedParseException("Not an RSS feed: <$name>")
                                sawRoot = true
                            }
                            current == null && name == "item" && (ns.isEmpty() || ns == RSS1) -> {
                                if (items.size == MAX_ITEMS) {
                                    truncated = true
                                    break@loop
                                }
                                item = RawItem()
                                itemDepth = depth
                            }
                            current == null && depth == 3 && name == "title" && channelTitle.isEmpty() &&
                                (ns.isEmpty() || ns == RSS1) -> channelTitle = readText(MAX_TITLE_CHARS)
                            current == null && depth == 3 && name == "image" && artwork == null &&
                                ns.equals(ITUNES, ignoreCase = true) ->
                                artwork = secureArtworkUrl(attribute("href").take(MAX_URL_CHARS))
                            current != null && depth == itemDepth + 1 -> readField(current, ns, name)
                        }
                    }
                    XmlPullParser.END_TAG -> if (item != null && xml.depth == itemDepth) {
                        items += item
                        item = null
                    }
                }
            }
            if (!sawRoot) throw FeedParseException("Not an RSS feed: no root element")
            return toFeed(channelTitle, items, truncated).copy(artworkUrl = artwork)
        }

        private fun readField(item: RawItem, ns: String, name: String) {
            val plain = ns.isEmpty() || ns == RSS1
            val itunes = ns.equals(ITUNES, ignoreCase = true)
            when {
                plain && name == "title" -> item.title = readText(MAX_TITLE_CHARS)
                plain && name == "guid" -> item.guid = readText(MAX_URL_CHARS)
                plain && name == "pubDate" -> item.pubDate = readText(MAX_TITLE_CHARS)
                plain && name == "link" -> item.link = readText(MAX_URL_CHARS)
                plain && name == "description" -> item.description = readText(MAX_TEXT_CHARS)
                plain && name == "enclosure" -> item.enclosures += media(typeAttribute = "type")
                itunes && name == "title" -> item.itunesTitle = readText(MAX_TITLE_CHARS)
                itunes && name == "duration" -> item.duration = readText(MAX_TITLE_CHARS)
                itunes && name == "summary" -> item.itunesSummary = readText(MAX_TEXT_CHARS)
                ns == MEDIA && name == "content" -> item.mediaContents += media(typeAttribute = "type")
            }
        }

        private fun media(typeAttribute: String) = Media(
            url = attribute("url").take(MAX_URL_CHARS).trim(),
            type = attribute(typeAttribute).take(MAX_TITLE_CHARS),
        )

        private fun attribute(name: String): String = xml.getAttributeValue(null, name).orEmpty()

        /** The next token, refusing a DOCTYPE and counting elements and attributes. */
        private fun next(): Int {
            val type = xml.nextToken()
            when (type) {
                XmlPullParser.DOCDECL -> throw FeedParseException("A feed may not declare a DOCTYPE")
                XmlPullParser.START_TAG -> {
                    open++
                    nodes += 1 + xml.attributeCount
                    if (nodes > MAX_NODES) throw FeedParseException("Too many elements")
                    if (++tags % DEADLINE_CHECK_EVERY == 0 && now() > deadline) {
                        throw FeedParseException("The feed took too long to read")
                    }
                }
                XmlPullParser.END_TAG -> open--
            }
            return type
        }

        /**
         * The text of the element just started, through its end tag (nested markup is skipped),
         * outer whitespace trimmed, at most [cap] characters.
         */
        private fun readText(cap: Int): String {
            val text = StringBuilder()
            var depth = 1
            while (depth > 0) {
                when (next()) {
                    XmlPullParser.START_TAG -> depth++
                    XmlPullParser.END_TAG -> depth--
                    XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF ->
                        if (text.length < cap) {
                            val piece = xml.text.orEmpty()
                            text.append(piece, 0, min(piece.length, cap - text.length))
                        }
                    XmlPullParser.END_DOCUMENT -> throw FeedParseException("The feed ends inside an element")
                }
            }
            return text.trim().toString()
        }

        private fun toFeed(title: String, items: List<RawItem>, truncated: Boolean): ParsedFeed {
            val keys = EpisodeKeys.assign(
                items.map {
                    EpisodeKeys.Source(
                        guid = it.guid,
                        audioUrl = it.keyAudioUrl,
                        link = it.link,
                        pubDate = it.pubDate,
                        title = it.title.ifEmpty { it.itunesTitle },
                    )
                },
            )
            val episodes = ArrayList<Item>(items.size)
            items.forEachIndexed { index, raw ->
                val audio = raw.playable ?: return@forEachIndexed
                episodes += Item(
                    guid = keys[index],
                    title = raw.title.ifEmpty { raw.itunesTitle }.ifEmpty { null },
                    pubDate = raw.pubDate.ifEmpty { null },
                    duration = raw.duration.ifEmpty { null },
                    summary = raw.description.ifEmpty { raw.itunesSummary }.ifEmpty { null },
                    origEnclosureLink = audio.url,
                )
            }
            return ParsedFeed(title, episodes, skipped = items.size - episodes.size, truncated = truncated)
        }
    }
}
