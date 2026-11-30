package expo.modules.blueskyvideo

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.exoplayer.upstream.Allocator
import kotlin.math.ceil

/**
 * A player owned by [PlayerCache]. While [owner] is set it's attached to that view (`inUse`);
 * otherwise it's `prepared` (never attached) or `parked` (attached before, keeps its position).
 */
@UnstableApi
internal class CachedPlayer(
    val url: String,
    val player: ExoPlayer,
    /**
     * Whether this is the cache's player for [url]. A second view showing the same URL while
     * another holds it gets a private player, which is never parked.
     */
    val isShared: Boolean,
    /** Created ahead of time from the preload queue, not for a view that became active. */
    val wasPrepared: Boolean,
    /** Plays a `DefaultPreloadManager` source, which has to stay registered while it's used. */
    val usesPreloadSource: Boolean,
) {
    var owner: BlueskyVideoView? = null
    var wasAttached = false
    var hasPlayed = false
    var isReleased = false
}

/**
 * One cache of players for the whole app, keyed by URL, filled from the merged preload queues of
 * all scopes as far as [BudgetController] allows. See docs/feed-preloading.md.
 *
 * All players are built from one `DefaultPreloadManager.Builder`, so they share the preload
 * manager's playback thread, load control, bandwidth meter and renderers. Sharing the playback
 * thread is what lets a player take over a source the preload manager has already loaded.
 *
 * Main thread only.
 */
// Only ever holds the application context.
@SuppressLint("StaticFieldLeak")
@UnstableApi
internal object PlayerCache {
    /**
     * ExoPlayer's default buffers 50 s ahead, which downloads most of every video that becomes
     * active in a feed. iOS stops at 5 s (`preferredForwardBufferDuration`), but adaptive track
     * selection only switches to a higher quality with at least 10 s buffered, so keep a bit more
     * than that.
     */
    private const val TARGET_BUFFER_MS = 15_000

    /** Prefetches load the playlists and about one segment. */
    private const val PREFETCH_DURATION_MS = 1_000L

    /** How long to wait before trying deferred setup again while the user scrolls. */
    private const val SCROLL_RETRY_MS = 150L

    private const val MAX_FAILED_URLS = 50

    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    // Preloading

    private var preloadBuilder: DefaultPreloadManager.Builder? = null
    private var preloadManager: DefaultPreloadManager? = null
    private var preloadTrackSelector: DefaultTrackSelector? = null
    private val trackSelectorFactory = RecordingTrackSelectorFactory()
    private val loadControl =
        InactiveBufferLoadControl(
            DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(
                    TARGET_BUFFER_MS,
                    TARGET_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                ).build(),
        )
    private val statusControl = PreloadStatusControl()

    /**
     * A registration's ranking data can't change without dropping what it preloaded, so each URL
     * gets a fixed id instead, and [PreloadStatusControl] maps ids to the current target.
     */
    private class Registration(
        val item: MediaItem,
        val id: Int,
    )

    private val registrations = LinkedHashMap<String, Registration>()
    private var nextRegistrationId = 0

    /** Prefetches that failed, so they aren't retried while they stay queued. */
    private val prefetchFailedUrls = LinkedHashSet<String>()

    // Players

    private val entries = LinkedHashMap<String, CachedPlayer>()
    private val privateEntries = LinkedHashSet<CachedPlayer>()
    private var nextPlayerNumber = 0

    /** URLs whose prepared player failed. They only get a player once they become active. */
    private val failedUrls = LinkedHashSet<String>()

    // Scopes

    private class Scope {
        var queue: List<String> = emptyList()
        var enabled = true
        var insetTopDp = 0.0
        var insetBottomDp = 0.0
        var lastActiveUrl: String? = null

        /**
         * The video someone just watched is the likeliest to come back (back navigation, a
         * lightbox), so it goes first while JS still queues it.
         */
        fun rankedQueue(): List<String> {
            val url = lastActiveUrl
            if (url == null || queue.firstOrNull() == url || url !in queue) {
                return queue
            }
            return listOf(url) + (queue - url)
        }
    }

    private val scopes = LinkedHashMap<String, Scope>()

    // Lifecycle

    /** All of the app's UI is hidden (`TRIM_MEMORY_UI_HIDDEN` or later). */
    private var isUiHidden = false

    private val isHidden: Boolean
        get() = isUiHidden || ViewManager.isAppBackgrounded

    // Stats

    private var preparedHits = 0
    private var coldStarts = 0
    private var wastedPrepares = 0
    private var evictions = 0
    private var decoderFailures = 0

    // Scheduling

    private var applyScheduled = false
    private val applyRunnable =
        Runnable {
            applyScheduled = false
            apply()
        }

    private var setupScheduled = false
    private val setupIdleHandler =
        MessageQueue.IdleHandler {
            setupScheduled = false
            setUpNext()
            false
        }
    private val setupRetryRunnable = Runnable { scheduleSetup() }

    fun initialize(context: Context) {
        if (appContext != null) {
            return
        }
        appContext = context.applicationContext
        BudgetController.onChange = { onBudgetChanged() }
        BudgetController.initialize(context)
        loadControl.inactiveForwardBufferUs = BudgetController.budget.forwardBufferSeconds * 1_000_000L
    }

    // Scopes and queues

    fun setQueue(
        scope: String,
        urls: List<String>,
    ) {
        scopeFor(scope).queue = urls.distinct()
        scheduleApply()
    }

    fun setScopeEnabled(
        scope: String,
        enabled: Boolean,
    ) {
        val state = scopeFor(scope)
        if (state.enabled == enabled) {
            return
        }
        state.enabled = enabled
        ViewManager.onScopeEnabledChanged(scope, enabled)
        scheduleApply()
    }

    fun setScopeInsets(
        scope: String,
        topDp: Double,
        bottomDp: Double,
    ) {
        val state = scopeFor(scope)
        state.insetTopDp = topDp
        state.insetBottomDp = bottomDp
        ViewManager.updateActiveView()
    }

    fun clearScope(scope: String) {
        val removed = scopes.remove(scope) ?: return
        if (!removed.enabled) {
            ViewManager.onScopeEnabledChanged(scope, true)
        } else {
            ViewManager.updateActiveView()
        }
        scheduleApply()
    }

    fun isScopeEnabled(scope: String): Boolean = scopes[scope]?.enabled ?: true

    /** Set on activation, cleared (null) when the view is scrolled away. See [Scope.rankedQueue]. */
    fun setLastActiveUrl(
        scope: String,
        url: String?,
    ) {
        if (url != null || scopes.containsKey(scope)) {
            scopeFor(scope).lastActiveUrl = url
        }
    }

    /** Top and bottom activation insets in dp. */
    fun activationInsets(scope: String): Pair<Double, Double> {
        val state = scopes[scope] ?: return 0.0 to 0.0
        return state.insetTopDp to state.insetBottomDp
    }

    private fun scopeFor(scope: String): Scope = scopes.getOrPut(scope) { Scope() }

    /**
     * Enabled scopes first, interleaved by rank, then disabled scopes the same way. A URL in
     * several queues keeps its best rank.
     */
    private fun mergedQueue(): List<String> {
        val merged = LinkedHashSet<String>()
        for (enabled in listOf(true, false)) {
            val queues = scopes.values.filter { it.enabled == enabled }.map { it.rankedQueue() }
            val longest = queues.maxOfOrNull { it.size } ?: 0
            for (rank in 0 until longest) {
                for (queue in queues) {
                    queue.getOrNull(rank)?.let { merged.add(it) }
                }
            }
        }
        return merged.toList()
    }

    private class Tiers(
        val prepared: List<String>,
        val prefetched: List<String>,
    )

    /**
     * Splits the merged queue into what should have a prepared player and what should only be
     * prefetched. URLs whose shared player an active or fullscreen view holds (or will build) don't
     * count, except for [leavingOwner]'s, which is about to give its player back.
     */
    private fun computeTiers(leavingOwner: BlueskyVideoView? = null): Tiers {
        if (isHidden) {
            return Tiers(emptyList(), emptyList())
        }
        val budget = BudgetController.budget
        val excluded = HashSet<String>()
        for (view in ViewManager.pinnedViews()) {
            val url = view.urlString ?: continue
            if (view === leavingOwner) {
                continue
            }
            // A pinned view playing a private player for this URL leaves the shared one to other
            // views, e.g. the feed's player while a thread shows the same video.
            val shared = entries[url]
            if (shared == null || shared.owner === view) {
                excluded.add(url)
            }
        }
        val prepared = ArrayList<String>(budget.prepared)
        val prefetched = ArrayList<String>(budget.prefetched)
        for (url in mergedQueue()) {
            if (url in excluded) {
                continue
            }
            if (prepared.size < budget.prepared && url !in failedUrls) {
                prepared.add(url)
            } else if (prefetched.size < budget.prefetched) {
                prefetched.add(url)
            } else if (prepared.size >= budget.prepared) {
                break
            }
        }
        return Tiers(prepared, prefetched)
    }

    // Applying the queue

    fun scheduleApply() {
        if (applyScheduled) {
            return
        }
        applyScheduled = true
        mainHandler.post(applyRunnable)
    }

    private fun apply() {
        if (appContext == null) {
            return
        }
        SystemSignals.checkThrottled()

        val hidden = isHidden
        val tiers = computeTiers()

        for (entry in allEntries()) {
            val owner = entry.owner
            if (owner != null && ViewManager.isPinned(owner)) {
                continue
            }
            if (entry.isShared && entry.url in tiers.prepared) {
                continue
            }
            evict(entry, if (hidden) "background" else "budget")
        }

        syncPreloads(tiers)

        if (tiers.prepared.any { entries[it] == null }) {
            scheduleSetup()
        }
    }

    private fun evict(
        entry: CachedPlayer,
        reason: String,
    ) {
        if (entry.isShared) {
            evictions++
        }
        Log.d(LOG_TAG, "evict ${describe(entry.url)} ($reason)")
        val owner = entry.owner
        if (owner != null) {
            owner.dropPlayer()
        } else {
            release(entry)
        }
    }

    /**
     * Keeps the preload manager's entries in line with the queue: URLs that will get a prepared
     * player preload a forward buffer's worth (so setting the player up is quick), prefetched
     * URLs about one segment.
     */
    private fun syncPreloads(tiers: Tiers) {
        val budget = BudgetController.budget
        val desired = LinkedHashMap<String, DefaultPreloadManager.PreloadStatus?>()
        val forwardBuffer =
            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(budget.forwardBufferSeconds * 1_000L)
        val prefetch = DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PREFETCH_DURATION_MS)
        for (url in tiers.prepared) {
            if (entries[url] == null && url !in prefetchFailedUrls) {
                desired[url] = forwardBuffer
            }
        }
        for (url in tiers.prefetched) {
            if (url !in prefetchFailedUrls) {
                desired.putIfAbsent(url, prefetch)
            }
        }
        // A player playing a preloaded source doesn't stop the manager from releasing it, so keep
        // it registered while it's used. The manager doesn't preload sources that players use.
        for (entry in entries.values) {
            if (entry.usesPreloadSource) {
                desired.putIfAbsent(entry.url, null)
            }
        }

        if (desired.isEmpty() && registrations.isEmpty()) {
            return
        }
        val manager = ensurePreloadManager() ?: return

        val removed = registrations.keys.filter { it !in desired }
        for (url in removed) {
            registrations.remove(url)?.let { manager.remove(it.item) }
        }

        val added = ArrayList<Registration>()
        val statuses = HashMap<Int, DefaultPreloadManager.PreloadStatus>()
        for ((url, status) in desired) {
            val registration =
                registrations[url] ?: Registration(MediaItem.fromUri(url), nextRegistrationId++).also {
                    registrations[url] = it
                    added.add(it)
                }
            val target = status ?: statusControl.statuses[registration.id]
            target?.let { statuses[registration.id] = it }
        }

        val changed = removed.isNotEmpty() || added.isNotEmpty() || statuses != statusControl.statuses
        statusControl.statuses = statuses
        for (registration in added) {
            manager.add(registration.item, registration.id)
        }
        if (changed) {
            manager.invalidate()
        }
    }

    private fun onPreloadError(exception: PreloadException) {
        val url = exception.mediaItem.localConfiguration?.uri?.toString() ?: return
        Log.d(LOG_TAG, "prefetch failed ${describe(url)}: ${exception.cause?.message ?: exception.message}")
        prefetchFailedUrls.add(url)
        trim(prefetchFailedUrls)
        if (entries[url]?.usesPreloadSource != true) {
            registrations.remove(url)?.let { preloadManager?.remove(it.item) }
        }
    }

    // Deferred setup

    /**
     * Building a player and creating its codecs costs main thread time, so it waits for the main
     * thread to go idle and for scrolling to stop, and builds one player at a time.
     */
    private fun scheduleSetup() {
        if (setupScheduled) {
            return
        }
        setupScheduled = true
        mainHandler.removeCallbacks(setupRetryRunnable)
        Looper.getMainLooper().queue.addIdleHandler(setupIdleHandler)
    }

    private fun setUpNext() {
        if (appContext == null || isHidden) {
            return
        }
        if (ViewManager.isScrolling()) {
            mainHandler.removeCallbacks(setupRetryRunnable)
            mainHandler.postDelayed(setupRetryRunnable, SCROLL_RETRY_MS)
            return
        }
        val tiers = computeTiers()
        val url = tiers.prepared.firstOrNull { entries[it] == null } ?: return
        val entry = createEntry(url, prepared = true, shared = true) ?: return
        Log.d(
            LOG_TAG,
            "prepare ${describe(url)} (rank ${tiers.prepared.indexOf(url) + 1}/${tiers.prepared.size}, " +
                "${if (entry.usesPreloadSource) "from prefetch" else "from network"})",
        )

        // A view showing this URL takes it right away, so it shows the first frame.
        ViewManager.viewWaitingFor(url)?.let { view ->
            claim(view)?.let { view.adoptPlayer(it) }
        }

        if (tiers.prepared.any { entries[it] == null }) {
            scheduleSetup()
        }
    }

    // Views

    /**
     * Hands [view] the cache's player for its URL, if there is one and nobody else uses it. With
     * [takeFromInactive] (for a view becoming active), a view that holds it without being pinned
     * hands it over, keeping its position.
     */
    fun claim(
        view: BlueskyVideoView,
        takeFromInactive: Boolean = false,
    ): CachedPlayer? {
        val url = view.urlString ?: return null
        val entry = entries[url] ?: return null
        if (entry.isReleased || entry.player.playerError != null) {
            return null
        }
        val owner = entry.owner
        if (owner != null) {
            if (!takeFromInactive || ViewManager.isPinned(owner)) {
                return null
            }
            owner.handOverPlayer()
            Log.d(LOG_TAG, "hand over ${describe(url)}")
        }
        entry.owner = view
        entry.wasAttached = true
        return entry
    }

    fun recordActivation(wasPrepared: Boolean) {
        if (wasPrepared) {
            preparedHits++
        }
    }

    /** A player for a view that became active without a prepared one waiting. */
    fun createForView(view: BlueskyVideoView): CachedPlayer? {
        val url = view.urlString ?: return null
        val shared = entries[url] == null
        val entry = createEntry(url, prepared = false, shared = shared) ?: return null
        entry.owner = view
        entry.wasAttached = true
        coldStarts++
        Log.d(
            LOG_TAG,
            "cold start ${describe(url)} (${if (entry.usesPreloadSource) "from prefetch" else "from network"}" +
                "${if (shared) "" else ", private"})",
        )
        return entry
    }

    /**
     * Whether a player [leavingOwner] is giving back is worth keeping: its URL is queued within
     * the prepared budget.
     */
    fun shouldKeep(
        entry: CachedPlayer,
        leavingOwner: BlueskyVideoView,
    ): Boolean {
        if (!entry.isShared || entry.isReleased || entry.url in failedUrls) {
            return false
        }
        if (!isHidden && entry.url in computeTiers(leavingOwner).prepared) {
            return true
        }
        // Callers release the player when it isn't kept.
        if (entry.hasPlayed) {
            Log.d(LOG_TAG, "release ${describe(entry.url)} (not kept)")
        }
        return false
    }

    /** Called by the owner after detaching the player from its surface. */
    fun park(entry: CachedPlayer) {
        entry.owner = null
        Log.d(LOG_TAG, "park ${describe(entry.url)}")
        scheduleApply()
    }

    /** Releases [entry]'s player. The owner has to detach it from its view first. */
    fun release(entry: CachedPlayer) {
        if (entry.isReleased) {
            return
        }
        entry.isReleased = true
        entry.owner = null
        if (entry.wasPrepared && !entry.hasPlayed) {
            wastedPrepares++
        }
        if (entries[entry.url] === entry) {
            entries.remove(entry.url)
        }
        privateEntries.remove(entry)
        entry.player.release()
        if (entry.usesPreloadSource) {
            scheduleApply()
        }
    }

    // Players

    private fun createEntry(
        url: String,
        prepared: Boolean,
        shared: Boolean,
    ): CachedPlayer? {
        val builder = ensurePreloadBuilder() ?: return null
        val registration = if (shared) registrations[url] else null
        val source: MediaSource? = registration?.let { preloadManager?.getMediaSource(it.item) }
        val player =
            builder.buildExoPlayer(
                ExoPlayer
                    .Builder(appContext!!)
                    .setLooper(Looper.getMainLooper())
                    // Make release() asynchronous, see BlueskyVideoView.detachPlayer().
                    .setReleaseTimeoutMs(0)
                    .setSeekForwardIncrementMs(5000)
                    .setSeekBackIncrementMs(5000)
                    .setName("BlueskyVideo-${nextPlayerNumber++}"),
            )
        player.repeatMode = ExoPlayer.REPEAT_MODE_ALL
        player.playWhenReady = false
        player.volume = 0f

        // Players that start from preloaded media pick the same variant the preload did, or
        // they'd throw it away. Players built from scratch keep today's selection.
        if (prepared || source != null) {
            (player.trackSelector as? DefaultTrackSelector)?.let { capStartSize(it) }
        }

        val entry =
            CachedPlayer(
                url = url,
                player = player,
                isShared = shared,
                wasPrepared = prepared,
                usesPreloadSource = source != null,
            )
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        entry.hasPlayed = true
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val owner = entry.owner
                    // The active view reports its own errors.
                    if (owner != null && ViewManager.isPinned(owner)) {
                        return
                    }
                    // Not from inside the player's own callback.
                    mainHandler.post { onInactivePlayerFailed(entry, error) }
                }
            },
        )
        if (source != null) {
            player.setMediaSource(source)
        } else {
            player.setMediaItem(MediaItem.fromUri(url))
        }
        player.prepare()

        if (shared) {
            entries[url] = entry
        } else {
            privateEntries.add(entry)
        }
        return entry
    }

    /**
     * A player nobody is watching failed. It never reaches `onError`; the URL gets a fresh player
     * if it becomes active. Decoder failures also lower the prepared budget, since they usually
     * mean the device ran out of decoders.
     */
    private fun onInactivePlayerFailed(
        entry: CachedPlayer,
        error: PlaybackException,
    ) {
        if (entry.isReleased) {
            return
        }
        val owner = entry.owner
        val isDecoderFailure = isDecoderFailure(error)
        Log.d(
            LOG_TAG,
            "prepared player failed ${describe(entry.url)}: ${error.errorCodeName}" +
                if (isDecoderFailure) " (decoder)" else "",
        )
        failedUrls.add(entry.url)
        trim(failedUrls)
        if (isDecoderFailure) {
            decoderFailures++
            val preparedCount =
                allEntries().count { other ->
                    val otherOwner = other.owner
                    otherOwner == null || !ViewManager.isPinned(otherOwner)
                }
            BudgetController.recordDecoderFailure(preparedCount)
        }
        // If the owner became active since, dropping the player gets it a fresh one.
        if (owner != null) {
            owner.dropPlayer()
        } else {
            release(entry)
        }
        scheduleApply()
    }

    private fun isDecoderFailure(error: PlaybackException): Boolean {
        when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            -> return true
        }
        if (error is ExoPlaybackException && error.type == ExoPlaybackException.TYPE_RENDERER) {
            return true
        }
        var cause = error.cause
        while (cause != null) {
            if (cause is MediaCodec.CodecException || cause is MediaCodecRenderer.DecoderInitializationException) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    /**
     * Caps the variant to `maxStartHeight` in either orientation, i.e. at most the long side of a
     * 16:9 video of that height. Feed videos are often portrait, where a plain height cap would
     * rule out the 720p variant (720x1280) under a 1080 cap.
     */
    private fun capStartSize(trackSelector: DefaultTrackSelector) {
        val longSide = ceil(BudgetController.budget.maxStartHeight * 16 / 9.0).toInt()
        trackSelector.parameters =
            trackSelector
                .buildUponParameters()
                .setMaxVideoSize(longSide, longSide)
                .build()
    }

    private fun ensurePreloadBuilder(): DefaultPreloadManager.Builder? {
        ensurePreloadManager()
        return preloadBuilder
    }

    private fun ensurePreloadManager(): DefaultPreloadManager? {
        preloadManager?.let { return it }
        val context = appContext ?: return null
        val builder =
            DefaultPreloadManager
                .Builder(context, statusControl)
                .setLoadControl(loadControl)
                // Try another decoder (e.g. a software one) when the preferred one fails to
                // initialize, which happens on devices that run out of hardware decoder instances.
                .setRenderersFactory(DefaultRenderersFactory(context).setEnableDecoderFallback(true))
                .setTrackSelectorFactory(trackSelectorFactory)
        val manager = builder.build()
        preloadTrackSelector = trackSelectorFactory.lastCreated?.also { capStartSize(it) }
        manager.addListener(
            object : PreloadManagerListener {
                override fun onError(exception: PreloadException) {
                    onPreloadError(exception)
                }
            },
        )
        preloadBuilder = builder
        preloadManager = manager
        return manager
    }

    // Lifecycle

    private fun onBudgetChanged() {
        val budget = BudgetController.budget
        loadControl.inactiveForwardBufferUs = budget.forwardBufferSeconds * 1_000_000L
        preloadTrackSelector?.let { capStartSize(it) }
        scheduleApply()
    }

    /** After the active view has handled backgrounding: release everything else. */
    fun onAppBackgrounded() {
        apply()
    }

    fun onAppForegrounded() {
        isUiHidden = false
        scheduleApply()
    }

    fun onUiHidden() {
        if (isUiHidden) {
            return
        }
        isUiHidden = true
        apply()
    }

    /** JS reloaded: its queues and scopes are gone. */
    fun onModuleDestroyed() {
        scopes.clear()
        scheduleApply()
    }

    // Debugging

    fun stateMap(): Map<String, Any?> {
        val all = allEntries()
        val counts =
            mapOf(
                "inUse" to all.count { it.owner != null },
                "prepared" to all.count { it.owner == null && !it.wasAttached },
                "parked" to all.count { it.owner == null && it.wasAttached },
                "prefetched" to registrations.keys.count { entries[it] == null },
            )
        val stats =
            mapOf(
                "preparedHits" to preparedHits,
                "coldStarts" to coldStarts,
                "wastedPrepares" to wastedPrepares,
                "evictions" to evictions,
                "decoderFailures" to decoderFailures,
            )
        return BudgetController.eventBody() +
            mapOf(
                "isDataConstrained" to BudgetController.isDataConstrained,
                "counts" to counts,
                "stats" to stats,
            )
    }

    private fun allEntries(): List<CachedPlayer> = entries.values.toList() + privateEntries.toList()

    private fun trim(set: LinkedHashSet<String>) {
        while (set.size > MAX_FAILED_URLS) {
            set.remove(set.first())
        }
    }

    /** Bluesky's playlists all end in playlist.m3u8, so log the CID before it instead. */
    fun describe(url: String): String {
        val parts = url.trimEnd('/').split('/')
        val last = parts.last()
        val name = if (last.startsWith("playlist") && parts.size > 1) parts[parts.size - 2] else last
        return name.takeLast(16)
    }
}

/** Maps registration ids to their current target, see [PlayerCache]'s `Registration`. */
@UnstableApi
private class PreloadStatusControl : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
    @Volatile
    var statuses: Map<Int, DefaultPreloadManager.PreloadStatus> = emptyMap()

    override fun getTargetPreloadStatus(rankingData: Int): DefaultPreloadManager.PreloadStatus =
        statuses[rankingData] ?: DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
}

/** Keeps the preload manager's own track selector, which it doesn't expose. */
@UnstableApi
private class RecordingTrackSelectorFactory : TrackSelector.Factory {
    var lastCreated: DefaultTrackSelector? = null

    override fun createTrackSelector(context: Context): TrackSelector = DefaultTrackSelector(context).also { lastCreated = it }
}

/**
 * Stops players that aren't playing from buffering further than the budget's forward buffer,
 * so prepared and parked players hold a few seconds instead of [PlayerCache]'s 15 s target.
 * Already buffered media stays; releasing the player is what frees it.
 *
 * Shared by every player and the preload manager, which `DefaultLoadControl` supports by keying
 * its state by `PlayerId`.
 */
@UnstableApi
private class InactiveBufferLoadControl(
    private val delegate: DefaultLoadControl,
) : LoadControl {
    @Volatile
    var inactiveForwardBufferUs: Long = 4_000_000L

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!parameters.playWhenReady && parameters.bufferedDurationUs >= inactiveForwardBufferUs) {
            return false
        }
        return delegate.shouldContinueLoading(parameters)
    }

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getAllocator(playerId: PlayerId): Allocator = delegate.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = delegate.shouldStartPlayback(parameters)
}
