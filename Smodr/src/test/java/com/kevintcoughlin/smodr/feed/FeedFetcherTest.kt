package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.network.RetrofitClient
import com.kevintcoughlin.smodr.network.SmodrEmptyBodyException
import com.kevintcoughlin.smodr.network.SmodrHttpException
import com.kevintcoughlin.smodr.network.SmodrNetworkException
import com.kevintcoughlin.smodr.network.SmodrTooLargeException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class FeedFetcherTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fetcher(maxBytes: Long = 1_000, callTimeoutMs: Long = 5_000) = FeedFetcher(
        OkHttpClient.Builder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build(),
        server.url("/feed").toString(),
        maxBytes,
    )

    private inline fun <reified T : Throwable> fetchFails(fetcher: FeedFetcher): T {
        try {
            runBlocking { fetcher.fetch() }
        } catch (e: Throwable) {
            assertTrue("expected ${T::class.simpleName}, got $e", e is T)
            return e as T
        }
        fail("expected ${T::class.simpleName}")
        throw AssertionError()
    }

    @Test
    fun `a feed comes back as bytes, asked for as RSS`() {
        server.enqueue(MockResponse().setBody("<rss/>"))
        assertArrayEquals("<rss/>".toByteArray(), runBlocking { fetcher().fetch() })
        assertEquals(RetrofitClient.ACCEPT_HEADER, server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun `a body at the limit is read and one byte more is refused`() {
        server.enqueue(MockResponse().setBody("x".repeat(1_000)))
        assertEquals(1_000, runBlocking { fetcher().fetch() }.size)
        server.enqueue(MockResponse().setBody("x".repeat(1_001)))
        fetchFails<SmodrTooLargeException>(fetcher())
    }

    @Test
    fun `an oversized chunked body without a length is refused part way`() {
        server.enqueue(MockResponse().setChunkedBody("x".repeat(200_000), 1_024))
        fetchFails<SmodrTooLargeException>(fetcher(maxBytes = 10_000))
    }

    @Test
    fun `a large Content-Length is refused before the body is read`() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(50_000))))
        fetchFails<SmodrTooLargeException>(fetcher(maxBytes = 10_000))
    }

    @Test
    fun `HTTP errors and empty bodies are typed`() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(503, fetchFails<SmodrHttpException>(fetcher()).code)
        server.enqueue(MockResponse().setBody(""))
        fetchFails<SmodrEmptyBodyException>(fetcher())
    }

    @Test
    fun `a dropped connection is a network error`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        fetchFails<SmodrNetworkException>(fetcher())
    }

    @Test
    fun `a server that trickles the body is cut off by the call timeout`() {
        // 100 bytes, 1 byte every 100 ms: 10 s, but the whole call may take 500 ms.
        server.enqueue(MockResponse().setBody("x".repeat(100)).throttleBody(1, 100, TimeUnit.MILLISECONDS))
        val start = System.nanoTime()
        fetchFails<SmodrNetworkException>(fetcher(callTimeoutMs = 500))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test
    fun `cancelling the caller cancels the request`() = runBlocking {
        server.enqueue(MockResponse().setBody("x").setHeadersDelay(10, TimeUnit.SECONDS))
        val fetch = async(Dispatchers.IO) { fetcher(callTimeoutMs = 60_000).fetch() }
        // Wait until the request is out and waiting on the headers. A fixed delay passed even
        // when it wasn't (a slow runner cancelled before sending), so the test could stop
        // testing what it says without failing.
        assertNotNull(server.takeRequest(10, TimeUnit.SECONDS))
        val start = System.nanoTime()
        withTimeout(5_000) {
            fetch.cancel()
            fetch.join()
        }
        assertTrue(fetch.isCancelled)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test
    fun `fetch errors redact query tokens and secret path segments from the feed URL`() {
        val secretUrl = server.url("/private/a8F3k29Dq0LmZ7xY1bWc.rss?token=s3cr3t").toString()
        fun secretFetcher() = FeedFetcher(
            OkHttpClient.Builder().callTimeout(5_000, TimeUnit.MILLISECONDS).build(),
            secretUrl,
            maxBytes = 10,
        )

        server.enqueue(MockResponse().setResponseCode(503))
        val httpError = fetchFails<SmodrHttpException>(secretFetcher())
        assertFalse(httpError.message!!, httpError.message!!.contains("s3cr3t"))
        assertFalse(httpError.message!!, httpError.message!!.contains("a8F3k29Dq0LmZ7xY1bWc"))

        server.enqueue(MockResponse().setBody("x".repeat(20)))
        val tooLargeError = fetchFails<SmodrTooLargeException>(secretFetcher())
        assertFalse(tooLargeError.message!!, tooLargeError.message!!.contains("s3cr3t"))
        assertFalse(tooLargeError.message!!, tooLargeError.message!!.contains("a8F3k29Dq0LmZ7xY1bWc"))

        server.enqueue(MockResponse().setBody(""))
        val emptyError = fetchFails<SmodrEmptyBodyException>(secretFetcher())
        assertFalse(emptyError.message!!, emptyError.message!!.contains("s3cr3t"))
        assertFalse(emptyError.message!!, emptyError.message!!.contains("a8F3k29Dq0LmZ7xY1bWc"))

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val networkError = fetchFails<SmodrNetworkException>(secretFetcher())
        assertFalse(networkError.message!!, networkError.message!!.contains("s3cr3t"))
        assertFalse(networkError.message!!, networkError.message!!.contains("a8F3k29Dq0LmZ7xY1bWc"))
    }

    @Test
    fun `cross-scheme redirects are refused while same-scheme redirects succeed`() {
        val lookedUpHosts = mutableListOf<String>()
        val trackingDns = Dns { hostname ->
            lookedUpHosts += hostname
            if (hostname == "redirected.example.test") throw UnknownHostException(hostname)
            Dns.SYSTEM.lookup(hostname)
        }
        val baseClient = OkHttpClient.Builder()
            .readTimeout(5, TimeUnit.SECONDS)
            .dns(trackingDns)
            .build()
        val bounded = FeedFetcher.boundedClient(baseClient)
        assertFalse("boundedClient must disable cross-scheme SSL redirects", bounded.followSslRedirects)

        // Cross-scheme redirect (HTTP -> HTTPS, and symmetrically HTTPS -> HTTP in production)
        // must not be followed so feed fetches never downgrade from HTTPS to plain HTTP.
        val crossSchemeFetcher = FeedFetcher(baseClient, server.url("/downgrade.rss").toString(), maxBytes = 1_000)
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://redirected.example.test/feed.rss"),
        )
        val redirectError = fetchFails<SmodrHttpException>(crossSchemeFetcher)
        assertEquals(302, redirectError.code)
        assertTrue(
            "Cross-scheme redirect target must not be contacted: $lookedUpHosts",
            "redirected.example.test" !in lookedUpHosts,
        )

        // Same-scheme redirects still work as usual.
        val sameSchemeFetcher = FeedFetcher(bounded, server.url("/redirect.rss").toString(), maxBytes = 1_000)
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", server.url("/final.rss").toString()),
        )
        server.enqueue(MockResponse().setBody("<rss/>"))
        assertArrayEquals("<rss/>".toByteArray(), runBlocking { sameSchemeFetcher.fetch() })
    }
}
