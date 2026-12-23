package expo.modules.blueskyvideo

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.video.ProgressTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

@UnstableApi
class BlueskyVideoView(
    context: Context,
    appContext: AppContext,
) : ExpoView(context, appContext) {
    private var playerScope: CoroutineScope? = null

    private val playerView: PlayerView
    var player: ExoPlayer? = null

    private var progressTracker: ProgressTracker? = null
    private var isRecoveringFromBackground = false
    private var resumeOnForeground = false

    // Whether the player has yet to start for the first time. Later STATE_READY changes, e.g. after
    // a stall, must not start a video that the user paused.
    private var isAwaitingFirstStart = false
    private var savedPosition: Long = 0L

    var url: Uri? = null
    var autoplay = false
    var beginMuted = true
    var ignoreAutoplay = false
    var loop = true
        set(value) {
            field = value
            this.player?.repeatMode = if (value) ExoPlayer.REPEAT_MODE_ALL else ExoPlayer.REPEAT_MODE_OFF
        }

    var isFullscreen: Boolean = false
        private set(value) {
            field = value
            // The inline PlayerView has no controller (see bluesky_video_player_content.xml), and
            // setUseController(true) throws without one. Fullscreen playback uses
            // FullscreenActivity's own PlayerView, which has its controls.

            onFullscreenChange(
                mapOf(
                    "isFullscreen" to value,
                )
            )
        }

    private var isPlaying: Boolean = false
        set(value) {
            field = value
            onStatusChange(
                mapOf(
                    "status" to if (value) "playing" else "paused",
                ),
            )
        }

    private var isMuted: Boolean = true
        set(value) {
            field = value
            onMutedChange(
                mapOf(
                    "isMuted" to value,
                ),
            )
        }

    private var isLoading: Boolean = false
        set(value) {
            field = value
            onLoadingChange(
                mapOf(
                    "isLoading" to value,
                ),
            )
        }

    private var isViewActive: Boolean = false
        set(value) {
            field = value
            onActiveChange(
                mapOf(
                    "isActive" to value,
                ),
            )
        }

    var forceTakeover: Boolean = false
        set(value) {
            if (value == field) {
                return
            }

            field = value
            if (value) {
                ViewManager.setActiveView(this)
            }
        }

    private val onActiveChange by EventDispatcher()
    private val onLoadingChange by EventDispatcher()
    private val onMutedChange by EventDispatcher()
    private val onPlayerPress by EventDispatcher()
    private val onStatusChange by EventDispatcher()
    private val onTimeRemainingChange by EventDispatcher()
    private val onFullscreenChange by EventDispatcher()
    private val onError by EventDispatcher()

    private var enteredFullscreenMuteState = true

    init {
        val playerView =
            (LayoutInflater.from(context).inflate(R.layout.bluesky_video_player, this, false) as PlayerView).apply {
                setBackgroundColor(Color.BLACK)
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                useController = false
                setOnClickListener { _ ->
                    onPlayerPress(mapOf())
                }
            }
        this.addView(
            playerView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        this.playerView = playerView

        // A SurfaceView is a separate surface layer that has to be repositioned on every frame
        // while the feed scrolls, even when nothing plays in it. Keep it gone until a player is
        // attached; inactive videos are covered by their thumbnail anyway.
        playerView.videoSurfaceView?.visibility = View.GONE

        // Child views are detached before their parents, so the SurfaceView is torn down before
        // onDetachedFromWindow runs here, and its surfaceDestroyed callback makes a still-live
        // player block the main thread until the playback thread lets go of the surface. This
        // callback is registered before any player's own (they are called in order), so the
        // player is already released by the time its callback runs.
        (playerView.videoSurfaceView as? SurfaceView)?.holder?.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    // Still visible in a foreground app means the surface is going away because
                    // the view is being detached, not because it or the window got hidden. A
                    // hidden view keeps its player, e.g. to resume when the app returns.
                    if (!ViewManager.isAppBackgrounded && isShown && windowVisibility == View.VISIBLE) {
                        destroy(surfaceIsGoingAway = true)
                    }
                }
            },
        )
    }

    // Lifecycle

    private fun setup() {
        // We shouldn't encounter this scenario, but would rather be safe than sorry here and just
        // skip setup if we do.
        if (this.player != null) {
            return
        }

        this.isLoading = true
        this.isAwaitingFirstStart = true

        val player = this.createExoPlayer()
        this.player = player
        this.playerView.videoSurfaceView?.visibility = View.VISIBLE
        this.playerView.player = player

        val playerScope = CoroutineScope(Job() + Dispatchers.Main)
        playerScope.launch {
            val mediaItem = createMediaItem()
            player.setMediaItem(mediaItem)
            player.prepare()
        }
        this.playerScope = playerScope
    }

    /**
     * `release()` does not wait for the playback thread (see `releaseTimeoutMs` in
     * `createExoPlayer`), because waiting blocks the main thread for as long as the playback
     * thread is busy, e.g. creating codecs, which stalled feed scrolling by 40-130 ms per video.
     *
     * When the view stays attached, the surface is handed back synchronously first, so a player
     * created right after this one can attach to the same surface.
     */
    private fun destroy(surfaceIsGoingAway: Boolean = false) {
        val player = this.player ?: return

        this.isLoading = false
        this.ignoreAutoplay = false
        this.isRecoveringFromBackground = false

        this.pause()

        // Only an unmuted player holds audio focus. Give it back so other apps can resume.
        if (player.volume > 0f) {
            BlueskyVideoModule.audioFocusManager.abandonAudioFocus()
        }

        if (!surfaceIsGoingAway) {
            player.clearVideoSurface()
        }
        // A release that doesn't wait is reported to listeners as a timeout error, which would
        // reach JS as a playback failure.
        player.removeListener(this.playerListener)
        player.release()
        this.player = null
        this.playerView.player = null
        this.playerScope?.cancel()
        this.playerScope = null
        if (!surfaceIsGoingAway) {
            // Hiding the surface runs the surfaceDestroyed callback from init, which is a no-op
            // now that there is no player.
            this.playerView.videoSurfaceView?.visibility = View.GONE
        }
    }

    internal fun onAppBackgrounded() {
        if (this.isFullscreen) return
        val player = this.player ?: return
        val isStarting = this.isAwaitingFirstStart && (this.autoplay || this.ignoreAutoplay)
        val isStillRecovering = this.isRecoveringFromBackground && this.resumeOnForeground
        this.resumeOnForeground = player.playWhenReady || isStarting || isStillRecovering
        this.savedPosition = player.currentPosition
        this.pause()
        this.mute()
        player.stop()
    }

    internal fun onAppForegrounded() {
        if (this.isFullscreen) return
        val player = this.player ?: return
        if (player.playbackState == Player.STATE_IDLE) {
            this.isLoading = true
            this.isRecoveringFromBackground = true
            this.isAwaitingFirstStart = false

            val listener = object : Player.Listener {
                private fun cleanup() {
                    player.removeListener(this)
                    this@BlueskyVideoView.isRecoveringFromBackground = false
                    this@BlueskyVideoView.isLoading = false
                }

                override fun onRenderedFirstFrame() {
                    cleanup()
                    if (this@BlueskyVideoView.resumeOnForeground) {
                        this@BlueskyVideoView.play()
                        if (!this@BlueskyVideoView.beginMuted) {
                            this@BlueskyVideoView.unmute()
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    cleanup()
                }
            }
            player.addListener(listener)
            player.prepare()
            if (this.savedPosition > 0) {
                player.seekTo(this.savedPosition)
                this.savedPosition = 0L
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewManager.addView(this)
    }

    override fun onDetachedFromWindow() {
        // The player is normally released already, by the surfaceDestroyed callback set up in init.
        // removeView deactivates this view, which would otherwise release it the blocking way.
        this.destroy(surfaceIsGoingAway = true)
        ViewManager.removeView(this)
        super.onDetachedFromWindow()
    }

    // Controls

    private fun play() {
        // With loop off the player sits in STATE_ENDED, where play() does nothing.
        if (this.player?.playbackState == ExoPlayer.STATE_ENDED) {
            this.player?.seekTo(0)
        }
        this.isPlaying = true
        this.player?.play()
    }

    private fun pause() {
        this.isPlaying = false
        this.player?.pause()
    }

    fun togglePlayback() {
        if (this.isPlaying) {
            this.pause()
        } else {
            if (this.player == null) {
                ViewManager.setActiveView(this)
                this.ignoreAutoplay = true
                this.setup()
            } else {
                this.play()
            }
        }
    }

    fun mute() {
        this.player?.volume = 0f
        this.isMuted = true
        BlueskyVideoModule.audioFocusManager.abandonAudioFocus()
    }

    private fun unmute() {
        BlueskyVideoModule.audioFocusManager.requestAudioFocus()
        this.player?.volume = 1f
        this.isMuted = false
    }

    fun toggleMuted() {
        if (this.isMuted) {
            this.unmute()
        } else {
            this.mute()
        }
    }

    // Fullscreen handling

    fun enterFullscreen(keepDisplayOn: Boolean) {
        val currentActivity = this.appContext.currentActivity ?: return

        this.enteredFullscreenMuteState = this.isMuted

        // We always want to start with unmuted state and playing. Fire those from here so the
        // event dispatcher gets called
        this.unmute()
        if (!this.isPlaying) {
            this.play()
        }

        // Remove the player from this view, but don't null the player!
        this.playerView.player = null

        // create the intent and give it a view
        val intent = Intent(context, FullscreenActivity::class.java)
        intent.putExtra("keepDisplayOn", keepDisplayOn)
        FullscreenActivity.asscVideoView = WeakReference(this)

        // fire the fullscreen event and launch the intent
        this.isFullscreen = true
        currentActivity.startActivity(intent)
    }

    fun onExitFullscreen() {
        this.isFullscreen = false
        if (this.enteredFullscreenMuteState) {
            this.mute()
        }

        // Restore the player to this view
        this.playerView.player = this.player

        // Only pause if autoplay is false, otherwise keep playing
        if (!this.autoplay && this.isPlaying) {
            this.pause()
        }

        // Restore progress tracker now that playerView has a player again
        if (this.player?.isPlaying == true) {
            this.addProgressTracker()
        }
    }

    // Visibility

    fun setIsCurrentlyActive(isActive: Boolean): Boolean {
        if (this.isFullscreen) {
            return false
        }

        this.isViewActive = isActive
        if (isActive) {
            if (this.autoplay || this.forceTakeover) {
                this.setup()
            }
        } else {
            this.destroy()
        }
        return true
    }

    // Visibility

    fun getPositionOnScreen(): Rect? {
        if (!this.isShown) {
            return null
        }

        val screenPosition = intArrayOf(0, 0)
        this.getLocationInWindow(screenPosition)
        return Rect(
            screenPosition[0],
            screenPosition[1],
            screenPosition[0] + this.width,
            screenPosition[1] + this.height,
        )
    }

    fun isViewableEnough(): Boolean {
        if (!this.isShown) {
            return false
        }
        // Clipped by every ancestor, so a view on an adjacent (attached but
        // offscreen) pager page counts as not visible.
        val visibleRect = Rect()
        if (!this.getGlobalVisibleRect(visibleRect)) {
            return false
        }
        val visibleArea = visibleRect.width() * visibleRect.height()
        val totalArea = this.width * this.height
        return totalArea > 0 && visibleArea >= 0.5 * totalArea
    }

    // Setup helpers

    private suspend fun createMediaItem(): MediaItem =
        withContext(Dispatchers.IO) {
            MediaItem
                .Builder()
                .setUri(url.toString())
                .build()
        }

    private val playerListener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                super.onPlaybackStateChanged(playbackState)
                when (playbackState) {
                    ExoPlayer.STATE_READY -> {
                        val view = this@BlueskyVideoView
                        if (
                            view.isAwaitingFirstStart &&
                            !view.isRecoveringFromBackground &&
                            (view.autoplay || view.ignoreAutoplay)
                        ) {
                            view.isAwaitingFirstStart = false
                            view.isLoading = false
                            view.play()
                            if (!view.beginMuted) {
                                view.unmute()
                            }
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val view = this@BlueskyVideoView
                if (view.isPlaying != isPlaying) {
                    view.isPlaying = isPlaying
                }
                if (isPlaying) {
                    view.addProgressTracker()
                } else {
                    view.removeProgressTracker()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val view = this@BlueskyVideoView
                view.isLoading = false
                view.onError(
                    buildMap {
                        put("error", "Failed to load video")
                        error.message?.let { put("errorDescription", it) }
                        put("errorCode", error.errorCode)
                        put("errorCodeName", error.errorCodeName)
                        // ERROR_CODE_IO_BAD_HTTP_STATUS doesn't say which status
                        (error.cause as? HttpDataSource.InvalidResponseCodeException)?.let {
                            put("httpResponseCode", it.responseCode)
                        }
                    },
                )
            }
        }

    private fun createExoPlayer(): ExoPlayer =
        ExoPlayer
            .Builder(context)
            .apply {
                setLooper(context.mainLooper)
                // Make release() asynchronous, see destroy().
                setReleaseTimeoutMs(0)
                setSeekForwardIncrementMs(5000)
                setSeekBackIncrementMs(5000)
            }.build()
            .apply {
                repeatMode = if (this@BlueskyVideoView.loop) ExoPlayer.REPEAT_MODE_ALL else ExoPlayer.REPEAT_MODE_OFF
                playWhenReady = false
                volume = 0f
                addListener(playerListener)
            }

    private fun addProgressTracker() {
        // Remove any existing tracker first to prevent multiple timers
        this.removeProgressTracker()

        val player = this.player ?: return
        this.progressTracker = ProgressTracker(player, onTimeRemainingChange)
    }

    private fun removeProgressTracker() {
        this.progressTracker?.remove()
        this.progressTracker = null
    }

    // Layout Hack
    // Code is borrowed from expo-video, which borrows it from react native...
    // https://github.com/expo/expo/blob/f81c18237c3cd5f0aa2b4db31fdf5b865281cb71/packages/expo-video/android/src/main/java/expo/modules/video/VideoView.kt#L125
    // https://github.com/facebook/react-native/blob/d19afc73f5048f81656d0b4424232ce6d69a6368/ReactAndroid/src/main/java/com/facebook/react/views/toolbar/ReactToolbar.java#L166
    //
    // Essentially, the resize mode does not work without this hack, and will sometimes simply show
    // the video in a poorly scaled way.
    private val mLayoutRunnable =
        Runnable {
            measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
            )
            layout(left, top, right, bottom)
        }

    override fun requestLayout() {
        super.requestLayout()
        post(mLayoutRunnable)
    }
}
