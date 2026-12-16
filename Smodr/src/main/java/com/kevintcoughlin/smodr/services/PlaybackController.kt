package com.kevintcoughlin.smodr.services

import kotlin.math.min

/**
 * The [android.media.MediaPlayer] calls [PlaybackController] makes, so the state
 * machine can be tested on the JVM.
 *
 * @param S The media source type (a `Uri` in the app).
 */
interface PlayerEngine<S> {
    /** @throws Exception when the source can't be opened, as `MediaPlayer.setDataSource` does. */
    fun setDataSource(source: S)
    fun prepareAsync()
    fun start()
    fun pause()
    fun stop()
    fun reset()
    fun release()
    fun seekTo(milliseconds: Int)
    val currentPosition: Int
    val duration: Int
}

/**
 * Drives a [PlayerEngine] through MediaPlayer's state machine and only makes calls
 * that are valid in the current state.
 *
 * An invalid MediaPlayer call does not throw: the player moves to its Error state and
 * posts `onError(-38)`. The service used to answer every error with `stop()`, which is
 * itself invalid in the Error state, so one failed load posted errors forever (seen on a
 * Pixel 10: 50 `onError` callbacks in under a second before the probe gave up). Here an
 * error resets the player, and the next play retries the same source from the last
 * known position.
 */
class PlaybackController<S : Any>(
    private val engine: PlayerEngine<S>,
    private val log: (message: String, throwable: Throwable?) -> Unit = { _, _ -> },
) {
    /** The player's state, as far as this controller has moved it. */
    enum class State { IDLE, PREPARING, PREPARED, STARTED, PAUSED, COMPLETED, STOPPED, RELEASED }

    var state: State = State.IDLE
        private set

    var listener: MediaService.IPlaybackListener? = null

    private var source: S? = null

    /** Whether to start once preparation finishes; a pause while preparing clears it. */
    private var playWhenReady = false

    /** The last position read from the player, kept so a retry after an error resumes there. */
    private var lastKnownPosition = 0

    /** Where to seek once the source is prepared again (after an error); 0 to start at the beginning. */
    private var resumeAt = 0

    /** States in which position, duration, seeking and start are valid. */
    private val hasMedia: Boolean
        get() = state == State.PREPARED || state == State.STARTED || state == State.PAUSED || state == State.COMPLETED

    val isPlaying: Boolean
        get() = state == State.STARTED

    /** The length in milliseconds; -1 while unknown (streams, some VBR files), 0 with nothing loaded. */
    val duration: Int
        get() = if (hasMedia) engine.duration else 0

    val currentPosition: Int
        get() = if (hasMedia) engine.currentPosition.also { lastKnownPosition = it } else 0

    /** Loads [newSource] and plays it once prepared. */
    fun play(newSource: S) {
        if (state == State.RELEASED) return
        val wasPlaying = isPlaying
        source = newSource
        lastKnownPosition = 0
        resumeAt = 0
        engine.reset()
        state = State.IDLE
        if (wasPlaying) listener?.onStopPlayback()
        prepare(newSource)
    }

    fun resume() {
        when (state) {
            State.PREPARED, State.PAUSED, State.COMPLETED -> start()
            State.PREPARING -> playWhenReady = true
            // prepareAsync is valid in Stopped, so a stopped episode can play again.
            State.STOPPED -> {
                playWhenReady = true
                engine.prepareAsync()
                state = State.PREPARING
            }
            // After an error (or before anything was loaded): retry the last source.
            State.IDLE -> source?.let { prepare(it) }
            State.STARTED, State.RELEASED -> Unit
        }
    }

    fun pause() {
        when (state) {
            State.STARTED -> {
                engine.pause()
                lastKnownPosition = engine.currentPosition
                state = State.PAUSED
                listener?.onStopPlayback()
            }
            State.PREPARING -> {
                playWhenReady = false
                listener?.onStopPlayback()
            }
            else -> Unit
        }
    }

    fun stop() {
        when (state) {
            State.PREPARED, State.STARTED, State.PAUSED, State.COMPLETED -> {
                engine.stop()
                state = State.STOPPED
                listener?.onStopPlayback()
            }
            // stop() is not valid while preparing; reset cancels the preparation.
            State.PREPARING -> {
                engine.reset()
                state = State.IDLE
                playWhenReady = false
                listener?.onStopPlayback()
            }
            State.IDLE, State.STOPPED, State.RELEASED -> Unit
        }
    }

    fun seekTo(milliseconds: Int) {
        if (hasMedia) moveTo(milliseconds.coerceAtLeast(0))
    }

    fun forward() {
        if (!hasMedia) return
        // duration is -1 while unknown (streams, some VBR files): seeking to it
        // restarted the episode.
        val target = engine.currentPosition + MediaService.SEEK_INTERVAL
        val length = engine.duration
        moveTo(if (length > 0) min(target, length) else target)
    }

    fun rewind() {
        if (!hasMedia) return
        moveTo((engine.currentPosition - MediaService.SEEK_INTERVAL).coerceAtLeast(0))
    }

    fun release() {
        if (state == State.RELEASED) return
        stop()
        engine.release()
        state = State.RELEASED
        listener = null
    }

    // MediaPlayer callbacks

    fun onPrepared() {
        if (state != State.PREPARING) return
        state = State.PREPARED
        if (resumeAt > 0) {
            engine.seekTo(resumeAt)
            lastKnownPosition = resumeAt
            resumeAt = 0
        }
        if (playWhenReady) start()
    }

    fun onCompletion() {
        if (state != State.STARTED) return
        state = State.COMPLETED
        listener?.onCompletion()
    }

    /** Always handles the error, so MediaPlayer doesn't also call onCompletion. */
    fun onError(what: Int, extra: Int): Boolean {
        if (state == State.RELEASED) return true
        log("Playback error what=$what extra=$extra in $state", null)
        val wasActive = state == State.STARTED || state == State.PREPARING && playWhenReady
        // The player can't be asked for its position in the Error state; use the last one read.
        if (state == State.STARTED || state == State.PAUSED) resumeAt = lastKnownPosition
        engine.reset()
        state = State.IDLE
        playWhenReady = false
        if (wasActive) listener?.onStopPlayback()
        return true
    }

    private fun prepare(newSource: S) {
        try {
            engine.setDataSource(newSource)
            engine.prepareAsync()
            state = State.PREPARING
            playWhenReady = true
        } catch (e: Exception) {
            log("Error starting playback: ${e.message}", e)
            engine.reset()
            state = State.IDLE
            playWhenReady = false
        }
    }

    private fun moveTo(milliseconds: Int) {
        engine.seekTo(milliseconds)
        lastKnownPosition = milliseconds
    }

    private fun start() {
        engine.start()
        state = State.STARTED
        listener?.onStartPlayback()
    }
}
