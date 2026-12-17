package com.kevintcoughlin.smodr.views.activities

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.Menu
import android.view.MenuItem
import android.widget.SeekBar
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.oss.licenses.v2.OssLicensesMenuActivity
import com.google.firebase.analytics.FirebaseAnalytics
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.SmodrApplication
import com.kevintcoughlin.smodr.databinding.ActivityMainLayoutBinding
import com.kevintcoughlin.smodr.models.Item
import com.kevintcoughlin.smodr.services.MediaService
import com.kevintcoughlin.smodr.services.MediaService.IPlaybackListener
import com.kevintcoughlin.smodr.viewmodels.EpisodesViewModel
import com.kevintcoughlin.smodr.views.fragments.EpisodesFragment
import com.kevintcoughlin.smodr.views.setElapsedTime
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Main activity for the Smodr podcast player.
 *
 * This activity manages:
 * - Media service binding and lifecycle
 * - Playback UI controls and progress updates
 * - Firebase Analytics event logging
 * - Seekbar interactions
 *
 * Uses modern Android patterns:
 * - ViewBinding for type-safe view access
 * - Lifecycle-aware coroutines for periodic updates
 * - Kotlin property delegation for lazy initialization
 */
class MainActivity : AppCompatActivity(), SeekBar.OnSeekBarChangeListener, EpisodesFragment.Host {

    // View Binding
    private lateinit var binding: ActivityMainLayoutBinding

    // Media Service
    private var mediaService: MediaService? = null
    private var isServiceBound = false

    // Playback State
    private var currentItem: Item? = null
    private var progressUpdateJob: Job? = null

    // Analytics
    private val analytics: FirebaseAnalytics by lazy { FirebaseAnalytics.getInstance(this) }

    /** Shared with [EpisodesFragment]; told when a pause saved a position. */
    private val episodesViewModel: EpisodesViewModel by viewModels {
        EpisodesViewModel.factory((application as SmodrApplication).container)
    }

    // Service Connection
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as MediaService.MediaServiceBinder
            val connected = binder.service ?: return
            mediaService = connected
            connected.setPlaybackListener(playbackListener)
            // After the field is set: showing the state reads the duration through it.
            showServiceState(connected)
        }

        // The binding stays registered (and must still be unbound) after the service's
        // process dies; only the reference is gone until it reconnects.
        override fun onServiceDisconnected(componentName: ComponentName) {
            mediaService = null
        }
    }

    // Playback Listener
    private val playbackListener = object : IPlaybackListener {
        override fun onStartPlayback() {
            updatePlaybackState(PlaybackState.Playing)
            logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Start(currentItem))
        }

        override fun onStopPlayback() {
            updatePlaybackState(PlaybackState.Paused)
            logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Stop(currentItem))
            episodesViewModel.refreshPositions()
        }

        override fun onCompletion() {
            updatePlaybackState(PlaybackState.Completed)
            currentItem = currentItem?.copy(completed = true)
            logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Complete(currentItem))
            currentItem = null
            episodesViewModel.refreshPositions()
        }
    }

    // Lifecycle Methods

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainLayoutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupUI()
    }

    override fun onStart() {
        super.onStart()
        bindMediaService()
    }

    override fun onStop() {
        super.onStop()
        unbindMediaService()
        stopProgressUpdates()
    }

    // UI Setup

    private fun setupUI() {
        // Edge-to-edge is enforced from targetSdk 35: keep the list and the controls clear of
        // the system bars and display cutouts. The content starts at the top of the window,
        // under the action bar, which hid the newest episode (seen on a Pixel 10); the top
        // inset AppCompat passes down already includes the action bar.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        binding.apply {
            replay.setOnClickListener { handleRewindClick() }
            play.setOnClickListener { handleTogglePlaybackClick() }
            forward.setOnClickListener { handleForwardClick() }
            seekbar.setOnSeekBarChangeListener(this@MainActivity)
        }
    }

    // Episode selection

    override fun playEpisode(item: Item, podcastTitle: String, artworkUrl: String?) {
        val uri = item.uri ?: return
        currentItem = item
        binding.episodeTitle.text = item.title
        startService(
            Intent(this, MediaService::class.java)
                .setAction(MediaService.ACTION_PLAY)
                .putExtra(MediaService.INTENT_EPISODE_URL, uri.toString())
                .putExtra(MediaService.INTENT_EPISODE_KEY, item.guid)
                .putExtra(MediaService.INTENT_EPISODE_TITLE, item.title)
                .putExtra(MediaService.INTENT_PODCAST_TITLE, podcastTitle)
                .putExtra(MediaService.INTENT_ARTWORK_URL, artworkUrl),
        )
    }

    // Media Service Management

    private fun bindMediaService() {
        // Bound from the call, not the connection callback: an activity stopped before the
        // service connects must still unbind, or the connection leaks.
        Intent(this, MediaService::class.java).also { intent ->
            isServiceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
        }
    }

    private fun unbindMediaService() {
        if (isServiceBound) {
            // A started service outlives this activity; don't leave it calling into dead views.
            mediaService?.setPlaybackListener(null)
            unbindService(serviceConnection)
            isServiceBound = false
            mediaService = null
        }
    }

    // Playback State Management

    /**
     * Sealed class representing possible playback states.
     */
    private sealed class PlaybackState {
        data object Playing : PlaybackState()
        data object Paused : PlaybackState()
        data object Completed : PlaybackState()
    }

    /**
     * The service can be playing before this activity binds: after a rotation, or on coming
     * back to the app. The player used to stay hidden then (or its progress froze), with no
     * way to pause.
     */
    private fun showServiceState(service: MediaService) {
        binding.episodeTitle.text = service.episodeTitle
        when {
            service.isPlaying -> updatePlaybackState(PlaybackState.Playing)
            service.hasEpisode -> {
                updatePlayButton(isPlaying = false)
                binding.seekbar.max = service.duration
                binding.player.isVisible = true
                updateSeekProgress()
            }
        }
    }

    private fun updatePlaybackState(state: PlaybackState) {
        when (state) {
            is PlaybackState.Playing -> {
                updatePlayButton(isPlaying = true)
                mediaService?.episodeTitle?.let { binding.episodeTitle.text = it }
                mediaService?.duration?.let { duration ->
                    binding.seekbar.max = duration
                }
                binding.player.isVisible = true
                startProgressUpdates()
            }

            is PlaybackState.Paused -> {
                updatePlayButton(isPlaying = false)
                stopProgressUpdates()
            }

            is PlaybackState.Completed -> {
                updatePlayButton(isPlaying = false)
                binding.seekbar.progress = 0
                stopProgressUpdates()
            }
        }
    }

    private fun updatePlayButton(isPlaying: Boolean) {
        val drawableRes = if (isPlaying) {
            R.drawable.ic_round_pause_24
        } else {
            R.drawable.ic_round_play_arrow_24
        }
        // The activity's context, so the icon is tinted for its (day or night) theme like the others.
        binding.play.setImageDrawable(AppCompatResources.getDrawable(this, drawableRes))
        binding.play.contentDescription = getString(if (isPlaying) R.string.pause else R.string.play)
    }

    // Progress Updates (Coroutine-based)

    private fun startProgressUpdates() {
        stopProgressUpdates()
        progressUpdateJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    updateSeekProgress()
                    delay(PROGRESS_UPDATE_INTERVAL_MS)
                }
            }
        }
    }

    private fun stopProgressUpdates() {
        progressUpdateJob?.cancel()
        progressUpdateJob = null
    }

    private fun updateSeekProgress() {
        mediaService?.let { service ->
            binding.seekbar.progress = service.currentTime
            binding.currentTime.setElapsedTime(service.currentTime.toLong())
            binding.remainingTime.setElapsedTime(service.remainingTime.toLong())
        }
    }

    // Playback Control Handlers

    private fun handleTogglePlaybackClick() {
        mediaService?.let { service ->
            if (service.isPlaying) {
                service.pausePlayback()
                logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Pause(currentItem))
            } else {
                service.resumePlayback()
                logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Resume(currentItem))
            }
        }
    }

    private fun handleForwardClick() {
        mediaService?.forward()
        updateSeekProgress()
        logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Forward(currentItem))
    }

    private fun handleRewindClick() {
        mediaService?.rewind()
        updateSeekProgress()
        logAnalyticsEvent(AnalyticsEvent.PlaybackEvent.Rewind(currentItem))
    }

    // SeekBar.OnSeekBarChangeListener Implementation

    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
        if (fromUser) {
            mediaService?.seekTo(progress)
            logAnalyticsEvent(AnalyticsEvent.Seek(progress, true))
        }
    }

    override fun onStartTrackingTouch(seekBar: SeekBar) {
        // No-op: Could pause auto-updates if needed
    }

    override fun onStopTrackingTouch(seekBar: SeekBar) {
        // No-op: Could resume auto-updates if needed
    }

    // Options Menu

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.feedback -> openUrl(FEEDBACK_URL)
            R.id.privacy_policy -> openUrl(PRIVACY_POLICY_URL)
            R.id.third_party_notices -> {
                startActivity(Intent(this, OssLicensesMenuActivity::class.java))
            }
        }
        return super.onOptionsItemSelected(item)
    }

    private fun openUrl(url: String) {
        Intent(Intent.ACTION_VIEW, url.toUri()).also { intent ->
            startActivity(intent)
        }
    }

    // Analytics

    /**
     * Sealed interface representing type-safe analytics events.
     *
     * Using sealed interface instead of sealed class provides:
     * - Better flexibility for implementation
     * - Cleaner separation between data and behavior
     * - Ability to implement multiple interfaces if needed
     */
    private sealed interface AnalyticsEvent {
        val eventName: String
        val bundle: Bundle

        /**
         * Playback lifecycle events that include item metadata.
         */
        sealed class PlaybackEvent(item: Item?, override val eventName: String) : AnalyticsEvent {
            override val bundle: Bundle = item?.toEventBundle() ?: Bundle()

            data class Start(val item: Item?) : PlaybackEvent(item, EVENT_START_PLAYBACK)
            data class Stop(val item: Item?) : PlaybackEvent(item, EVENT_STOP_PLAYBACK)
            data class Complete(val item: Item?) : PlaybackEvent(item, EVENT_COMPLETE_PLAYBACK)
            data class Pause(val item: Item?) : PlaybackEvent(item, EVENT_PAUSE_PLAYBACK)
            data class Resume(val item: Item?) : PlaybackEvent(item, EVENT_RESUME_PLAYBACK)
            data class Forward(val item: Item?) : PlaybackEvent(item, EVENT_FORWARD_PLAYBACK)
            data class Rewind(val item: Item?) : PlaybackEvent(item, EVENT_REWIND_PLAYBACK)
        }

        /**
         * Seek event with progress information.
         *
         * @property progress Current seekbar position
         * @property fromUser Whether the seek was user-initiated
         */
        data class Seek(val progress: Int, val fromUser: Boolean) : AnalyticsEvent {
            override val eventName: String = EVENT_SEEK_PLAYBACK
            override val bundle: Bundle = Bundle().apply {
                putInt(PARAM_PROGRESS, progress)
                putBoolean(PARAM_FROM_USER, fromUser)
            }
        }

        companion object {
            // Event names
            private const val EVENT_START_PLAYBACK = "start_playback"
            private const val EVENT_STOP_PLAYBACK = "stop_playback"
            private const val EVENT_COMPLETE_PLAYBACK = "complete_playback"
            private const val EVENT_PAUSE_PLAYBACK = "pause_playback"
            private const val EVENT_RESUME_PLAYBACK = "resume_playback"
            private const val EVENT_FORWARD_PLAYBACK = "forward_playback"
            private const val EVENT_REWIND_PLAYBACK = "rewind_playback"
            private const val EVENT_SEEK_PLAYBACK = "seek_playback"

            // Parameter names
            private const val PARAM_PROGRESS = "progress"
            private const val PARAM_FROM_USER = "from_user"
        }
    }

    /**
     * Logs an analytics event to Firebase.
     *
     * @param event The type-safe analytics event to log
     */
    private fun logAnalyticsEvent(event: AnalyticsEvent) {
        analytics.logEvent(event.eventName, event.bundle)
    }

    // Companion Object

    companion object {
        private const val PROGRESS_UPDATE_INTERVAL_MS = 1000L
        private const val PRIVACY_POLICY_URL = "https://cascadiacollections.github.io/smodr/privacy_policy.html"
        private const val FEEDBACK_URL = "https://github.com/cascadiacollections/SModr/issues/new"
    }
}
