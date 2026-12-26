package com.kevintcoughlin.smodr.services

import com.kevintcoughlin.smodr.services.PlaybackController.State
import java.io.IOException
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A MediaPlayer stand-in that follows the platform's state diagram. As on a real player
 * (checked on a Pixel 10, Android 17), a call in the wrong state doesn't throw: it moves the
 * player to Error and posts `onError(-38, 0)`. Posted callbacks run when [drain] is called,
 * and `reset()`/`release()` drop them, as MediaPlayer's event handler does.
 */
private class StrictPlayer : PlayerEngine<String> {
    enum class S { IDLE, INITIALIZED, PREPARING, PREPARED, STARTED, PAUSED, STOPPED, COMPLETED, ERROR, END }

    var state = S.IDLE
    var position = 0
    var length = 600_000
    val violations = mutableListOf<String>()

    /**
     * Calls made after the player failed but before its onError was delivered. The app
     * can't know about those yet; the reset in onError must still settle the player.
     */
    val racedCalls = mutableListOf<String>()
    val sources = mutableListOf<String>()
    var failSetDataSource = false

    /** Runs before each valid start(), to check what holds when the player starts. */
    var beforeStart: () -> Unit = {}
    lateinit var controller: PlaybackController<String>
    private val posted = ArrayDeque<() -> Unit>()

    private fun invalid(call: String) {
        if (state == S.ERROR && posted.isNotEmpty()) {
            racedCalls += call
            posted += { controller.onError(-38, 0) }
            return
        }
        violations += "$call in $state"
        if (state != S.END) {
            state = S.ERROR
            posted += { controller.onError(-38, 0) }
        }
    }

    private fun require(call: String, vararg valid: S, then: () -> Unit) {
        if (state in valid) then() else invalid(call)
    }

    override fun setDataSource(source: String) {
        if (state != S.IDLE) throw IllegalStateException("setDataSource in $state")
        if (failSetDataSource) throw IOException("unreadable $source")
        sources += source
        state = S.INITIALIZED
    }

    override fun prepareAsync() = require("prepareAsync", S.INITIALIZED, S.STOPPED) { state = S.PREPARING }

    override fun start() =
        require("start", S.PREPARED, S.STARTED, S.PAUSED, S.COMPLETED) {
            beforeStart()
            if (state == S.COMPLETED) position = 0
            state = S.STARTED
        }

    // Valid but a no-op in PlaybackCompleted (mediaplayer.cpp returns NO_ERROR there).
    override fun pause() =
        require("pause", S.STARTED, S.PAUSED, S.COMPLETED) { if (state != S.COMPLETED) state = S.PAUSED }

    override fun stop() =
        require("stop", S.PREPARED, S.STARTED, S.STOPPED, S.PAUSED, S.COMPLETED) { state = S.STOPPED }

    override fun reset() {
        if (state == S.END) return invalid("reset")
        posted.clear()
        position = 0
        state = S.IDLE
    }

    override fun release() {
        posted.clear()
        state = S.END
    }

    override fun seekTo(milliseconds: Int) =
        require("seekTo", S.PREPARED, S.STARTED, S.PAUSED, S.COMPLETED) {
            position = if (length > 0) milliseconds.coerceIn(0, length) else milliseconds
        }

    override val currentPosition: Int
        get() {
            val valid = setOf(S.IDLE, S.INITIALIZED, S.PREPARED, S.STARTED, S.PAUSED, S.STOPPED, S.COMPLETED)
            if (state !in valid) invalid("getCurrentPosition")
            return position
        }

    override val duration: Int
        get() {
            val valid = setOf(S.PREPARED, S.STARTED, S.PAUSED, S.STOPPED, S.COMPLETED)
            if (state !in valid) {
                invalid("getDuration")
                return 0
            }
            return length
        }

    // Things the media framework does on its own.

    fun finishPreparing(): Boolean {
        if (state != S.PREPARING) return false
        state = S.PREPARED
        posted += { controller.onPrepared() }
        return true
    }

    fun play(ms: Int) {
        if (state == S.STARTED) position += ms
    }

    /** The episode plays to its end: a real player then reports the position as the duration. */
    fun reachEnd(): Boolean {
        if (state != S.STARTED) return false
        if (length > 0) position = length
        state = S.COMPLETED
        posted += { controller.onCompletion() }
        return true
    }

    /**
     * The connection drops mid-episode: once the buffered audio runs out, MediaPlayer reports
     * completion at that point (seen on a Pixel 10, Android 17, with a local server stopped
     * 51 s into a 600 s file).
     */
    fun cutOff(): Boolean {
        if (state != S.STARTED) return false
        state = S.COMPLETED
        posted += { controller.onCompletion() }
        return true
    }

    val pending: Int get() = posted.size

    /**
     * A network or decoder failure. Only once earlier callbacks have been delivered
     * (see the race test for the other order).
     */
    fun fail(): Boolean {
        if (posted.isNotEmpty()) return false
        return failNow()
    }

    fun failNow(): Boolean {
        if (state !in setOf(S.PREPARING, S.PREPARED, S.STARTED, S.PAUSED, S.COMPLETED)) return false
        state = S.ERROR
        posted += { controller.onError(1, -1004) }
        return true
    }

    /** Runs posted callbacks; returns how many ran. Fails if callbacks keep posting more. */
    fun drain(limit: Int = 100): Int {
        var ran = 0
        while (posted.isNotEmpty()) {
            check(ran < limit) { "callback loop: $ran callbacks, violations=$violations" }
            posted.removeFirst().invoke()
            ran++
        }
        return ran
    }
}

private class RecordingListener : MediaService.IPlaybackListener {
    val events = mutableListOf<String>()
    override fun onStartPlayback() { events += "start" }
    override fun onStopPlayback() { events += "stop" }
    override fun onCompletion() { events += "complete" }
}

/**
 * Audio focus as `AudioManager` hands it out: a granted request stays registered until it is
 * abandoned, and only a registered request hears about losses and gains. Like AudioManager,
 * it keeps the listener of every request, granted or refused, until that is abandoned
 * ([listenerHeld]).
 */
private class FakeFocus : AudioFocus {
    var grant = true
    var registered = false
    var listenerHeld = false
    var lost = false
    var requests = 0
    var abandons = 0
    lateinit var controller: PlaybackController<String>

    override fun request(): Boolean {
        requests++
        listenerHeld = true
        if (!grant) return false
        registered = true
        lost = false
        return true
    }

    override fun abandon() {
        abandons++
        listenerHeld = false
        registered = false
        lost = false
    }

    fun lose(transient: Boolean) {
        check(registered) { "only a registered request loses focus" }
        lost = true
        if (!transient) registered = false
        controller.onAudioFocusLost(transient)
    }

    fun gain() {
        check(registered && lost) { "only a registered request that lost focus regains it" }
        lost = false
        controller.onAudioFocusGained()
    }
}

class PlaybackControllerTest {

    private val player = StrictPlayer()
    private val logged = mutableListOf<String>()
    private val listener = RecordingListener()
    private val controller = PlaybackController(player) { message, _ -> logged += message }.also {
        player.controller = it
        it.listener = listener
    }

    private fun playToStarted(source: String = "https://example.com/a.mp3") {
        controller.play(source)
        player.finishPreparing()
        player.drain()
    }

    private fun assertNoViolations() = assertEquals(emptyList<String>(), player.violations)

    @Test
    fun `a failed load is reported once and the player is reset`() {
        playToStarted()
        assertTrue(player.fail())
        val callbacks = player.drain()

        assertEquals(1, callbacks)
        assertEquals(State.IDLE, controller.state)
        assertEquals(StrictPlayer.S.IDLE, player.state)
        assertEquals(listOf("start", "stop"), listener.events)
        assertEquals(1, logged.size)
        assertNoViolations()
    }

    @Test
    fun `an error queued behind onPrepared settles idle without looping`() {
        controller.play("https://example.com/a.mp3")
        player.finishPreparing()
        assertTrue(player.failNow())
        // onPrepared runs against a player that already failed; its start() posts one more
        // error, which the reset for the real error drops.
        assertTrue(player.drain() <= 3)
        assertEquals(State.IDLE, controller.state)
        assertEquals(StrictPlayer.S.IDLE, player.state)
        assertEquals(listOf("start", "stop"), listener.events)
    }

    @Test
    fun `an error while preparing is reported once`() {
        controller.play("https://example.com/a.mp3")
        player.fail()
        assertEquals(1, player.drain())
        assertEquals(State.IDLE, controller.state)
        assertEquals(listOf("stop"), listener.events)
        assertNoViolations()
    }

    @Test
    fun `play after an error retries the same episode from where it was`() {
        playToStarted()
        player.play(95_000)
        assertEquals(95_000, controller.currentPosition)
        player.fail()
        player.drain()

        controller.resume()
        assertEquals(listOf("https://example.com/a.mp3", "https://example.com/a.mp3"), player.sources)
        player.finishPreparing()
        player.drain()

        assertEquals(State.STARTED, controller.state)
        assertEquals(95_000, player.position)
        assertNoViolations()
    }

    @Test
    fun `a new episode after an error starts at the beginning`() {
        playToStarted()
        player.play(95_000)
        controller.currentPosition
        player.fail()
        player.drain()

        playToStarted("https://example.com/b.mp3")
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `resume after stop prepares again and plays`() {
        playToStarted()
        controller.stop()
        assertEquals(State.STOPPED, controller.state)

        controller.resume()
        assertEquals(StrictPlayer.S.PREPARING, player.state)
        player.finishPreparing()
        player.drain()

        assertEquals(State.STARTED, controller.state)
        assertEquals(listOf("start", "stop", "start"), listener.events)
        assertNoViolations()
    }

    @Test
    fun `pause while preparing holds playback until resumed`() {
        controller.play("https://example.com/a.mp3")
        controller.pause()
        player.finishPreparing()
        player.drain()

        assertEquals(State.PREPARED, controller.state)
        assertFalse(controller.isPlaying)

        controller.resume()
        assertTrue(controller.isPlaying)
        assertEquals(StrictPlayer.S.STARTED, player.state)
        assertNoViolations()
    }

    @Test
    fun `resume while preparing just plays when ready`() {
        controller.play("https://example.com/a.mp3")
        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(StrictPlayer.S.STARTED, player.state)
        assertNoViolations()
    }

    @Test
    fun `stop while preparing cancels the load`() {
        controller.play("https://example.com/a.mp3")
        controller.stop()
        assertEquals(State.IDLE, controller.state)
        assertFalse(player.finishPreparing())
        assertNoViolations()
    }

    @Test
    fun `controls before anything is loaded make no player calls`() {
        controller.pause()
        controller.stop()
        controller.seekTo(10_000)
        controller.forward()
        controller.rewind()
        controller.resume()
        assertEquals(0, controller.duration)
        assertEquals(0, controller.currentPosition)
        assertFalse(controller.isPlaying)
        assertEquals(0, player.drain())
        assertEquals(StrictPlayer.S.IDLE, player.state)
        assertEquals(emptyList<String>(), listener.events)
        assertNoViolations()
    }

    @Test
    fun `controls while preparing make no invalid calls`() {
        controller.play("https://example.com/a.mp3")
        controller.seekTo(10_000)
        controller.forward()
        controller.rewind()
        assertEquals(0, controller.duration)
        assertEquals(0, controller.currentPosition)
        assertEquals(0, player.drain())
        assertNoViolations()
    }

    @Test
    fun `forward clamps to a known duration and keeps going on an unknown one`() {
        playToStarted()
        player.length = 40_000
        player.position = 20_000
        controller.forward()
        assertEquals(40_000, player.position)

        player.length = -1
        player.position = 20_000
        controller.forward()
        assertEquals(50_000, player.position)
        assertNoViolations()
    }

    @Test
    fun `rewind and seek never go below zero`() {
        playToStarted()
        player.position = 10_000
        controller.rewind()
        assertEquals(0, player.position)
        controller.seekTo(-5)
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `completion then play starts the episode again`() {
        playToStarted()
        player.reachEnd()
        player.drain()
        assertEquals(State.COMPLETED, controller.state)
        assertEquals(listOf("start", "complete"), listener.events)
        controller.resume()
        assertTrue(controller.isPlaying)
        assertNoViolations()
    }

    @Test
    fun `a stream cut off mid-episode keeps its place instead of completing`() {
        playToStarted()
        player.play(95_000)
        assertTrue(player.cutOff())
        player.drain()

        assertEquals(State.IDLE, controller.state)
        assertEquals("not reported as finished", listOf("start", "stop"), listener.events)
        assertTrue(controller.hasEpisode)
        assertEquals("the media session and the UI show where play resumes", 95_000, controller.currentPosition)

        controller.resume()
        assertEquals(listOf("https://example.com/a.mp3", "https://example.com/a.mp3"), player.sources)
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(95_000, player.position)
        assertNoViolations()
    }

    @Test
    fun `an early end at the same spot twice is the real end`() {
        // A VBR file without a seek table: MediaPlayer overestimates the duration, so the real
        // end comes before it. Retrying ends there again; then it is finished.
        playToStarted()
        player.play(95_000)
        player.cutOff()
        player.drain()
        controller.resume()
        player.finishPreparing()
        player.drain()
        player.play(1_000)
        player.cutOff()
        player.drain()

        assertEquals(State.COMPLETED, controller.state)
        assertEquals(listOf("start", "stop", "start", "complete"), listener.events)
        assertNoViolations()
    }

    @Test
    fun `an end within the tolerance of the duration completes`() {
        playToStarted()
        player.play(598_000)
        player.cutOff()
        player.drain()
        assertEquals(State.COMPLETED, controller.state)
        assertEquals(listOf("start", "complete"), listener.events)
    }

    @Test
    fun `an unreadable source is logged and leaves the player idle`() {
        player.failSetDataSource = true
        controller.play("https://example.com/missing.mp3")
        assertEquals(State.IDLE, controller.state)
        assertEquals(1, logged.size)
        assertFalse(player.finishPreparing())
        assertNoViolations()
    }

    @Test
    fun `switching episodes while playing reports a stop and loads the new one`() {
        playToStarted("https://example.com/a.mp3")
        controller.play("https://example.com/b.mp3")
        assertEquals(listOf("start", "stop"), listener.events)
        assertEquals(StrictPlayer.S.PREPARING, player.state)
        player.finishPreparing()
        player.drain()
        assertEquals(listOf("https://example.com/a.mp3", "https://example.com/b.mp3"), player.sources)
        assertNoViolations()
    }

    @Test
    fun `release ends the player and ignores late calls`() {
        playToStarted()
        controller.release()
        assertEquals(StrictPlayer.S.END, player.state)
        assertEquals(State.RELEASED, controller.state)
        controller.resume()
        controller.play("https://example.com/b.mp3")
        controller.seekTo(1)
        assertEquals(true, controller.onError(1, 0))
        controller.release()
        assertEquals(StrictPlayer.S.END, player.state)
        assertNoViolations()
    }

    private val focus = FakeFocus()
    private val focusedPlayer = StrictPlayer()
    private val focusedListener = RecordingListener()
    private val focused = PlaybackController(focusedPlayer, focus).also {
        focusedPlayer.controller = it
        focus.controller = it
        it.listener = focusedListener
    }

    private fun focusedToStarted() {
        focused.play("https://example.com/a.mp3")
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
    }

    @Test
    fun `playback starts only once audio focus is granted`() {
        focus.grant = false
        focusedToStarted()
        assertEquals(1, focus.requests)
        assertEquals(StrictPlayer.S.PREPARED, focusedPlayer.state)
        assertFalse(focused.isPlaying)
        assertEquals(listOf("stop"), focusedListener.events)

        focus.grant = true
        focused.resume()
        assertTrue(focused.isPlaying)
        assertTrue(focus.registered)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `a refused focus request is given back so AudioManager lets go of the listener`() {
        // Android 17 refuses focus to a background app; AudioManager still kept the listener,
        // and with it the destroyed service (LeakCanary on a Pixel 10).
        focus.grant = false
        focusedToStarted()
        assertFalse(focused.isPlaying)
        assertFalse("no listener left registered", focus.listenerHeld)

        focused.resume()
        assertEquals(2, focus.requests)
        assertFalse(focus.listenerHeld)

        focus.grant = true
        focused.resume()
        assertTrue(focused.isPlaying)
        assertTrue(focus.listenerHeld)
        focused.release()
        assertFalse(focus.listenerHeld)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `starting covers loading to play, not a paused load, playback or a failure`() {
        assertFalse(focused.isStarting)
        focused.play("https://example.com/a.mp3")
        assertTrue("loading to play", focused.isStarting)
        focused.pause()
        assertFalse("paused while loading", focused.isStarting)
        focused.resume()
        assertTrue(focused.isStarting)
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertTrue(focused.isPlaying)
        assertFalse(focused.isStarting)

        focused.stop()
        focused.resume()
        assertTrue("a stopped episode loads again before it plays", focused.isStarting)
        assertTrue(focusedPlayer.failNow())
        focusedPlayer.drain()
        assertFalse("a failed load is not starting", focused.isStarting)
        focused.resume()
        assertTrue("a retry is", focused.isStarting)
        focus.grant = false
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertFalse("refused focus ends the start", focused.isStarting)
        assertFalse(focused.isPlaying)
    }

    @Test
    fun `a call pauses playback and it resumes when the call ends`() {
        focusedToStarted()
        focusedPlayer.play(42_000)
        focus.lose(transient = true)
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
        assertTrue("the request stays registered to hear the gain", focus.registered)
        assertTrue("the service stays in the foreground meanwhile", focused.isWaitingForFocus)

        focus.gain()
        assertFalse(focused.isWaitingForFocus)
        assertEquals(StrictPlayer.S.STARTED, focusedPlayer.state)
        assertEquals(42_000, focusedPlayer.position)
        assertEquals(listOf("start", "stop", "start"), focusedListener.events)
        assertEquals(1, focus.requests)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `pressing play during a call asks for focus again instead of playing over it`() {
        focusedToStarted()
        focus.lose(transient = true)
        focus.grant = false
        focused.resume()
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
        assertEquals(2, focus.requests)
    }

    @Test
    fun `a stray focus gain after a refused resume does not start without focus`() {
        focusedToStarted()
        focus.lose(transient = true)
        focus.grant = false
        focused.resume()
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
        assertFalse(focus.registered)
        assertFalse(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop", "stop"), focusedListener.events)

        // Focus was refused and abandoned; a queued gain callback must ask again
        // rather than treating the abandoned request as still registered.
        focused.onAudioFocusGained()
        assertFalse("started playing without holding audio focus", focused.isPlaying)
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
        assertEquals(3, focus.requests)
        assertEquals(2, focus.abandons)
    }

    @Test
    fun `a pause during a call is kept when the call ends`() {
        focusedToStarted()
        focus.lose(transient = true)
        focused.pause()
        assertFalse(focus.registered)
        assertFalse(focused.isWaitingForFocus)
        assertEquals(1, focus.abandons)
        // The system no longer calls back once abandoned; a stray gain must not resume either.
        focused.onAudioFocusGained()
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
    }

    @Test
    fun `another app taking focus for good pauses and gives focus back`() {
        focusedToStarted()
        focus.lose(transient = false)
        assertEquals(StrictPlayer.S.PAUSED, focusedPlayer.state)
        assertEquals(1, focus.abandons)
        focused.onAudioFocusGained()
        assertFalse(focused.isPlaying)

        focused.resume()
        assertTrue(focused.isPlaying)
        assertEquals(2, focus.requests)
    }

    @Test
    fun `a transient loss while preparing holds the start until focus returns`() {
        focusedToStarted()
        focused.play("https://example.com/b.mp3")
        focus.lose(transient = true)
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertEquals(StrictPlayer.S.PREPARED, focusedPlayer.state)

        focus.gain()
        assertEquals(StrictPlayer.S.STARTED, focusedPlayer.state)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `pause, stop, completion, errors and release give focus back`() {
        focusedToStarted()
        focused.pause()
        assertFalse(focus.registered)

        focused.resume()
        focused.stop()
        assertFalse(focus.registered)

        focused.resume()
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertTrue(focus.registered)
        focusedPlayer.reachEnd()
        focusedPlayer.drain()
        assertFalse(focus.registered)

        focused.resume()
        assertTrue(focus.registered)
        focusedPlayer.fail()
        focusedPlayer.drain()
        assertFalse(focus.registered)

        focused.resume()
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        focused.release()
        assertFalse(focus.registered)
        assertEquals(focus.requests, focus.abandons)
    }

    @Test
    fun `a setDataSource failure while switching episodes abandons focus`() {
        focusedToStarted()
        assertTrue(focus.registered)

        focusedPlayer.failSetDataSource = true
        focused.play("https://example.com/bad.mp3")
        assertEquals(State.IDLE, focused.state)
        assertFalse("focus leaked after setDataSource failure", focus.registered)
        assertFalse("listener leaked after setDataSource failure", focus.listenerHeld)
        assertEquals(1, focus.abandons)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `a setDataSource failure during a transient focus loss clears focus wait and abandons focus`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        assertTrue(focus.registered)

        focusedPlayer.failSetDataSource = true
        focused.play("https://example.com/bad.mp3")
        assertEquals(State.IDLE, focused.state)
        assertFalse("isWaitingForFocus stayed true after setDataSource failure", focused.isWaitingForFocus)
        assertFalse("focus leaked after setDataSource failure", focus.registered)
        assertEquals(1, focus.abandons)

        focusedPlayer.failSetDataSource = false
        focused.onAudioFocusGained()
        assertEquals(State.IDLE, focused.state)
        assertFalse(focused.isPlaying)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `switching episodes during a transient focus loss clears focus wait when focus is refused`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        assertTrue(focus.registered)

        focus.grant = false
        focused.play("https://example.com/b.mp3")
        assertFalse("switching episodes must not keep stale focus wait", focused.isWaitingForFocus)

        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertEquals(State.PREPARED, focused.state)
        assertFalse(focused.isPlaying)
        assertFalse("isWaitingForFocus must stay false after focus is refused", focused.isWaitingForFocus)
        assertFalse(focus.registered)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `switching episodes during a transient focus loss still starts if focus returns while preparing`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)

        focused.play("https://example.com/b.mp3")
        assertFalse(focused.isWaitingForFocus)
        focus.gain()
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertEquals(State.STARTED, focused.state)
        assertTrue(focused.isPlaying)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `hasEpisode is true from the first play until release`() {
        assertFalse(controller.hasEpisode)
        controller.play("https://example.com/a.mp3")
        assertTrue(controller.hasEpisode)
        player.fail()
        player.drain()
        assertTrue("an episode that failed can be retried", controller.hasEpisode)
        controller.stop()
        assertTrue(controller.hasEpisode)
        controller.release()
        assertFalse(controller.hasEpisode)
    }

    @Test
    fun `property - the player only runs while holding audio focus`() {
        val seed = 0xF0C05L
        val random = Random(seed)
        repeat(4_000) { run ->
            val player = StrictPlayer()
            val focus = FakeFocus()
            val controller = PlaybackController(player, focus).also {
                player.controller = it
                focus.controller = it
                it.listener = RecordingListener()
            }
            val trace = mutableListOf<String>()
            player.beforeStart = {
                assertTrue("seed=$seed run=$run ops=$trace: started without focus", focus.registered && !focus.lost)
            }
            repeat(random.nextInt(1, 40)) {
                val op = random.nextInt(14)
                trace += op.toString()
                when (op) {
                    0 -> controller.play("https://example.com/${random.nextInt(3)}.mp3")
                    1, 2 -> controller.resume()
                    3 -> controller.pause()
                    4 -> controller.stop()
                    5, 6 -> player.finishPreparing()
                    7 -> if (random.nextBoolean()) player.reachEnd() else player.cutOff()
                    8 -> player.fail()
                    9 -> if (focus.registered && !focus.lost) focus.lose(transient = true)
                    10 -> if (focus.registered && !focus.lost) focus.lose(transient = false)
                    11 -> if (focus.registered && focus.lost) focus.gain()
                    12 -> focus.grant = random.nextInt(3) != 0
                    else -> if (random.nextInt(20) == 0) controller.release()
                }
                if (random.nextBoolean()) player.drain()
                val context = "seed=$seed run=$run ops=$trace"
                assertEquals(context, emptyList<String>(), player.violations)
                // Checked on the controller's view: a completion posted before a restart and
                // delivered after it leaves the stub STARTED while the controller saw the end
                // (a race no real tap sequence fits into; the start check above still holds).
                if (player.pending == 0 && controller.isPlaying) {
                    assertTrue("$context: playing without focus", focus.registered && !focus.lost)
                }
            }
            player.drain()
        }
    }

    @Test
    fun `property - random control sequences never make an invalid call or loop on errors`() {
        val seed = 0x5_30D_2026L
        val random = Random(seed)
        repeat(4_000) { run ->
            val player = StrictPlayer()
            val listener = RecordingListener()
            val controller = PlaybackController(player).also {
                player.controller = it
                it.listener = listener
            }
            val trace = mutableListOf<String>()
            repeat(random.nextInt(1, 40)) {
                val op = random.nextInt(16)
                trace += op.toString()
                when (op) {
                    0 -> controller.play("https://example.com/${random.nextInt(3)}.mp3")
                    1 -> controller.resume()
                    2 -> controller.pause()
                    3 -> controller.stop()
                    4 -> controller.seekTo(random.nextInt(-1_000, 700_000))
                    5 -> controller.forward()
                    6 -> controller.rewind()
                    7 -> controller.duration + controller.currentPosition
                    8, 9 -> player.finishPreparing()
                    10 -> player.reachEnd()
                    11 -> player.fail()
                    12 -> player.play(random.nextInt(0, 120_000))
                    13 -> player.length = if (random.nextBoolean()) -1 else random.nextInt(1, 900_000)
                    14 -> player.failSetDataSource = random.nextInt(4) == 0
                    else -> if (random.nextInt(20) == 0) controller.release()
                }
                if (random.nextBoolean()) {
                    runCatching { player.drain() }
                        .getOrElse { throw AssertionError("seed=$seed run=$run ops=$trace", it) }
                }
                val context = "seed=$seed run=$run ops=$trace"
                assertEquals(context, emptyList<String>(), player.violations)
                if (player.pending == 0) {
                    assertEquals(context, player.state == StrictPlayer.S.STARTED, controller.isPlaying)
                    if (controller.state == State.IDLE) {
                        assertEquals(context, StrictPlayer.S.IDLE, player.state)
                    }
                }
            }
            player.drain()
            assertEquals("seed=$seed run=$run ops=$trace", emptyList<String>(), player.violations)
        }
    }

    // Saved positions

    @Test
    fun `play from a saved position seeks there once prepared, before starting`() {
        var startedAt = -1
        player.beforeStart = { startedAt = player.position }
        controller.play("https://example.com/a.mp3", startAt = 300_000)
        // While loading, the position (and what would be saved) is where it will start.
        assertEquals(300_000, controller.currentPosition)
        assertEquals(300_000, controller.savablePosition)
        player.finishPreparing()
        player.drain()
        assertEquals(300_000, startedAt)
        assertEquals(State.STARTED, controller.state)
        assertNoViolations()
    }

    @Test
    fun `a new episode starts at its own position, not the last one's`() {
        controller.play("https://example.com/a.mp3", startAt = 90_000)
        player.finishPreparing()
        player.drain()
        controller.play("https://example.com/b.mp3")
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)
        player.finishPreparing()
        player.drain()
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `savablePosition follows the player and is null when there is nothing to save`() {
        assertEquals(null, controller.savablePosition)
        playToStarted()
        player.play(42_000)
        assertEquals(42_000, controller.savablePosition)
        controller.pause()
        assertEquals(42_000, controller.savablePosition)

        // After an error the player can't be asked: the last known position is kept for the retry.
        controller.resume()
        player.play(1_000)
        controller.currentPosition
        player.fail()
        player.drain()
        assertEquals(State.IDLE, controller.state)
        assertEquals(43_000, controller.savablePosition)

        controller.resume()
        assertEquals(State.PREPARING, controller.state)
        assertEquals(43_000, controller.savablePosition)
        player.finishPreparing()
        player.drain()

        // Stopped or completed: nothing to save (the service saves before stopping).
        controller.stop()
        assertEquals(null, controller.savablePosition)
        controller.resume()
        player.finishPreparing()
        player.drain()
        player.reachEnd()
        player.drain()
        assertEquals(State.COMPLETED, controller.state)
        assertEquals(null, controller.savablePosition)
        controller.release()
        assertEquals(null, controller.savablePosition)
        assertNoViolations()
    }

    @Test
    fun `a negative start is the beginning`() {
        controller.play("https://example.com/a.mp3", startAt = -5)
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)
    }

    @Test
    fun `an error while prepared keeps the resumed position for retry`() {
        controller.play("https://example.com/a.mp3", startAt = 300_000)
        controller.pause()
        player.finishPreparing()
        player.drain()
        assertEquals(State.PREPARED, controller.state)
        assertEquals(300_000, controller.currentPosition)

        assertTrue(player.fail())
        player.drain()
        assertEquals(State.IDLE, controller.state)
        assertEquals(300_000, controller.currentPosition)
        assertEquals(300_000, controller.savablePosition)

        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(300_000, player.position)
        assertNoViolations()
    }

    @Test
    fun `an error after refused focus while prepared keeps the resumed position`() {
        focus.grant = false
        focused.play("https://example.com/a.mp3", startAt = 180_000)
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertEquals(State.PREPARED, focused.state)
        assertEquals(180_000, focused.currentPosition)

        assertTrue(focusedPlayer.fail())
        focusedPlayer.drain()
        assertEquals(State.IDLE, focused.state)
        assertEquals(180_000, focused.currentPosition)
        assertEquals(180_000, focused.savablePosition)

        focus.grant = true
        focused.resume()
        focusedPlayer.finishPreparing()
        focusedPlayer.drain()
        assertEquals(State.STARTED, focused.state)
        assertEquals(180_000, focusedPlayer.position)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `an error right after replaying a completed episode retries from the beginning`() {
        playToStarted()
        player.play(590_000)
        assertEquals(590_000, controller.currentPosition)
        player.reachEnd()
        player.drain()
        assertEquals(State.COMPLETED, controller.state)

        // Replay from completion restarts the player at 0; an error before the next
        // position poll must not jump back to the stale end-of-episode position.
        controller.resume()
        assertEquals(State.STARTED, controller.state)
        assertEquals(0, player.position)

        assertTrue(player.fail())
        player.drain()
        assertEquals(State.IDLE, controller.state)
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)

        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `an error right after resuming a stopped episode retries from the beginning`() {
        playToStarted()
        player.play(120_000)
        assertEquals(120_000, controller.currentPosition)
        controller.stop()
        assertEquals(State.STOPPED, controller.state)

        // Resuming from STOPPED prepares the player from 0; an error before the next
        // position poll must not jump back to the stale pre-stop position.
        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)

        assertTrue(player.fail())
        player.drain()
        assertEquals(State.IDLE, controller.state)
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)

        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `stop while preparing or idle clears pending resume position`() {
        controller.play("https://example.com/a.mp3", startAt = 120_000)
        assertEquals(State.PREPARING, controller.state)
        controller.stop()
        assertEquals(State.IDLE, controller.state)
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)

        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(0, player.position)

        // Also clear saved retry position if stop() is called while IDLE after an error.
        player.play(95_000)
        assertEquals(95_000, controller.currentPosition)
        assertTrue(player.fail())
        player.drain()
        assertEquals(State.IDLE, controller.state)
        assertEquals(95_000, controller.savablePosition)

        controller.stop()
        assertEquals(0, controller.currentPosition)
        assertEquals(null, controller.savablePosition)
        controller.resume()
        player.finishPreparing()
        player.drain()
        assertEquals(State.STARTED, controller.state)
        assertEquals(0, player.position)
        assertNoViolations()
    }

    @Test
    fun `a setDataSource failure while switching from a preparing episode reports stop`() {
        controller.play("https://example.com/a.mp3")
        assertTrue(controller.isStarting)

        player.failSetDataSource = true
        controller.play("https://example.com/bad.mp3")
        assertEquals(State.IDLE, controller.state)
        assertFalse(controller.isStarting)
        assertEquals(listOf("stop"), listener.events)
        assertNoViolations()
    }

    @Test
    fun `pause or permanent focus loss while waiting for focus reports stop`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop"), focusedListener.events)

        focused.pause()
        assertFalse(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop", "stop"), focusedListener.events)

        // Permanent loss arriving during a transient loss also ends the focus wait.
        focused.resume()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        focus.lose(transient = false)
        assertFalse(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop", "stop", "start", "stop", "stop"), focusedListener.events)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `an error while waiting for focus reports stop`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop"), focusedListener.events)

        assertTrue(focusedPlayer.fail())
        focusedPlayer.drain()
        assertEquals(State.IDLE, focused.state)
        assertFalse(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop", "stop"), focusedListener.events)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }

    @Test
    fun `a setDataSource failure while waiting for focus reports stop`() {
        focusedToStarted()
        focus.lose(transient = true)
        assertTrue(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop"), focusedListener.events)

        focusedPlayer.failSetDataSource = true
        focused.play("https://example.com/bad.mp3")
        assertEquals(State.IDLE, focused.state)
        assertFalse(focused.isWaitingForFocus)
        assertEquals(listOf("start", "stop", "stop"), focusedListener.events)
        assertEquals(emptyList<String>(), focusedPlayer.violations)
    }
}
