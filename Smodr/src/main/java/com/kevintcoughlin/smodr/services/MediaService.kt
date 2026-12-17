package com.kevintcoughlin.smodr.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.net.toUri
import com.kevintcoughlin.smodr.AppLogger
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.SmodrApplication
import com.kevintcoughlin.smodr.network.RetrofitClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interface defining media service operations.
 */
interface IMediaService {
    fun seekTo(milliseconds: Int)
    val isPlaying: Boolean
    val duration: Int
    val currentTime: Int
    val remainingTime: Int
    fun resumePlayback()
    fun pausePlayback()
    fun stopPlayback()
    fun forward()
    fun rewind()
    fun setPlaybackListener(listener: MediaService.IPlaybackListener?)
}

/**
 * Service for managing media playback with MediaPlayer.
 * Implements playback controls, seeking, and listener notifications; [PlaybackController]
 * keeps every MediaPlayer call valid for the player's state.
 *
 * While an episode plays, the service is a started foreground service with a media
 * notification and an active [MediaSession], so playback survives leaving the app and the
 * system's media controls work. It holds audio focus while playing and pauses when
 * headphones are unplugged.
 *
 * The episode's title shows in the notification and the session. Its position is saved under
 * the episode's key (on pause, stop, every [SAVE_INTERVAL_MS] while playing, and when the
 * service ends) and a later play of the same episode starts there.
 */
class MediaService : Service(), IMediaService {

    /**
     * Interface for playback lifecycle callbacks.
     */
    interface IPlaybackListener {
        fun onStartPlayback()
        fun onStopPlayback()
        fun onCompletion()
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AUDIO_ATTRIBUTES)
            // Spoken audio: pause for a navigation prompt rather than talk under it.
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change -> onAudioFocusChange(change) }, mainHandler)
            .build()
    }

    private val audioFocus = object : AudioFocus {
        override fun request() =
            audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        override fun abandon() {
            audioManager.abandonAudioFocusRequest(focusRequest)
        }
    }

    // Created on first use, so a bind and unbind without playback never builds a MediaPlayer.
    private val controllerDelegate = lazy {
        val player = MediaPlayer()
        // Keeps the CPU awake while streaming with the screen off; WAKE_LOCK is declared for this.
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
        PlaybackController(MediaPlayerEngine(this, player), audioFocus) { message, throwable ->
            AppLogger.error(TAG, message, throwable)
        }.also { controller ->
            controller.listener = serviceListener
            player.setOnPreparedListener { controller.onPrepared() }
            player.setOnCompletionListener { controller.onCompletion() }
            player.setOnErrorListener { _, what, extra -> controller.onError(what, extra) }
        }
    }
    private val controller by controllerDelegate
    private var playbackListener: IPlaybackListener? = null
    private val binder = MediaServiceBinder(this)

    private val sessionDelegate = lazy {
        MediaSession(this, TAG).apply { setCallback(sessionCallback, mainHandler) }
    }
    private val session by sessionDelegate
    private var isForeground = false
    private var noisyReceiverRegistered = false

    private val positions: PlaybackPositions by lazy { (application as SmodrApplication).container.playbackPositions }

    /** The loaded episode's key for saved positions; null for a bare URL. */
    private var episodeKey: String? = null
    private var episodeUrl: Uri? = null

    /** The loaded episode's title, for the notification, the session and the player bar. */
    var episodeTitle: String? = null
        private set
    private var podcastTitle: String? = null

    /** The podcast's artwork for the notification and the session, once it has loaded. */
    private var artworkUrl: String? = null
    private var artwork: Bitmap? = null
    private var artworkJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val artworkLoader by lazy { ArtworkLoader(RetrofitClient.okHttpClient) }

    /** Saves the position every so often while playing, so a killed process loses little. */
    private val saveTicker = object : Runnable {
        override fun run() {
            savePosition()
            mainHandler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    /**
     * Ends the paused spell in the foreground (see [PAUSED_FOREGROUND_MS]): the notification
     * stays, but Android may now stop the service, and the session and notification go with it.
     */
    private val leaveForegroundWhilePaused = Runnable {
        leaveForegroundPending = false
        if (isForeground && !isPlaying && !controller.isStarting && !controller.isWaitingForFocus) {
            stopForeground(STOP_FOREGROUND_DETACH)
            isForeground = false
        }
    }
    private var leaveForegroundPending = false

    /** Headphones unplugged or a Bluetooth headset disconnected: don't carry on out of the speaker. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pausePlayback()
        }
    }

    /** Keeps the service's own state (foreground, session, receivers) in step, then tells the UI. */
    private val serviceListener = object : IPlaybackListener {
        override fun onStartPlayback() {
            setNoisyReceiverRegistered(true)
            mainHandler.removeCallbacks(saveTicker)
            mainHandler.postDelayed(saveTicker, SAVE_INTERVAL_MS)
            publishState()
            playbackListener?.onStartPlayback()
        }

        override fun onStopPlayback() {
            setNoisyReceiverRegistered(false)
            mainHandler.removeCallbacks(saveTicker)
            savePosition()
            publishState()
            playbackListener?.onStopPlayback()
        }

        override fun onCompletion() {
            setNoisyReceiverRegistered(false)
            mainHandler.removeCallbacks(saveTicker)
            episodeKey?.let { positions.clear(it) }
            publishState()
            playbackListener?.onCompletion()
        }
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() = resumePlayback()
        override fun onPause() = pausePlayback()
        override fun onStop() = stopPlayback()
        override fun onFastForward() = forward()
        override fun onRewind() = rewind()
        override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
    }

    /**
     * Not an inner class: the system keeps the binder alive after the service is destroyed
     * (until the remote side lets go), and an inner binder kept the whole service with it.
     * LeakCanary reported that on every app exit.
     */
    class MediaServiceBinder(service: MediaService) : Binder() {
        var service: MediaService? = service
            private set

        internal fun clear() {
            service = null
        }
    }

    override val currentTime: Int
        get() = if (controllerDelegate.isInitialized()) controller.currentPosition else 0

    override val remainingTime: Int
        get() = (duration - currentTime).coerceAtLeast(0)

    /** Whether an episode is loaded (playing or not), so the player UI has something to show. */
    val hasEpisode: Boolean
        get() = controllerDelegate.isInitialized() && controller.hasEpisode

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PLAY) {
            startPlayback(
                url = intent.getStringExtra(INTENT_EPISODE_URL)?.toUri(),
                key = intent.getStringExtra(INTENT_EPISODE_KEY),
                title = intent.getStringExtra(INTENT_EPISODE_TITLE),
                podcast = intent.getStringExtra(INTENT_PODCAST_TITLE),
                artworkUrl = intent.getStringExtra(INTENT_ARTWORK_URL),
            )
        } else {
            handleAction(intent?.action)
        }
        // Not sticky or redelivered: after the process dies, the system used to restart the
        // service and replay every command it had ever received, so an episode started over
        // from the beginning in the background with nothing on screen.
        return START_NOT_STICKY
    }

    private fun handleAction(action: String?) {
        when (action) {
            ACTION_PAUSE -> pausePlayback()
            ACTION_RESUME -> resumePlayback()
            ACTION_STOP -> stopPlayback()
            ACTION_FORWARD -> forward()
            ACTION_REWIND -> rewind()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        mainHandler.removeCallbacks(saveTicker)
        cancelLeaveForeground()
        savePosition()
        if (controllerDelegate.isInitialized()) {
            // The service is going away: nothing left to publish or tell.
            controller.listener = null
            controller.release()
        }
        setNoisyReceiverRegistered(false)
        if (sessionDelegate.isInitialized()) session.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        playbackListener = null
        binder.clear()
        super.onDestroy()
    }

    // IMediaService Implementation

    override val isPlaying: Boolean
        get() = controllerDelegate.isInitialized() && controller.isPlaying

    override val duration: Int
        get() = if (controllerDelegate.isInitialized()) controller.duration else 0

    override fun seekTo(milliseconds: Int) {
        controller.seekTo(milliseconds)
        savePosition()
        publishState()
    }

    override fun resumePlayback() {
        val key = episodeKey
        val url = episodeUrl
        if (key != null && url != null && controller.state == PlaybackController.State.STOPPED) {
            // A stopped player would start over: load it again from where it was left.
            controller.play(url, startAt = positions.resumePosition(key))
        } else {
            controller.resume()
        }
        // A reload (after a stop or a dropped connection) loads first: foreground meanwhile.
        if (controller.isStarting) publishState()
    }

    override fun pausePlayback() = controller.pause()

    override fun stopPlayback() {
        // Before stopping: a stopped player can't report where it was.
        savePosition()
        controller.stop()
    }

    override fun forward() {
        controller.forward()
        savePosition()
        publishState()
    }

    override fun rewind() {
        controller.rewind()
        savePosition()
        publishState()
    }

    override fun setPlaybackListener(listener: IPlaybackListener?) {
        playbackListener = listener
    }

    /**
     * Plays an episode from the given URL, from its saved position when it has one.
     * Choosing the episode that is already loaded resumes it instead of loading it again.
     *
     * @param url The URI of the media to play
     * @param key The episode's key for saved positions; null to keep none
     * @param title The episode's title for the notification and the session
     * @param podcast The podcast's title, shown with it
     * @param artworkUrl The podcast's artwork, shown with them once it has loaded
     */
    fun startPlayback(
        url: Uri?,
        key: String? = null,
        title: String? = null,
        podcast: String? = null,
        artworkUrl: String? = null,
    ) {
        url ?: return
        if (key != null && key == episodeKey && hasEpisode) {
            if (!isPlaying) resumePlayback()
            return
        }
        // The episode being replaced keeps its place.
        savePosition()
        episodeKey = key
        episodeUrl = url
        episodeTitle = title
        podcastTitle = podcast
        loadArtwork(artworkUrl)
        controller.play(url, startAt = key?.let { positions.resumePosition(it) } ?: 0)
        // Into the foreground while it loads, so audio focus is still granted if the listener
        // leaves the app or locks the phone before it has.
        publishState()
    }

    /** Loads [url] in the background (unless it is already loaded) and shows it when it arrives. */
    private fun loadArtwork(url: String?) {
        if (url == artworkUrl) return
        artworkJob?.cancel()
        artworkUrl = url
        artwork = null
        url ?: return
        artworkJob = scope.launch {
            val bitmap = withContext(Dispatchers.IO) { artworkLoader.load(url) }
            if (bitmap == null || artworkUrl != url) return@launch
            artwork = bitmap
            if (hasEpisode) publishState()
        }
    }

    private fun savePosition() {
        val key = episodeKey ?: return
        if (!controllerDelegate.isInitialized()) return
        val position = controller.savablePosition ?: return
        positions.save(key, position, controller.duration)
    }

    private fun onAudioFocusChange(change: Int) {
        if (!controllerDelegate.isInitialized()) return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> controller.onAudioFocusGained()
            AudioManager.AUDIOFOCUS_LOSS -> controller.onAudioFocusLost(transient = false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            -> controller.onAudioFocusLost(transient = true)
        }
    }

    private fun setNoisyReceiverRegistered(register: Boolean) {
        if (register == noisyReceiverRegistered) return
        if (register) {
            registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)
        } else {
            unregisterReceiver(noisyReceiver)
        }
        noisyReceiverRegistered = register
    }

    /** Updates the media session and the notification, and the foreground state with them. */
    private fun publishState() {
        if (!controllerDelegate.isInitialized()) return
        val playing = controller.isPlaying
        val starting = controller.isStarting
        val state = when {
            playing -> PlaybackState.STATE_PLAYING
            starting -> PlaybackState.STATE_BUFFERING
            controller.hasEpisode && controller.state != PlaybackController.State.STOPPED -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        // Seeking with nothing loaded: no session or notification to start.
        if (state == PlaybackState.STATE_STOPPED && !sessionDelegate.isInitialized()) return
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(SESSION_ACTIONS)
                .setState(state, controller.currentPosition.toLong(), if (playing) 1f else 0f)
                .build(),
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, displayTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, displaySubtitle)
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, episodeKey)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, controller.duration.coerceAtLeast(0).toLong())
                .apply { artwork?.let { putBitmap(MediaMetadata.METADATA_KEY_ART, it) } }
                .build(),
        )
        session.isActive = state != PlaybackState.STATE_STOPPED
        when {
            // Stays in the foreground through a call: resuming afterwards happens in the
            // background, where starting a foreground service again isn't allowed.
            // Loading to play: in the foreground before audio focus is asked for (Android 17
            // refuses it to background apps), with a pause button to call it off.
            playing || starting || controller.isWaitingForFocus -> {
                cancelLeaveForeground()
                startForegroundPlayback(playing || starting)
            }
            state == PlaybackState.STATE_PAUSED -> {
                // Paused: the notification stays so playback can resume from it, and so does the
                // service, in the foreground for PAUSED_FOREGROUND_MS. Out of the foreground,
                // Android stopped it about a minute after a pause in the background (70 s on a
                // Pixel 10), taking the session and the notification along: the lock screen,
                // headphones and the notification could no longer resume the episode.
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(false))
                if (isForeground && !leaveForegroundPending) {
                    leaveForegroundPending = true
                    mainHandler.postDelayed(leaveForegroundWhilePaused, PAUSED_FOREGROUND_MS)
                }
            }
            else -> {
                cancelLeaveForeground()
                stopForeground(STOP_FOREGROUND_REMOVE)
                isForeground = false
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                // Still bound while the app is open; this ends the service once it isn't.
                stopSelf()
            }
        }
    }

    private fun cancelLeaveForeground() {
        leaveForegroundPending = false
        mainHandler.removeCallbacks(leaveForegroundWhilePaused)
    }

    private fun startForegroundPlayback(playing: Boolean) {
        val notification = buildNotification(playing)
        if (isForeground) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
            return
        }
        try {
            // Started as well as bound, so playback outlives the activity's binding.
            startForegroundService(Intent(this, MediaService::class.java))
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            isForeground = true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: resumed from the background without
            // an exemption. Keep playing; the system may stop the service later.
            AppLogger.error(TAG, "Could not start the playback service in the foreground", e)
        }
    }

    private fun buildNotification(playing: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.playback_channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val openApp = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val toggle = if (playing) {
            action(R.drawable.ic_round_pause_24, R.string.pause, ACTION_PAUSE)
        } else {
            action(R.drawable.ic_round_play_arrow_24, R.string.play, ACTION_RESUME)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_round_play_arrow_24)
            .setContentTitle(displayTitle)
            .setContentText(displaySubtitle)
            .setLargeIcon(artwork)
            .setContentIntent(openApp)
            .setDeleteIntent(serviceIntent(ACTION_STOP))
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(action(R.drawable.ic_baseline_replay_30_24, R.string.replay_30_seconds, ACTION_REWIND))
            .addAction(toggle)
            .addAction(action(R.drawable.ic_round_forward_30_24, R.string.forward_30_seconds, ACTION_FORWARD))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }

    private val displayTitle: String
        get() = episodeTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)

    private val displaySubtitle: String
        get() = podcastTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)

    private fun action(icon: Int, title: Int, action: String) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(title), serviceIntent(action)).build()

    private fun serviceIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, MediaService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )

    companion object {
        const val SEEK_INTERVAL = 30_000 // 30 seconds in milliseconds
        const val INTENT_EPISODE_URL = "intent_episode_url"
        const val INTENT_EPISODE_KEY = "intent_episode_key"
        const val INTENT_EPISODE_TITLE = "intent_episode_title"
        const val INTENT_PODCAST_TITLE = "intent_podcast_title"
        const val INTENT_ARTWORK_URL = "intent_artwork_url"
        const val SAVE_INTERVAL_MS = 10_000L

        /**
         * How long a paused episode keeps the service in the foreground, so it can be resumed
         * from the notification, the lock screen or headphones (Media3 keeps the same 10 minutes).
         */
        const val PAUSED_FOREGROUND_MS = 10 * 60_000L
        const val ACTION_PLAY = "com.kevintcoughlin.smodr.app.PLAY"
        const val ACTION_PAUSE = "com.kevintcoughlin.smodr.app.PAUSE"
        const val ACTION_RESUME = "com.kevintcoughlin.smodr.app.RESUME"
        const val ACTION_STOP = "com.kevintcoughlin.smodr.app.STOP"
        const val ACTION_FORWARD = "com.kevintcoughlin.smodr.app.FORWARD"
        const val ACTION_REWIND = "com.kevintcoughlin.smodr.app.REWIND"
        private const val TAG = "MediaService"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        private const val SESSION_ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_REWIND or
            PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_SEEK_TO

        /** Spoken-word media; without these the player reported USAGE_UNKNOWN to the system. */
        internal val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

/** [PlayerEngine] over a real [MediaPlayer]. */
private class MediaPlayerEngine(
    private val context: Context,
    private val player: MediaPlayer,
) : PlayerEngine<Uri> {
    override fun setDataSource(source: Uri) {
        // Valid only in Idle, which is where setDataSource is called (after every reset).
        player.setAudioAttributes(MediaService.AUDIO_ATTRIBUTES)
        if (opensDirectly(source.scheme)) {
            // The Context overload asks ContentResolver first, and MediaPlayer logs that failure
            // with the whole URL ("No content provider: https://…?token=…"): a listener's key in
            // logcat. The path overload goes straight to the HTTP data source.
            player.setDataSource(source.toString())
        } else {
            player.setDataSource(context, source)
        }
    }
    override fun prepareAsync() = player.prepareAsync()
    override fun start() = player.start()
    override fun pause() = player.pause()
    override fun stop() = player.stop()
    override fun reset() = player.reset()
    override fun release() = player.release()
    override fun seekTo(milliseconds: Int) = player.seekTo(milliseconds)
    override val currentPosition: Int get() = player.currentPosition
    override val duration: Int get() = player.duration
}

/**
 * Whether MediaPlayer should be given a URL of this [scheme] as a plain path rather than a
 * Uri with a Context: web addresses, which no content provider serves.
 */
internal fun opensDirectly(scheme: String?): Boolean =
    scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true)
