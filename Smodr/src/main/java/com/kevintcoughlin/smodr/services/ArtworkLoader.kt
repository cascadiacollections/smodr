package com.kevintcoughlin.smodr.services

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import com.kevintcoughlin.smodr.models.secureArtworkUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Fetches the podcast's artwork for the notification and the lock screen, within limits: an
 * https URL with a host only, at most [maxBytes], one call of at most [CALL_TIMEOUT_SECONDS],
 * and decoded to at most [maxSide] pixels a side. Any failure means no artwork, never an error.
 */
class ArtworkLoader(
    client: OkHttpClient,
    private val maxBytes: Long = MAX_BYTES,
    private val maxSide: Int = MAX_SIDE,
) {
    private val client = client.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    /** The decoded artwork, or null. Blocks: call it off the main thread. */
    fun load(url: String): Bitmap? {
        val bytes = fetch(url) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxSide)
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val longest = maxOf(decoded.width, decoded.height)
        if (longest <= maxSide) return decoded
        val factor = maxSide.toFloat() / longest
        return decoded.scale((decoded.width * factor).toInt().coerceAtLeast(1), (decoded.height * factor).toInt().coerceAtLeast(1))
    }

    /** The image's bytes, or null for an unsafe URL, an HTTP error, a failure or a body over [maxBytes]. */
    fun fetch(url: String): ByteArray? = secureArtworkUrl(url)?.let(::download)

    /** [fetch] without the URL check, for tests against a plain-HTTP server. */
    internal fun download(url: String): ByteArray? {
        val request = runCatching { Request.Builder().url(url).header("Accept", "image/*").build() }.getOrNull()
            ?: return null
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body
                if (body.contentLength() > maxBytes) return null
                val buffer = Buffer()
                val source = body.source()
                while (source.read(buffer, READ_SIZE) != -1L) {
                    if (buffer.size > maxBytes) return null
                }
                buffer.readByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
        const val MAX_SIDE = 512
        const val CALL_TIMEOUT_SECONDS = 20L
        private const val READ_SIZE = 64L * 1024
    }
}

/** The largest power-of-two step that keeps both sides at least [maxSide] (or the image's own size). */
internal fun sampleSizeFor(width: Int, height: Int, maxSide: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= maxSide && height / (sample * 2) >= maxSide) sample *= 2
    return sample
}
