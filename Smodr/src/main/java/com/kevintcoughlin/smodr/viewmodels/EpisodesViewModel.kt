package com.kevintcoughlin.smodr.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.kevintcoughlin.smodr.AppContainer
import com.kevintcoughlin.smodr.feed.FeedRepository
import com.kevintcoughlin.smodr.feed.ParsedFeed
import com.kevintcoughlin.smodr.models.Item
import com.kevintcoughlin.smodr.network.SmodrDecodeException
import com.kevintcoughlin.smodr.network.SmodrNetworkException
import com.kevintcoughlin.smodr.network.SmodrTooLargeException
import com.kevintcoughlin.smodr.services.PlaybackPositions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** An episode as the list shows it: the episode and where playback would resume. */
data class EpisodeRow(val item: Item, val resumeAtMs: Int = 0)

/** Why the feed couldn't be refreshed, in the terms the screen explains it. */
enum class FeedProblem { OFFLINE, SERVER, TOO_LARGE, NOT_A_FEED }

/** What the episode list screen shows. */
data class EpisodesUiState(
    val podcastTitle: String = "",
    /** The podcast's artwork, for the notification and the lock screen; null when the feed has none. */
    val artworkUrl: String? = null,
    val episodes: List<EpisodeRow> = emptyList(),
    /** A load or refresh is running. */
    val loading: Boolean = true,
    /** The last refresh failed; null after one succeeds. */
    val problem: FeedProblem? = null,
    /** A failed refresh to report once over a list that is still shown; cleared by [EpisodesViewModel.noticeShown]. */
    val notice: FeedProblem? = null,
    /** The episodes come from the copy saved on the device, not this session's fetch. */
    val fromCache: Boolean = false,
) {
    /** Which of the screen's states to show. */
    val screen: Screen
        get() = when {
            episodes.isNotEmpty() -> Screen.LIST
            loading -> Screen.LOADING
            problem != null -> Screen.ERROR
            else -> Screen.EMPTY
        }

    /** The pull-to-refresh spinner: a refresh over a list already on screen. */
    val refreshing: Boolean
        get() = loading && episodes.isNotEmpty()

    enum class Screen { LOADING, LIST, EMPTY, ERROR }
}

/**
 * Loads the episode list: the saved copy first, so the list shows at once and offline, then
 * the network. A failed refresh keeps whatever list is showing and reports the failure once;
 * with nothing to show, the screen offers a retry.
 */
class EpisodesViewModel(
    private val repository: FeedRepository,
    private val positions: PlaybackPositions,
) : ViewModel() {

    private val _state = MutableStateFlow(EpisodesUiState())
    val state: StateFlow<EpisodesUiState> = _state.asStateFlow()

    private var feed: ParsedFeed? = null
    private var refreshJob: Job? = null

    init {
        refreshJob = viewModelScope.launch {
            val cached = try {
                repository.cached()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (cached != null && cached.episodes.isNotEmpty()) show(cached, fromCache = true)
            load()
        }
    }

    /** Fetches the feed again (pull to refresh, retry). Does nothing while a load is running. */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch { load() }
    }

    /**
     * Fetches again if the last load failed: the connection came back, or the screen did.
     * Does nothing after a success or while a load is running, so it costs no request then.
     */
    fun retryIfFailed() {
        if (_state.value.problem == null) return
        refresh()
    }

    /** Re-reads saved positions, after playback paused or the screen came back. */
    fun refreshPositions() {
        val current = feed ?: return
        _state.update { it.copy(episodes = rows(current)) }
    }

    fun noticeShown() {
        _state.update { it.copy(notice = null) }
    }

    private suspend fun load() {
        _state.update { it.copy(loading = true, notice = null) }
        try {
            val fresh = repository.refresh()
            if (fresh.episodes.isEmpty() && feed?.episodes?.isNotEmpty() == true) {
                // An empty feed over a list is a publishing glitch more likely than the truth.
                _state.update { it.copy(loading = false, problem = null, notice = null) }
            } else {
                show(fresh, fromCache = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val problem = problemOf(e)
            _state.update {
                it.copy(
                    loading = false,
                    problem = problem,
                    notice = if (it.episodes.isNotEmpty()) problem else null,
                )
            }
        }
    }

    private fun show(parsed: ParsedFeed, fromCache: Boolean) {
        feed = parsed
        _state.update {
            it.copy(
                podcastTitle = parsed.title,
                artworkUrl = parsed.artworkUrl,
                episodes = rows(parsed),
                loading = if (fromCache) it.loading else false,
                problem = if (fromCache) it.problem else null,
                notice = if (fromCache) it.notice else null,
                fromCache = fromCache,
            )
        }
    }

    private fun rows(parsed: ParsedFeed) =
        parsed.episodes.map { EpisodeRow(it, positions.resumePosition(it.guid)) }

    companion object {
        fun problemOf(error: Throwable): FeedProblem = when (error) {
            is SmodrNetworkException -> FeedProblem.OFFLINE
            is SmodrTooLargeException -> FeedProblem.TOO_LARGE
            is SmodrDecodeException -> FeedProblem.NOT_A_FEED
            // HTTP errors, an empty body, anything unexpected.
            else -> FeedProblem.SERVER
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { EpisodesViewModel(container.feedRepository, container.playbackPositions) }
        }
    }
}
