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

    fun reachEnd(): Boolean {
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
}
