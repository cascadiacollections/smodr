package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.network.SmodrDecodeException
import com.kevintcoughlin.smodr.network.SmodrNetworkException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kxml2.io.KXmlParser

class FeedRepositoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun feed(vararg guids: String) =
        "<rss><channel><title>Show</title>" +
            guids.joinToString("") { "<item><guid>$it</guid><enclosure url=\"https://a/$it.mp3\"/></item>" } +
            "</channel></rss>"

    private class Server(var next: () -> ByteArray)

    private fun repository(server: Server, file: File = File(folder.root, "feed.xml")) = FeedRepository(
        fetch = { server.next() },
        cache = FeedCache(file),
        newParser = { KXmlParser() },
        io = Dispatchers.Unconfined,
        cpu = Dispatchers.Unconfined,
    )

    @Test
    fun `a refreshed feed is cached and read back offline`() = runTest {
        val server = Server { feed("a", "b").toByteArray() }
        assertEquals(listOf("a", "b"), repository(server).refresh().episodes.map { it.guid })

        server.next = { throw SmodrNetworkException("feed", IOException("offline")) }
        val offline = repository(server)
        assertEquals(listOf("a", "b"), offline.cached()!!.episodes.map { it.guid })
        try {
            offline.refresh()
            fail("expected a network error")
        } catch (_: SmodrNetworkException) {
        }
    }

    @Test
    fun `an empty or broken feed doesn't replace the cached one`() = runTest {
        val server = Server { feed("a").toByteArray() }
        val repository = repository(server)
        repository.refresh()

        server.next = { feed().toByteArray() }
        assertTrue(repository.refresh().episodes.isEmpty())
        assertEquals(listOf("a"), repository.cached()!!.episodes.map { it.guid })

        server.next = { "<html>502 Bad Gateway</html>".toByteArray() }
        try {
            repository.refresh()
            fail("expected a decode error")
        } catch (e: SmodrDecodeException) {
            assertTrue(e.cause is FeedParseException)
        }
        assertEquals(listOf("a"), repository.cached()!!.episodes.map { it.guid })
    }

    @Test
    fun `no cache, an unreadable cache and a leftover temporary file read as nothing`() = runTest {
        val file = File(folder.root, "feed.xml")
        val repository = repository(Server { ByteArray(0) }, file)
        assertNull(repository.cached())

        file.writeText("<rss><channel><item>")
        assertNull(repository.cached())

        file.delete()
        File(folder.root, "feed.xml.tmp").writeText(feed("half"))
        assertNull(repository.cached())
    }

    @Test
    fun `writing the cache replaces it whole`() {
        val file = File(folder.root, "nested/feed.xml")
        val cache = FeedCache(file)
        cache.write("one".toByteArray())
        cache.write("two".toByteArray())
        assertEquals("two", String(cache.read()!!))
        assertEquals(listOf("feed.xml"), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a cache file over the size limit is not read`() {
        val file = File(folder.root, "feed.xml")
        file.writeBytes(ByteArray(11))
        assertNull(FeedCache(file, maxBytes = 10).read())
    }
}
