package com.kevintcoughlin.smodr.viewmodels

import com.kevintcoughlin.smodr.feed.FeedCache
import com.kevintcoughlin.smodr.feed.FeedRepository
import com.kevintcoughlin.smodr.network.SmodrHttpException
import com.kevintcoughlin.smodr.network.SmodrNetworkException
import com.kevintcoughlin.smodr.network.SmodrTooLargeException
import com.kevintcoughlin.smodr.services.KeyValueStore
import com.kevintcoughlin.smodr.services.PlaybackPositions
import com.kevintcoughlin.smodr.viewmodels.EpisodesUiState.Screen
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kxml2.io.KXmlParser

@OptIn(ExperimentalCoroutinesApi::class)
class EpisodesViewModelTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /** Each fetch waits for the test to answer it. */
    private val responses = ArrayDeque<CompletableDeferred<ByteArray>>()
    private var fetches = 0

    private val store = object : KeyValueStore {
        val map = HashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(keys: Collection<String>) {
            keys.forEach { map.remove(it) }
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }
    private val positions = PlaybackPositions(store)

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun feed(vararg guids: String) = (
        "<rss><channel><title>Tell Em Steve-Dave</title>" +
            guids.joinToString("") { "<item><guid>$it</guid><title>Ep $it</title><enclosure url=\"https://a/$it.mp3\"/></item>" } +
            "</channel></rss>"
        ).toByteArray()

    private fun cacheFile() = File(folder.root, "feed.xml")

    private fun viewModel(): EpisodesViewModel {
        val repository = FeedRepository(
            fetch = {
                fetches++
                CompletableDeferred<ByteArray>().also { responses.addLast(it) }.await()
            },
            cache = FeedCache(cacheFile()),
            newParser = { KXmlParser() },
            io = dispatcher,
            cpu = dispatcher,
        )
        return EpisodesViewModel(repository, positions)
    }

    private fun TestScope.answer(bytes: ByteArray) {
        advanceUntilIdle()
        responses.removeFirst().complete(bytes)
        advanceUntilIdle()
    }

    private fun TestScope.fail(error: Throwable) {
        advanceUntilIdle()
        responses.removeFirst().completeExceptionally(error)
        advanceUntilIdle()
    }

    private val EpisodesViewModel.guids get() = state.value.episodes.map { it.item.guid }

    @Test
    fun `first start - loading, then the list`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        assertEquals(Screen.LOADING, viewModel.state.value.screen)
        assertFalse(viewModel.state.value.refreshing)

        answer(feed("a", "b"))
        val state = viewModel.state.value
        assertEquals(Screen.LIST, state.screen)
        assertEquals(listOf("a", "b"), viewModel.guids)
        assertEquals("Tell Em Steve-Dave", state.podcastTitle)
        assertFalse(state.loading)
        assertFalse(state.fromCache)
        assertNull(state.problem)
    }

    @Test
    fun `first start offline - the error screen, and retry loads`() = runTest(dispatcher) {
        val viewModel = viewModel()
        fail(SmodrNetworkException("feed", IOException("offline")))
        assertEquals(Screen.ERROR, viewModel.state.value.screen)
        assertEquals(FeedProblem.OFFLINE, viewModel.state.value.problem)
        // Nothing listed: the screen explains it, no snackbar.
        assertNull(viewModel.state.value.notice)

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(Screen.LOADING, viewModel.state.value.screen)
        answer(feed("a"))
        assertEquals(Screen.LIST, viewModel.state.value.screen)
        assertNull(viewModel.state.value.problem)
    }

    @Test
    fun `a feed with no playable episodes shows the empty screen`() = runTest(dispatcher) {
        val viewModel = viewModel()
        answer(feed())
        assertEquals(Screen.EMPTY, viewModel.state.value.screen)
    }

    @Test
    fun `problems map to what the screen says`() = runTest(dispatcher) {
        assertEquals(FeedProblem.SERVER, EpisodesViewModel.problemOf(SmodrHttpException(503, "feed")))
        assertEquals(FeedProblem.TOO_LARGE, EpisodesViewModel.problemOf(SmodrTooLargeException("feed", 1)))
        assertEquals(FeedProblem.SERVER, EpisodesViewModel.problemOf(IllegalStateException()))
        val viewModel = viewModel()
        answer("<html>not a feed</html>".toByteArray())
        assertEquals(FeedProblem.NOT_A_FEED, viewModel.state.value.problem)
    }

    @Test
    fun `next start offline - the saved list shows at once and the failure is reported once`() = runTest(dispatcher) {
        val first = viewModel()
        answer(feed("a", "b"))
        assertEquals(listOf("a", "b"), first.guids)

        val second = viewModel()
        advanceUntilIdle()
        // From the cache, while the network fetch runs: the list with the refresh spinner.
        assertEquals(listOf("a", "b"), second.guids)
        assertTrue(second.state.value.fromCache)
        assertTrue(second.state.value.refreshing)

        fail(SmodrNetworkException("feed", IOException("offline")))
        val state = second.state.value
        assertEquals(Screen.LIST, state.screen)
        assertEquals(FeedProblem.OFFLINE, state.notice)
        second.noticeShown()
        assertNull(second.state.value.notice)
        assertEquals(listOf("a", "b"), second.guids)
    }

    @Test
    fun `pull to refresh shows new episodes, and an empty refresh keeps the list`() = runTest(dispatcher) {
        val viewModel = viewModel()
        answer(feed("a"))
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.refreshing)
        // A second pull while one runs doesn't fetch again.
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(2, fetches)
        answer(feed("new", "a"))
        assertEquals(listOf("new", "a"), viewModel.guids)
        assertFalse(viewModel.state.value.refreshing)

        viewModel.refresh()
        answer(feed())
        assertEquals(listOf("new", "a"), viewModel.guids)
        assertEquals(Screen.LIST, viewModel.state.value.screen)
    }

    @Test
    fun `rows carry saved positions and pick up new ones`() = runTest(dispatcher) {
        positions.save("b", 125_000, 3_600_000)
        val viewModel = viewModel()
        answer(feed("a", "b"))
        assertEquals(listOf(0, 125_000), viewModel.state.value.episodes.map { it.resumeAtMs })

        positions.save("a", 42_000, 3_600_000)
        positions.clear("b")
        viewModel.refreshPositions()
        assertEquals(listOf(42_000, 0), viewModel.state.value.episodes.map { it.resumeAtMs })
    }

    @Test
    fun `the offline error retries by itself when the connection comes back`() = runTest(dispatcher) {
        val viewModel = viewModel()
        fail(SmodrNetworkException("feed", IOException("offline")))
        assertEquals(Screen.ERROR, viewModel.state.value.screen)

        // ConnectivityRegain calls this on the edge to a validated network; no tap on Retry.
        viewModel.retryIfFailed()
        advanceUntilIdle()
        assertEquals(2, fetches)
        assertEquals(Screen.LOADING, viewModel.state.value.screen)
        // A second regain while it loads doesn't fetch again.
        viewModel.retryIfFailed()
        advanceUntilIdle()
        assertEquals(2, fetches)
        answer(feed("a"))
        assertEquals(Screen.LIST, viewModel.state.value.screen)
        assertNull(viewModel.state.value.problem)
    }

    @Test
    fun `a failed refresh under the saved list retries on regain, a good one does not`() = runTest(dispatcher) {
        val first = viewModel()
        answer(feed("a"))
        // Online, nothing failed: coming back to the app costs no request.
        first.retryIfFailed()
        advanceUntilIdle()
        assertEquals(1, fetches)

        val second = viewModel()
        fail(SmodrNetworkException("feed", IOException("offline")))
        assertEquals(FeedProblem.OFFLINE, second.state.value.problem)
        second.retryIfFailed()
        answer(feed("new", "a"))
        assertEquals(listOf("new", "a"), second.guids)
        assertNull(second.state.value.problem)
        assertEquals(3, fetches)
    }

    @Test
    fun `a subsequent refresh clears an unconsumed failure notice`() = runTest(dispatcher) {
        val first = viewModel()
        answer(feed("a"))

        // Fail while the UI has not consumed notice (e.g. app was backgrounded).
        first.refresh()
        fail(SmodrNetworkException("feed", IOException("offline")))
        assertEquals(FeedProblem.OFFLINE, first.state.value.problem)
        assertEquals(FeedProblem.OFFLINE, first.state.value.notice)

        // When a retry starts and succeeds, the stale failure notice must be cleared.
        first.retryIfFailed()
        advanceUntilIdle()
        assertNull(first.state.value.notice)

        answer(feed("new", "a"))
        assertEquals(listOf("new", "a"), first.guids)
        assertNull(first.state.value.problem)
        assertNull(first.state.value.notice)

        // Empty-feed glitch response after an unconsumed failure notice must also clear notice.
        first.refresh()
        fail(SmodrNetworkException("feed", IOException("offline")))
        assertEquals(FeedProblem.OFFLINE, first.state.value.notice)

        first.refresh()
        answer(feed())
        assertEquals(listOf("new", "a"), first.guids)
        assertNull(first.state.value.problem)
        assertNull(first.state.value.notice)
    }
}
