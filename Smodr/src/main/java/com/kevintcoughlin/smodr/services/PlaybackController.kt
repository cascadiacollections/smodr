package com.kevintcoughlin.smodr.services

import kotlin.math.abs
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
 * Audio focus as [PlaybackController] uses it; the service backs it with `AudioManager`.
 * Focus changes come back through [PlaybackController.onAudioFocusLost] and
 * [PlaybackController.onAudioFocusGained].
 */
interface AudioFocus {
    /**
     * @return whether playback may start now (a call or another app may refuse it). A refused
     * request must still be [abandon]ed: `AudioManager` registers the listener before it asks,
     * and keeps it (and the service it calls back into) after a refusal.
     */
    fun request(): Boolean
    fun abandon()

    /** For tests and callers that don't share audio with anything. */
    object AlwaysGranted : AudioFocus {
        override fun request() = true
        override fun abandon() = Unit
    }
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
 *
 * Playback only starts while it holds audio focus. A transient loss (a call, a navigation
 * prompt; ducking too, as spoken audio pauses rather than ducks) pauses and resumes on gain;
 * a permanent loss pauses for good. A pause or stop by the listener gives focus back.
 */
class PlaybackController<S : Any>(
    private val engine: PlayerEngine<S>,
    private val focus: AudioFocus = AudioFocus.AlwaysGranted,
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

    /** Where the stream last ended short of its duration; null when it hasn't. */
    private var earlyEndAt: Int? = null

    /** Whether audio focus is held now; false after any loss, even a transient one. */
    private var holdsFocus = false

    /** Whether a focus request is registered (granted and not yet abandoned). */
    private var focusRequested = false

    /** Whether a transient focus loss paused playback, so regaining focus resumes it. */
    private var resumeOnFocusGain = false

    /** The last position read from the player, kept so a retry after an error resumes there. */
    private var lastKnownPosition = 0

    /** Where to seek once the source is prepared again (after an error); 0 to start at the beginning. */
    private var resumeAt = 0

    /** States in which position, duration, seeking and start are valid. */
    private val hasMedia: Boolean
        get() = state == State.PREPARED || state == State.STARTED || state == State.PAUSED || state == State.COMPLETED

    val isPlaying: Boolean
        get() = state == State.STARTED

    /**
     * Play was asked for and the source is still loading. The service is in the foreground
     * meanwhile: Android 17 refuses audio focus to a background app, and focus is asked for
     * once loading finishes, by when the listener may have left the app or locked the phone.
     */
    val isStarting: Boolean
        get() = state == State.PREPARING && playWhenReady

    /** Paused by a transient focus loss (a call, say) and resumes when focus comes back. */
    val isWaitingForFocus: Boolean
        // A queued gain can still retry after refusal, but the service has no active request to wait for.
        get() = resumeOnFocusGain && focusRequested

    /** Whether an episode is loaded, loading or can be retried, so there is something to resume. */
    val hasEpisode: Boolean
        get() = source != null && state != State.RELEASED

    /** The length in milliseconds; -1 while unknown (streams, some VBR files), 0 with nothing loaded. */
    val duration: Int
        get() = if (hasMedia) engine.duration else 0

    /** The position in milliseconds; while a retry is pending, where it will resume. */
    val currentPosition: Int
        get() = if (hasMedia) engine.currentPosition.also { lastKnownPosition = it } else resumeAt

    /**
     * The position worth saving for the episode, in milliseconds: where it is, or where a
     * pending load will start. Null when there is nothing to save: nothing loaded, stopped
     * (a stopped player can't be asked), completed, or a fresh load from the beginning.
     */
    val savablePosition: Int?
        get() = when (state) {
            State.PREPARED, State.STARTED, State.PAUSED -> currentPosition
            State.PREPARING, State.IDLE -> resumeAt.takeIf { source != null && it > 0 }
            State.STOPPED, State.COMPLETED, State.RELEASED -> null
        }

    /** Loads [newSource] and plays it once prepared, from [startAt] milliseconds. */
    fun play(newSource: S, startAt: Int = 0) {
        if (state == State.RELEASED) return
        val wasPlaying = isPlaying
        val wasStarting = isStarting
        val wasWaitingForFocus = isWaitingForFocus
        source = newSource
        lastKnownPosition = startAt.coerceAtLeast(0)
        resumeAt = startAt.coerceAtLeast(0)
        earlyEndAt = null
        resumeOnFocusGain = false
        engine.reset()
        state = State.IDLE
        if (wasPlaying) listener?.onStopPlayback()
        prepare(newSource)
        if ((wasStarting || wasWaitingForFocus) && !isStarting) listener?.onStopPlayback()
    }

    fun resume() {
        when (state) {
            State.PREPARED, State.PAUSED, State.COMPLETED -> start()
            State.PREPARING -> playWhenReady = true
            // prepareAsync is valid in Stopped, so a stopped episode can play again.
            State.STOPPED -> {
                lastKnownPosition = 0
                playWhenReady = true
                engine.prepareAsync()
                state = State.PREPARING
            }
            // After an error (or before anything was loaded): retry the last source.
            State.IDLE -> source?.let { prepare(it) }
            State.STARTED, State.RELEASED -> Unit
        }
    }

    /** A pause by the listener (or headphones unplugged): playback stays paused and focus goes back. */
    fun pause() {
        val wasWaitingForFocus = isWaitingForFocus
        resumeOnFocusGain = false
        val notified = pausePlayback()
        abandonFocus()
        if (wasWaitingForFocus && !notified) listener?.onStopPlayback()
    }

    private fun pausePlayback(): Boolean = when (state) {
        State.STARTED -> {
            engine.pause()
            lastKnownPosition = engine.currentPosition
            state = State.PAUSED
            listener?.onStopPlayback()
            true
        }
        State.PREPARING -> {
            val wasStarting = playWhenReady
            playWhenReady = false
            if (wasStarting) {
                listener?.onStopPlayback()
                true
            } else {
                false
            }
        }
        else -> false
    }

    fun stop() {
        if (state == State.RELEASED) return
        resumeOnFocusGain = false
        abandonFocus()
        resumeAt = 0
        lastKnownPosition = 0
        earlyEndAt = null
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

    // Audio focus callbacks

    /**
     * Another app or a call took audio focus. A [transient] loss pauses and resumes once
     * focus comes back; a permanent one pauses for good.
     */
    fun onAudioFocusLost(transient: Boolean) {
        if (state == State.RELEASED) return
        holdsFocus = false
        val active = state == State.STARTED || state == State.PREPARING && playWhenReady
        if (transient) {
            resumeOnFocusGain = resumeOnFocusGain || active
            pausePlayback()
        } else {
            pause()
        }
    }

    fun onAudioFocusGained() {
        if (state == State.RELEASED) return
        holdsFocus = focusRequested
        if (resumeOnFocusGain) {
            resumeOnFocusGain = false
            resume()
        }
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
        val length = engine.duration
        val position = engine.currentPosition
        if (length > 0 && position < length - END_TOLERANCE_MS) {
            // MediaPlayer reports a download cut off by a lost connection as completion: the
            // episode was marked finished and play started it over. Keep the position instead,
            // unless it ends at the same spot again (a VBR file whose duration was overestimated).
            val previous = earlyEndAt
            earlyEndAt = position
            if (previous == null || abs(position - previous) > END_TOLERANCE_MS) {
                log("Playback ended early at $position of $length ms; keeping the position", null)
                endEarly(position)
                return
            }
        }
        earlyEndAt = null
        state = State.COMPLETED
        abandonFocus()
        listener?.onCompletion()
    }

    /** Resets after a stream ended early, so the next play retries it from [position]. */
    private fun endEarly(position: Int) {
        resumeAt = position
        lastKnownPosition = position
        engine.reset()
        state = State.IDLE
        playWhenReady = false
        resumeOnFocusGain = false
        abandonFocus()
        listener?.onStopPlayback()
    }

    /** Always handles the error, so MediaPlayer doesn't also call onCompletion. */
    fun onError(what: Int, extra: Int): Boolean {
        if (state == State.RELEASED) return true
        log("Playback error what=$what extra=$extra in $state", null)
        val wasActive = state == State.STARTED || (state == State.PREPARING && playWhenReady) || isWaitingForFocus
        // The player can't be asked for its position in the Error state; use the last one read.
        if (state == State.PREPARED || state == State.STARTED || state == State.PAUSED) resumeAt = lastKnownPosition
        engine.reset()
        state = State.IDLE
        playWhenReady = false
        resumeOnFocusGain = false
        abandonFocus()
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
            resumeOnFocusGain = false
            abandonFocus()
        }
    }

    private fun abandonFocus() {
        holdsFocus = false
        // A request stays registered through a transient loss, so it is given back then too.
        if (focusRequested) {
            focusRequested = false
            focus.abandon()
        }
    }

    private fun moveTo(milliseconds: Int) {
        engine.seekTo(milliseconds)
        lastKnownPosition = milliseconds
    }

    private fun start() {
        if (!holdsFocus) {
            if (!focus.request()) {
                val wasWaiting = state == State.PREPARING || playWhenReady || isWaitingForFocus
                // A call is in progress, say. Stay paused rather than play over it. The refused
                // request is given back too: AudioManager kept its listener, which held the
                // whole service after it was destroyed (LeakCanary, Pixel 10).
                focusRequested = false
                focus.abandon()
                log("Audio focus refused; not starting", null)
                playWhenReady = false
                if (wasWaiting) listener?.onStopPlayback()
                return
            }
            holdsFocus = true
            focusRequested = true
        }
        resumeOnFocusGain = false
        if (state == State.COMPLETED) lastKnownPosition = 0
        engine.start()
        state = State.STARTED
        listener?.onStartPlayback()
    }

    private companion object {
        /** How far before the reported duration an end still counts as the real end. */
        const val END_TOLERANCE_MS = 5_000
    }
}
