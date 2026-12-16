package com.kevintcoughlin.smodr

import android.app.Application
import android.content.Context
import android.util.Xml
import com.kevintcoughlin.smodr.feed.FeedCache
import com.kevintcoughlin.smodr.feed.FeedFetcher
import com.kevintcoughlin.smodr.feed.FeedRepository
import com.kevintcoughlin.smodr.network.NetworkRepository
import com.kevintcoughlin.smodr.network.RetrofitClient
import com.kevintcoughlin.smodr.services.PlaybackPositions
import com.kevintcoughlin.smodr.services.SharedPreferencesStore
import java.io.File

/**
 * Manual dependency injection container for Smodr.
 *
 * Holds the single instances of shared components so that Activities,
 * Fragments, and Services can obtain them from `(application as SmodrApplication).container`
 * rather than constructing their own copies.
 */
class AppContainer(private val app: Application) {
    @Suppress("unused")
    val networkRepository: NetworkRepository = NetworkRepository(RetrofitClient.apiService)

    val feedRepository: FeedRepository by lazy {
        val fetcher = FeedFetcher(FeedFetcher.boundedClient(RetrofitClient.okHttpClient), FeedFetcher.FEED_URL)
        FeedRepository(
            fetch = fetcher::fetch,
            // Not backed up: it is re-fetched on the next start anyway.
            cache = FeedCache(File(app.noBackupFilesDir, "feed.xml")),
            newParser = { Xml.newPullParser() },
            log = { message, throwable -> AppLogger.warn(TAG, "$message: $throwable") },
        )
    }

    val playbackPositions: PlaybackPositions by lazy {
        PlaybackPositions(
            SharedPreferencesStore(app.getSharedPreferences(PlaybackPositions.PREFERENCES_NAME, Context.MODE_PRIVATE)),
        )
    }

    private companion object {
        const val TAG = "AppContainer"
    }
}
