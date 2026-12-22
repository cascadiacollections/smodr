package com.kevintcoughlin.smodr.services

import com.kevintcoughlin.smodr.feed.FeedParser
import com.kevintcoughlin.smodr.models.secureArtworkUrl
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.kxml2.io.KXmlParser

class ArtworkLoaderTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    private fun loader(maxBytes: Long = 1_000) = ArtworkLoader(
        OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build(),
        maxBytes = maxBytes,
    )

    private fun channel(image: String) = """<?xml version="1.0"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
        <title>Show</title>$image
        <item><guid>a</guid><enclosure url="https://cdn.example.com/a.mp3" type="audio/mpeg"/>
        <itunes:image href="https://cdn.example.com/episode.jpg"/></item></channel></rss>""".toByteArray()

    private fun artworkOf(image: String) = FeedParser.parse(channel(image), KXmlParser()).artworkUrl

    @Test
    fun `the feed's https artwork is read, the episode's own image is not the podcast's`() {
        assertEquals("https://cdn.example.com/show.jpg", artworkOf("""<itunes:image href=" https://cdn.example.com/show.jpg "/>"""))
        assertNull(artworkOf(""))
        // The first channel image wins.
        assertEquals(
            "https://a.example/1.jpg",
            artworkOf("""<itunes:image href="https://a.example/1.jpg"/><itunes:image href="https://a.example/2.jpg"/>"""),
        )
    }

    @Test
    fun `artwork must be https with a host`() {
        listOf(
            "http://cdn.example.com/show.jpg", "//cdn.example.com/show.jpg", "file:///sdcard/x.jpg",
            "javascript:alert(1)", "data:image/png;base64,AAAA", "content://media/1", "https://", "https:///x.jpg",
            "https://?x", "/show.jpg", "",
        ).forEach {
            assertNull(it, secureArtworkUrl(it))
            assertNull(it, artworkOf("""<itunes:image href="$it"/>"""))
        }
        assertEquals("https://cdn.example.com/a.jpg", secureArtworkUrl("HTTPS://cdn.example.com/a.jpg"))
    }

    @Test
    fun `fetch refuses anything but https before making a request`() {
        server.enqueue(MockResponse().setBody("img"))
        assertNull(loader().fetch(server.url("/a.jpg").toString()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `cross-scheme redirects are refused while same-scheme redirects succeed`() {
        val lookedUpHosts = mutableListOf<String>()
        val trackingDns = Dns { hostname ->
            lookedUpHosts += hostname
            if (hostname == "redirected.example.test") throw UnknownHostException(hostname)
            Dns.SYSTEM.lookup(hostname)
        }
        val customLoader = ArtworkLoader(
            OkHttpClient.Builder()
                .readTimeout(5, TimeUnit.SECONDS)
                .dns(trackingDns)
                .build(),
            maxBytes = 1_000,
        )

        // Cross-scheme redirect (HTTP -> HTTPS, and symmetrically HTTPS -> HTTP in production)
        // must not be followed so artwork fetches never downgrade from HTTPS to plain HTTP.
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://redirected.example.test/art.jpg"),
        )
        assertNull(customLoader.download(server.url("/downgrade.jpg").toString()))
        assertTrue(
            "Cross-scheme redirect target must not be contacted: $lookedUpHosts",
            "redirected.example.test" !in lookedUpHosts,
        )

        // Same-scheme redirects still work as usual.
        val expected = ByteArray(16) { 3 }
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", server.url("/final.jpg").toString()),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(expected)))
        assertArrayEquals(expected, customLoader.download(server.url("/redirect.jpg").toString()))
    }

    @Test
    fun `download returns the bytes within the limit`() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1_000) { 7 })))
        assertArrayEquals(ByteArray(1_000) { 7 }, loader().download(server.url("/a.jpg").toString()))
        assertEquals("image/*", server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun `oversized, failed, empty and dropped downloads are no artwork`() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1_001))))
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(ByteArray(5_000)), 512))
        server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
        server.enqueue(MockResponse())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        repeat(5) { assertNull("response $it", loader().download(server.url("/a.jpg").toString())) }
    }

    @Test
    fun `sample sizes keep both sides at least the target`() {
        assertEquals(1, sampleSizeFor(512, 512, 512))
        assertEquals(1, sampleSizeFor(1_000, 1_000, 512))
        assertEquals(2, sampleSizeFor(1_400, 1_400, 512))
        assertEquals(4, sampleSizeFor(3_000, 3_000, 512))
        assertEquals(1, sampleSizeFor(3_000, 100, 512))
        assertEquals(1, sampleSizeFor(0, 0, 512))
    }
}
