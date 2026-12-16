package com.kevintcoughlin.smodr.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import androidx.core.net.toUri
import com.kevintcoughlin.smodr.AppLogger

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

    // Created on first use, so a bind and unbind without playback never builds a MediaPlayer.
    private val controllerDelegate = lazy {
        val player = MediaPlayer()
        PlaybackController(MediaPlayerEngine(this, player)) { message, throwable ->
            AppLogger.error(TAG, message, throwable)
        }.also { controller ->
            controller.listener = playbackListener
            player.setOnPreparedListener { controller.onPrepared() }
            player.setOnCompletionListener { controller.onCompletion() }
            player.setOnErrorListener { _, what, extra -> controller.onError(what, extra) }
        }
    }
    private val controller by controllerDelegate
    private var playbackListener: IPlaybackListener? = null
    private val binder = MediaServiceBinder(this)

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

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(INTENT_EPISODE_URL)?.toUri()
        handleAction(intent?.action, url)
        return START_REDELIVER_INTENT
    }

    private fun handleAction(action: String?, url: Uri?) {
        when (action) {
            ACTION_PAUSE -> pausePlayback()
            ACTION_PLAY -> startPlayback(url)
            ACTION_RESUME -> resumePlayback()
            ACTION_STOP -> stopPlayback()
            ACTION_FORWARD -> forward()
            ACTION_REWIND -> rewind()
        }
    }

    override fun onDestroy() {
        if (controllerDelegate.isInitialized()) controller.release()
        playbackListener = null
        binder.clear()
        super.onDestroy()
    }

    // IMediaService Implementation

    override val isPlaying: Boolean
        get() = controllerDelegate.isInitialized() && controller.isPlaying

    override val duration: Int
        get() = if (controllerDelegate.isInitialized()) controller.duration else 0

    override fun seekTo(milliseconds: Int) = controller.seekTo(milliseconds)

    override fun resumePlayback() = controller.resume()

    override fun pausePlayback() = controller.pause()

    override fun stopPlayback() = controller.stop()

    override fun forward() = controller.forward()

    override fun rewind() = controller.rewind()

    override fun setPlaybackListener(listener: IPlaybackListener?) {
        playbackListener = listener
        if (controllerDelegate.isInitialized()) controller.listener = listener
    }

    /**
     * Starts playback of media from the given URL.
     *
     * @param url The URI of the media to play
     */
    fun startPlayback(url: Uri?) {
        url ?: return
        controller.play(url)
    }

    companion object {
        const val SEEK_INTERVAL = 30_000 // 30 seconds in milliseconds
        const val INTENT_EPISODE_URL = "intent_episode_url"
        const val ACTION_PLAY = "com.kevintcoughlin.smodr.app.PLAY"
        const val ACTION_PAUSE = "com.kevintcoughlin.smodr.app.PAUSE"
        const val ACTION_RESUME = "com.kevintcoughlin.smodr.app.RESUME"
        const val ACTION_STOP = "com.kevintcoughlin.smodr.app.STOP"
        const val ACTION_FORWARD = "com.kevintcoughlin.smodr.app.FORWARD"
        const val ACTION_REWIND = "com.kevintcoughlin.smodr.app.REWIND"
        private const val TAG = "MediaService"
    }
}

/** [PlayerEngine] over a real [MediaPlayer]. */
private class MediaPlayerEngine(
    private val context: Context,
    private val player: MediaPlayer,
) : PlayerEngine<Uri> {
    override fun setDataSource(source: Uri) = player.setDataSource(context, source)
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
