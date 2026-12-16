package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.network.SmodrDataException
import com.kevintcoughlin.smodr.network.SmodrDecodeException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The last feed that parsed with at least one episode, kept as the raw document so it is read
 * back through the same parser and limits as a fresh one.
 */
class FeedCache(private val file: File, private val maxBytes: Long = FeedFetcher.MAX_FEED_BYTES) {

    /** The cached document, or null when there is none or it can't be read. */
    fun read(): ByteArray? = try {
        file.takeIf { it.isFile && it.length() in 1..maxBytes }?.readBytes()
    } catch (_: IOException) {
        null
    }

    /** Replaces the cached document in one step, so a crash mid-write leaves the old one. */
    fun write(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not replace $file")
        }
    }
}

/**
 * Loads the podcast feed from the network, or from the last good copy on disk when offline.
 * Reading happens on [io] and parsing on [cpu].
 */
class FeedRepository(
    private val fetch: suspend () -> ByteArray,
    private val cache: FeedCache,
    private val newParser: () -> XmlPullParser,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
    private val log: (message: String, throwable: Throwable?) -> Unit = { _, _ -> },
) {
    /** The cached feed, or null when there is none or it no longer parses. */
    suspend fun cached(): ParsedFeed? {
        val bytes = withContext(io) { cache.read() } ?: return null
        return try {
            parse(bytes)
        } catch (e: FeedParseException) {
            log("The cached feed no longer parses", e)
            null
        }
    }

    /**
     * Fetches and parses the feed. A feed with episodes replaces the cached copy; an empty one
     * doesn't, so a publishing glitch can't wipe the offline list.
     *
     * @throws SmodrDataException when the feed can't be fetched or read.
     */
    suspend fun refresh(): ParsedFeed {
        val bytes = fetch()
        val feed = try {
            parse(bytes)
        } catch (e: FeedParseException) {
            throw SmodrDecodeException(ENDPOINT, e)
        }
        if (feed.episodes.isNotEmpty()) {
            withContext(io) {
                try {
                    cache.write(bytes)
                } catch (e: IOException) {
                    log("Could not cache the feed", e)
                }
            }
        }
        return feed
    }

    private suspend fun parse(bytes: ByteArray): ParsedFeed = withContext(cpu) {
        FeedParser.parse(bytes, newParser())
    }

    private companion object {
        const val ENDPOINT = "feed"
    }
}
