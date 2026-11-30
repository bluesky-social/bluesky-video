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
import java.lang.ref.WeakReference

@UnstableApi
class BlueskyVideoView(
    context: Context,
    appContext: AppContext,
) : ExpoView(context, appContext) {
    private val playerView: PlayerView

    /**
     * The player this view shows. It comes from [PlayerCache]: either one that was prepared ahead
     * of time for this URL, or one built when the view became active.
     */
    private var cachedPlayer: CachedPlayer? = null
    private var playerListener: Player.Listener? = null

    val player: ExoPlayer?
        get() = cachedPlayer?.player

    internal val hasPlayer: Boolean
        get() = cachedPlayer != null

    private var progressTracker: ProgressTracker? = null
    private var isRecoveringFromBackground = false
    private var savedPosition: Long = 0L

    var url: Uri? = null
        set(value) {
            if (value == field) {
                return
            }
            field = value
            onUrlChanged()
        }

    internal val urlString: String?
        get() = url?.toString()

    var autoplay = false
    var beginMuted = true
    var ignoreAutoplay = false

    /** See `scope` in BlueskyVideo.types.ts. */
    var scope: String = DEFAULT_SCOPE
        set(value) {
            if (value == field) {
                return
            }
            field = value
            if (isAttachedToWindow) {
                ViewManager.updateActiveView()
            }
        }

    // Activation state, owned by ViewManager.

    internal var visibleFraction = 0f
    internal var screenTop = 0
    internal var scrollContainers: List<View> = emptyList()

    /** Tapped or taken over: stays active until it's mostly scrolled away. */
    internal var isStickyActive = false
    internal var wantsTakeover = false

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
            if (value == field) {
                return
            }
            field = value
            onLoadingChange(
                mapOf(
                    "isLoading" to value,
                ),
            )
        }

    /**
     * Playback has started but is waiting for more data. Unlike `isLoading`, this only covers
     * stalls after the video has loaded.
     */
    private var isBuffering: Boolean = false
        set(value) {
            if (value == field) {
                return
            }
            field = value
            onBufferingChange(
                mapOf(
                    "isBuffering" to value,
                ),
            )
        }

    /** The current player has been ready at least once, see `isBuffering`. */
    private var hasBecomeReady = false

    var isViewActive: Boolean = false
        private set

    var forceTakeover: Boolean = false
        set(value) {
            if (value == field) {
                return
            }

            field = value
            if (value) {
                ViewManager.requestTakeover(this)
            } else {
                wantsTakeover = false
            }
        }

    /** Whether becoming active should get a player going. */
    private val shouldSetUpWhenActive: Boolean
        get() = autoplay || forceTakeover || ignoreAutoplay

    /** Whether a ready player should start playing while active. */
    private val shouldPlayWhenReady: Boolean
        get() = autoplay || ignoreAutoplay

    private val onActiveChange by EventDispatcher()
    private val onLoadingChange by EventDispatcher()
    private val onMutedChange by EventDispatcher()
    private val onPlayerPress by EventDispatcher()
    private val onStatusChange by EventDispatcher()
    private val onBufferingChange by EventDispatcher()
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
        // player is already released or parked by the time its callback runs.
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
                        detachPlayer(surfaceIsGoingAway = true)
                    }
                }
            },
        )
    }

    // Lifecycle

    private fun attachPlayer(cached: CachedPlayer) {
        val player = cached.player
        this.cachedPlayer = cached
        this.hasBecomeReady = player.playbackState == Player.STATE_READY

        // Players are silent until an active view unmutes them, like a newly built one.
        player.volume = 0f
        player.setHandleAudioBecomingNoisy(false)

        val listener = this.createPlayerListener()
        player.addListener(listener)
        this.playerListener = listener

        this.playerView.videoSurfaceView?.visibility = View.VISIBLE
        this.playerView.player = player
    }

    /**
     * Gives the player back to [PlayerCache], which parks it (paused, keeping its position and
     * buffer) if its URL is still queued and the budget allows, and releases it otherwise.
     *
     * `release()` does not wait for the playback thread (see `setReleaseTimeoutMs` in
     * [PlayerCache]), because waiting blocks the main thread for as long as the playback thread
     * is busy, e.g. creating codecs, which stalled feed scrolling by 40-130 ms per video.
     *
     * When the view stays attached, the surface is handed back synchronously first, so a player
     * created right after this one can attach to the same surface. Parking has to hand the
     * surface back synchronously too, but a paused player's playback thread has little to do.
     */
    internal fun detachPlayer(
        surfaceIsGoingAway: Boolean = false,
        allowPark: Boolean = true,
    ) {
        val cached = this.stopUsingPlayer() ?: return
        val player = cached.player

        if (allowPark && PlayerCache.shouldKeep(cached, this)) {
            this.playerView.player = null
            if (!surfaceIsGoingAway) {
                this.playerView.videoSurfaceView?.visibility = View.GONE
            }
            PlayerCache.park(cached)
            return
        }

        if (!surfaceIsGoingAway) {
            player.clearVideoSurface()
        }
        PlayerCache.release(cached)
        this.playerView.player = null
        if (!surfaceIsGoingAway) {
            // Hiding the surface runs the surfaceDestroyed callback from init, which is a no-op
            // now that there is no player.
            this.playerView.videoSurfaceView?.visibility = View.GONE
        }
    }

    /** Another view showing this URL became active and takes the player, see [PlayerCache.claim]. */
    internal fun handOverPlayer() {
        this.stopUsingPlayer() ?: return
        this.playerView.player = null
        this.playerView.videoSurfaceView?.visibility = View.GONE
    }

    private fun stopUsingPlayer(): CachedPlayer? {
        val cached = this.cachedPlayer ?: return null
        val player = cached.player

        this.isLoading = false
        this.isBuffering = false
        this.ignoreAutoplay = false

        // Inactive views give back players they never played, which isn't worth an event.
        if (this.isPlaying) {
            this.pause()
        } else {
            player.pause()
        }
        this.silence(player)
        this.removeProgressTracker()
        this.playerListener?.let { player.removeListener(it) }
        this.playerListener = null
        this.cachedPlayer = null
        return cached
    }

    /** The cache evicted this view's player, or it failed while nobody was watching. */
    internal fun dropPlayer() {
        this.detachPlayer(allowPark = false)
        if (this.isViewActive && this.shouldSetUpWhenActive) {
            ViewManager.requestColdStart(this, immediate = false)
        }
    }

    /** A prepared player for this view's URL turned up after the view attached. */
    internal fun adoptPlayer(cached: CachedPlayer) {
        if (this.cachedPlayer != null) {
            return
        }
        this.attachPlayer(cached)
        if (this.isViewActive) {
            ViewManager.cancelColdStart(this)
            this.startPlaybackIfNeeded()
        }
    }

    /** Called by ViewManager once the active view should get a player built from scratch. */
    internal fun startColdPlayer() {
        if (this.cachedPlayer != null || this.url == null || !this.isViewActive) {
            return
        }
        // A prepared player may have turned up while we waited for scrolling to settle.
        val cached = PlayerCache.claim(this, takeFromInactive = true) ?: PlayerCache.createForView(this) ?: return
        this.attachPlayer(cached)
        this.isLoading = true
        this.startPlaybackIfNeeded()
    }

    private fun startPlaybackIfNeeded() {
        if (!this.shouldPlayWhenReady) {
            return
        }
        if (this.hasBecomeReady) {
            this.isLoading = false
            this.play()
            if (!this.beginMuted) {
                this.unmute()
            }
        } else {
            // The player listener starts playback once the player is ready.
            this.isLoading = true
        }
    }

    private fun onUrlChanged() {
        val cached = this.cachedPlayer
        if (cached != null && cached.url != this.urlString) {
            ViewManager.onViewUrlChanged(this)
            this.detachPlayer()
        }
        if (this.isAttachedToWindow && this.cachedPlayer == null) {
            PlayerCache.claim(this)?.let { this.attachPlayer(it) }
            ViewManager.updateActiveView()
        }
    }

    internal fun onAppBackgrounded(): Boolean {
        if (this.isFullscreen) return false
        val player = this.player ?: return false
        val wasPlaying = player.isPlaying
        this.savedPosition = player.currentPosition
        this.pause()
        this.mute()
        player.stop()
        return wasPlaying
    }

    internal fun onAppForegrounded(wasPlaying: Boolean) {
        if (this.isFullscreen) return
        val player = this.player ?: return
        if (player.playbackState == Player.STATE_IDLE) {
            this.isLoading = true
            this.isRecoveringFromBackground = true

            val shouldPlay = wasPlaying || this.autoplay
            val listener = object : Player.Listener {
                private fun cleanup() {
                    player.removeListener(this)
                    this@BlueskyVideoView.isRecoveringFromBackground = false
                    this@BlueskyVideoView.isLoading = false
                }

                override fun onRenderedFirstFrame() {
                    cleanup()
                    if (shouldPlay) {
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
        PlayerCache.initialize(context)
        ViewManager.addView(this)
        // Show a prepared or parked player for this URL right away, paused.
        if (this.cachedPlayer == null) {
            PlayerCache.claim(this)?.let { this.attachPlayer(it) }
        }
        if (this.forceTakeover) {
            ViewManager.requestTakeover(this)
        }
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Views are often attached before React Native lays them out.
        if (this.isAttachedToWindow) {
            ViewManager.updateActiveView()
        }
    }

    override fun onDetachedFromWindow() {
        // The player is normally given back already, by the surfaceDestroyed callback set up in
        // init.
        ViewManager.removeView(this)
        this.isViewActive = false
        this.detachPlayer(surfaceIsGoingAway = true)
        super.onDetachedFromWindow()
    }

    // Controls

    private fun play() {
        // Audio focus is given up when another app takes it, so take it back when resuming with
        // sound. Checks the player rather than isMuted, since a new player always starts silent.
        if ((this.player?.volume ?: 0f) > 0f) {
            BlueskyVideoModule.audioFocusManager.requestAudioFocus()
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
            return
        }
        if (ViewManager.getActiveView() !== this) {
            // Tap override: this view becomes active (and stays so while it's on screen), using
            // its prepared player if it has one.
            this.ignoreAutoplay = true
            ViewManager.setActiveView(this)
        } else if (this.player == null) {
            this.ignoreAutoplay = true
            ViewManager.requestColdStart(this, immediate = true)
        } else {
            this.play()
        }
    }

    fun mute() {
        this.player?.volume = 0f
        this.player?.setHandleAudioBecomingNoisy(false)
        this.isMuted = true
        BlueskyVideoModule.audioFocusManager.abandonAudioFocus()
    }

    private fun unmute() {
        BlueskyVideoModule.audioFocusManager.requestAudioFocus()
        this.player?.volume = 1f
        // Pause when headphones are unplugged rather than playing through the speaker. Muted
        // videos keep playing, since they make no sound either way.
        this.player?.setHandleAudioBecomingNoisy(true)
        this.isMuted = false
    }

    /**
     * Mutes a player this view stops watching without reporting it, as if it were destroyed.
     * An unmuted player holds audio focus, which has to be given back (as on iOS) so other apps
     * can resume.
     */
    private fun silence(player: ExoPlayer) {
        if (player.volume > 0f) {
            BlueskyVideoModule.audioFocusManager.abandonAudioFocus()
        }
        player.volume = 0f
        player.setHandleAudioBecomingNoisy(false)
    }

    /**
     * Another app took audio focus (a call, music, a navigation prompt), so stop playing sound
     * over it, the same way AVPlayer pauses on an audio session interruption on iOS. Muted videos
     * keep playing.
     */
    internal fun onAudioFocusLost() {
        if (!this.isMuted && this.isPlaying) {
            this.pause()
        }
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

        ViewManager.updateActiveView()
    }

    // Visibility

    /**
     * Called by ViewManager. Deactivation pauses right away and keeps the player only if the
     * cache wants it (its URL is queued within budget); otherwise it's released, as before
     * preloading.
     */
    fun setIsCurrentlyActive(isActive: Boolean): Boolean {
        if (this.isFullscreen) {
            return false
        }

        if (isActive) {
            // A prepared player that failed is about to be dropped by PlayerCache; don't wait.
            if (this.cachedPlayer?.player?.playerError != null) {
                this.detachPlayer(allowPark = false)
            }
            if (this.cachedPlayer == null) {
                PlayerCache.claim(this, takeFromInactive = true)?.let { this.attachPlayer(it) }
            }
            val wasPrepared = this.cachedPlayer != null
            PlayerCache.recordActivation(wasPrepared)
            this.isViewActive = true
            this.onActiveChange(
                mapOf(
                    "isActive" to true,
                    "wasPrepared" to wasPrepared,
                ),
            )

            if (wasPrepared) {
                if (this.shouldSetUpWhenActive) {
                    this.startPlaybackIfNeeded()
                }
            } else if (this.shouldSetUpWhenActive) {
                // Built right away when not scrolling, otherwise once the view settles. The
                // thumbnail shows in the meantime.
                ViewManager.requestColdStart(this, immediate = this.ignoreAutoplay)
            }
        } else {
            this.isViewActive = false
            this.onActiveChange(
                mapOf(
                    "isActive" to false,
                ),
            )
            ViewManager.cancelColdStart(this)

            val cached = this.cachedPlayer
            if (cached != null) {
                this.isLoading = false
                this.isBuffering = false
                this.ignoreAutoplay = false
                this.pause()
                this.silence(cached.player)
                if (!PlayerCache.shouldKeep(cached, this)) {
                    this.detachPlayer(allowPark = false)
                }
            }
        }
        return true
    }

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

    // Setup helpers

    private fun createPlayerListener(): Player.Listener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                super.onPlaybackStateChanged(playbackState)
                when (playbackState) {
                    ExoPlayer.STATE_READY -> {
                        val view = this@BlueskyVideoView
                        view.hasBecomeReady = true
                        // Prepared players become ready while their view isn't active; only the
                        // active one plays.
                        if (!view.isRecoveringFromBackground && view.isViewActive && view.shouldPlayWhenReady) {
                            view.isLoading = false
                            view.play()
                            if (!view.beginMuted) {
                                view.unmute()
                            }
                        }
                    }
                }
            }

            override fun onEvents(
                player: Player,
                events: Player.Events,
            ) {
                if (events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    )
                ) {
                    val view = this@BlueskyVideoView
                    view.isBuffering = view.hasBecomeReady &&
                        player.playWhenReady &&
                        player.playbackState == Player.STATE_BUFFERING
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
                // A player failing before its view is active (e.g. a prepared one) is handled
                // quietly by PlayerCache; the view gets a fresh one if it becomes active.
                if (!ViewManager.isPinned(view)) {
                    return
                }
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

    companion object {
        const val DEFAULT_SCOPE = "default"
    }
}
