package com.kevintcoughlin.smodr.feed

import com.kevintcoughlin.smodr.network.RetrofitClient
import com.kevintcoughlin.smodr.network.SmodrDataException
import com.kevintcoughlin.smodr.network.SmodrEmptyBodyException
import com.kevintcoughlin.smodr.network.SmodrHttpException
import com.kevintcoughlin.smodr.network.SmodrNetworkException
import com.kevintcoughlin.smodr.network.SmodrTooLargeException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Downloads the feed document, bounded in size and time.
 *
 * - [maxBytes]: a larger `Content-Length` is refused before reading, and a body without one
 *   is refused as soon as it passes the limit, so the most it holds is the limit plus one read.
 * - Time: the client's call timeout covers the whole exchange, including a server that trickles
 *   the body a byte at a time (see [boundedClient]).
 * - Cancelling the caller cancels the request.
 */
class FeedFetcher(
    client: OkHttpClient,
    val url: String,
    private val maxBytes: Long = MAX_FEED_BYTES,
) {
    private val client = client.newBuilder()
        .followSslRedirects(false)
        .build()

    /**
     * @return the body's bytes.
     * @throws SmodrDataException for an HTTP error, an empty or oversized body, or a network failure.
     */
    suspend fun fetch(): ByteArray = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(url)
            .header("Accept", RetrofitClient.ACCEPT_HEADER)
            .build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(SmodrNetworkException(url, e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use { read(it) } })
                }
            },
        )
    }

    private fun read(response: Response): ByteArray {
        if (!response.isSuccessful) throw SmodrHttpException(response.code, url)
        val body = response.body
        if (body.contentLength() > maxBytes) throw SmodrTooLargeException(url, maxBytes)
        val buffer = Buffer()
        try {
            val source = body.source()
            while (source.read(buffer, READ_SIZE) != -1L) {
                if (buffer.size > maxBytes) throw SmodrTooLargeException(url, maxBytes)
            }
        } catch (e: IOException) {
            throw SmodrNetworkException(url, e)
        }
        if (buffer.size == 0L) throw SmodrEmptyBodyException(url)
        return buffer.readByteArray()
    }

    companion object {
        /** The SModcast feed this app plays (Tell 'Em Steve-Dave!, as in the app's history). */
        const val FEED_URL = "https://feeds.feedburner.com/TellEmSteveDave"

        /** About 660 KB for 412 episodes in December 2026; this leaves room for ten times as many. */
        const val MAX_FEED_BYTES = 8L * 1024 * 1024

        /** The longest a whole fetch may take, from DNS to the last byte. */
        const val CALL_TIMEOUT_SECONDS = 30L

        private const val READ_SIZE = 64L * 1024

        /** [base] with a timeout over the whole call and no cross-scheme SSL redirects. */
        fun boundedClient(base: OkHttpClient): OkHttpClient =
            base.newBuilder()
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followSslRedirects(false)
                .build()
    }
}
