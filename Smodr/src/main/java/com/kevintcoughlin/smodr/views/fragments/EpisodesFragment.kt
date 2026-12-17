package com.kevintcoughlin.smodr.views.fragments

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cascadiacollections.jamoka.adapter.BinderRecyclerAdapter
import com.cascadiacollections.jamoka.adapter.BinderRecyclerAdapterConfig
import com.cascadiacollections.jamoka.fragment.BinderRecyclerFragment
import com.google.android.material.snackbar.Snackbar
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.SmodrApplication
import com.kevintcoughlin.smodr.databinding.FragmentEpisodesBinding
import com.kevintcoughlin.smodr.models.Item
import com.kevintcoughlin.smodr.network.ConnectivityRegain
import com.kevintcoughlin.smodr.viewholders.EpisodeView
import com.kevintcoughlin.smodr.viewholders.EpisodeViewHolder
import com.kevintcoughlin.smodr.viewmodels.EpisodeRow
import com.kevintcoughlin.smodr.viewmodels.EpisodesUiState
import com.kevintcoughlin.smodr.viewmodels.EpisodesUiState.Screen
import com.kevintcoughlin.smodr.viewmodels.EpisodesViewModel
import com.kevintcoughlin.smodr.viewmodels.FeedProblem
import kotlinx.coroutines.launch

/**
 * The podcast's episodes, newest first as the feed lists them. Pull to refresh; a tap plays
 * the episode through [Host]. While nothing is listed it shows loading, empty or error states,
 * the last two with a Retry button.
 */
class EpisodesFragment : BinderRecyclerFragment<EpisodeRow, EpisodeViewHolder>(R.layout.fragment_episodes) {

    /** The activity that plays an episode. */
    interface Host {
        fun playEpisode(item: Item, podcastTitle: String, artworkUrl: String?)
    }

    private val viewModel: EpisodesViewModel by activityViewModels {
        EpisodesViewModel.factory((requireActivity().application as SmodrApplication).container)
    }

    override val adapter: BinderRecyclerAdapter<EpisodeRow, EpisodeViewHolder> by lazy {
        BinderRecyclerAdapter(
            binder = EpisodeView { row ->
                val state = viewModel.state.value
                (activity as? Host)?.playEpisode(row.item, state.podcastTitle, state.artworkUrl)
            },
            config = BinderRecyclerAdapterConfig.Builder<EpisodeRow, EpisodeViewHolder>()
                .diffUtilItemCallback(EpisodeView.Diff)
                .build(),
        )
    }

    private var binding: FragmentEpisodesBinding? = null

    override fun configureRecyclerView(recyclerView: RecyclerView) {
        super.configureRecyclerView(recyclerView) // Sets the adapter
        recyclerView.layoutManager = LinearLayoutManager(context)
    }

    override fun onRefresh() {
        viewModel.refresh()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val views = FragmentEpisodesBinding.bind(view).also { binding = it }
        views.retry.setOnClickListener { viewModel.refresh() }
        // A failed load tries again by itself once the connection is back (and on coming back
        // to the app online), instead of waiting for Retry.
        viewLifecycleOwner.lifecycle.addObserver(ConnectivityRegain(requireContext()) { viewModel.retryIfFailed() })
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The service may have saved positions while the app was in the background.
        viewModel.refreshPositions()
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private fun render(state: EpisodesUiState) {
        val views = binding ?: return
        adapter.updateItems(state.episodes)
        swipeRefreshLayout.isRefreshing = state.refreshing
        val screen = state.screen
        views.status.isVisible = screen != Screen.LIST
        views.progress.isVisible = screen == Screen.LOADING
        views.retry.isVisible = screen == Screen.ERROR || screen == Screen.EMPTY
        views.message.isVisible = screen != Screen.LIST
        views.message.text = when (screen) {
            Screen.LOADING -> getString(R.string.episodes_loading)
            Screen.EMPTY -> getString(R.string.episodes_empty)
            Screen.ERROR -> getString(messageFor(state.problem))
            Screen.LIST -> null
        }
        state.notice?.let { problem ->
            Snackbar.make(views.root, getString(R.string.notice_refresh_failed, getString(messageFor(problem))), Snackbar.LENGTH_LONG)
                .setAction(R.string.retry) { viewModel.refresh() }
                .show()
            viewModel.noticeShown()
        }
    }

    private fun messageFor(problem: FeedProblem?): Int = when (problem) {
        FeedProblem.OFFLINE -> R.string.problem_offline
        FeedProblem.TOO_LARGE -> R.string.problem_too_large
        FeedProblem.NOT_A_FEED -> R.string.problem_not_a_feed
        FeedProblem.SERVER, null -> R.string.problem_server
    }
}
