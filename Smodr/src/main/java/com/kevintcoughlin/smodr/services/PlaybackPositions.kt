package com.kevintcoughlin.smodr.services

import android.content.SharedPreferences
import androidx.core.content.edit

/** The few string-map operations [PlaybackPositions] needs, so it can be tested on the JVM. */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(keys: Collection<String>)
    fun keys(): Set<String>
}

/** [KeyValueStore] over [SharedPreferences]; writes are applied in the background. */
class SharedPreferencesStore(private val preferences: SharedPreferences) : KeyValueStore {
    override fun get(key: String): String? = preferences.getString(key, null)
    override fun put(key: String, value: String) = preferences.edit { putString(key, value) }
    override fun remove(keys: Collection<String>) = preferences.edit { keys.forEach { remove(it) } }
    override fun keys(): Set<String> = preferences.all.keys
}

/**
 * Where each episode was left, by episode key (see [com.kevintcoughlin.smodr.feed.EpisodeKeys]),
 * so playback resumes there after the app or the phone restarts.
 *
 * - A position in the first second, or within [FINISHED_MARGIN_MS] of a known end, is not kept:
 *   the episode starts from the beginning next time.
 * - At most [maxEntries] episodes are remembered; the least recently saved go first.
 */
class PlaybackPositions(
    private val store: KeyValueStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private class Entry(val position: Int, val duration: Int, val savedAt: Long)

    /** Where to start [key], in milliseconds; 0 for the beginning. */
    fun resumePosition(key: String): Int {
        if (key.isEmpty()) return 0
        val entry = decode(store.get(PREFIX + key)) ?: return 0
        return if (isFinished(entry.position, entry.duration)) 0 else entry.position
    }

    /** Remembers that [key] is at [positionMs] of [durationMs] (0 or less when unknown). */
    fun save(key: String, positionMs: Int, durationMs: Int) {
        if (key.isEmpty()) return
        val storeKey = PREFIX + key
        if (positionMs < MIN_POSITION_MS || isFinished(positionMs, durationMs)) {
            store.remove(listOf(storeKey))
            return
        }
        val isNew = store.get(storeKey) == null
        store.put(storeKey, "$positionMs,${durationMs.coerceAtLeast(0)},${now()}")
        if (isNew) prune()
    }

    /** Forgets [key], for an episode played to the end. */
    fun clear(key: String) {
        if (key.isNotEmpty()) store.remove(listOf(PREFIX + key))
    }

    private fun isFinished(position: Int, duration: Int) = duration > 0 && position >= duration - FINISHED_MARGIN_MS

    private fun prune() {
        val keys = store.keys().filter { it.startsWith(PREFIX) }
        if (keys.size <= maxEntries) return
        val oldest = keys
            .sortedBy { decode(store.get(it))?.savedAt ?: Long.MIN_VALUE }
            .take(keys.size - maxEntries)
        store.remove(oldest)
    }

    private fun decode(value: String?): Entry? {
        val parts = value?.split(',') ?: return null
        if (parts.size != 3) return null
        val position = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val duration = parts[1].toIntOrNull() ?: return null
        val savedAt = parts[2].toLongOrNull() ?: return null
        return Entry(position, duration, savedAt)
    }

    companion object {
        const val PREFERENCES_NAME = "playback_positions"
        const val MAX_ENTRIES = 500
        const val MIN_POSITION_MS = 1_000
        const val FINISHED_MARGIN_MS = 5_000
        private const val PREFIX = "position:"
    }
}
