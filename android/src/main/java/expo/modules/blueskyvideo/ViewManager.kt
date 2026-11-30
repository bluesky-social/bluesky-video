package expo.modules.blueskyvideo

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewTreeObserver
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.core.widget.NestedScrollView
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Picks the active video natively, from how much of each view is visible inside its scroll
 * views. Scrolling is observed directly (no JS round trips) and passes are coalesced to one per
 * frame. See docs/feed-preloading.md.
 *
 * Main thread only.
 */
@UnstableApi
class ViewManager {
    companion object {
        /** A view becomes active at this visible fraction... */
        private const val ACTIVATE_FRACTION = 0.5f

        /** ...and stays active until it drops below this one, so two videos in a post don't flap. */
        private const val DEACTIVATE_FRACTION = 0.3f

        /** How much more visible another view has to be to take over from the active one. */
        private const val SWITCH_MARGIN = 0.15f

        private const val TIE_EPSILON = 0.01f

        /** No scroll events for this long counts as not scrolling. */
        private const val SCROLL_IDLE_MS = 120L

        // A player is only built from scratch once its view has moved less than
        // SETTLE_MAX_TRAVEL_DP between two checks SETTLE_CHECK_INTERVAL_MS apart (500 dp/s), so
        // that videos scrolling past during a fling do not each create and release a player.
        private const val SETTLE_CHECK_INTERVAL_MS = 100L
        private const val SETTLE_MAX_TRAVEL_DP = 50

        private val views = LinkedHashSet<BlueskyVideoView>()
        private var currentlyActiveView: BlueskyVideoView? = null

        var isAppBackgrounded = false

        private val handler = Handler(Looper.getMainLooper())

        // Passes

        private var framePosted = false
        private var needsFullPass = false

        /** Scroll containers that moved since the last pass. */
        private val movedContainers = HashSet<View>()
        private val frameCallback =
            Choreographer.FrameCallback {
                framePosted = false
                runPass()
            }

        // Scroll observation

        private val observers = HashMap<View, ScrollObserver>()
        private var lastScrollAt = 0L

        // Deferred cold start

        private var pendingColdStart: BlueskyVideoView? = null
        private var pendingColdStartPosition: Rect? = null
        private val checkPendingColdStart = Runnable { startPendingColdStartIfSettled() }

        fun addView(view: BlueskyVideoView) {
            if (!views.add(view)) {
                return
            }
            view.visibleFraction = 0f
            view.scrollContainers = findScrollContainers(view)
            view.scrollContainers.forEach { observe(it) }
            scheduleFullPass()
        }

        fun removeView(view: BlueskyVideoView) {
            if (!views.remove(view)) {
                return
            }
            view.scrollContainers.forEach { unobserve(it) }
            view.scrollContainers = emptyList()
            view.isStickyActive = false
            if (pendingColdStart === view) {
                cancelColdStart()
            }
            if (currentlyActiveView === view) {
                currentlyActiveView = null
            }
            scheduleFullPass()
            PlayerCache.scheduleApply()
        }

        /** Recomputes the active view on the next frame. Scrolling does this by itself. */
        fun updateActiveView() {
            scheduleFullPass()
        }

        /** Tap override: makes [view] active until it drops below the deactivation threshold. */
        fun setActiveView(view: BlueskyVideoView) {
            if (currentlyActiveView === view) {
                view.isStickyActive = true
                return
            }
            currentlyActiveView?.let { deactivate(it) }
            activate(view, sticky = true)
        }

        /** `forceTakeover`: like a tap, once the view is on screen. */
        fun requestTakeover(view: BlueskyVideoView) {
            view.wantsTakeover = true
            scheduleFullPass()
        }

        fun onScopeEnabledChanged(
            scope: String,
            enabled: Boolean,
        ) {
            if (!enabled) {
                currentlyActiveView
                    ?.takeIf { it.scope == scope && !it.isFullscreen }
                    ?.let { deactivate(it) }
            }
            scheduleFullPass()
        }

        fun onViewUrlChanged(view: BlueskyVideoView) {
            if (currentlyActiveView === view && !view.isFullscreen) {
                deactivate(view)
            }
            scheduleFullPass()
        }

        fun getActiveView(): BlueskyVideoView? = currentlyActiveView

        /** Views whose player must not be evicted. */
        fun isPinned(view: BlueskyVideoView): Boolean = view === currentlyActiveView || view.isFullscreen

        fun pinnedViews(): List<BlueskyVideoView> {
            val pinned = views.filter { it.isFullscreen }.toMutableList()
            currentlyActiveView?.let { if (it !in pinned) pinned.add(it) }
            return pinned
        }

        /** A view that would show a prepared player for [url] right away. */
        fun viewWaitingFor(url: String): BlueskyVideoView? {
            currentlyActiveView?.let {
                if (it.urlString == url && !it.hasPlayer && !it.isFullscreen) {
                    return it
                }
            }
            return views.firstOrNull { it.urlString == url && !it.hasPlayer && !it.isFullscreen }
        }

        fun isScrolling(): Boolean =
            SystemClock.uptimeMillis() - lastScrollAt < SCROLL_IDLE_MS || observers.values.any { it.isScrolling }

        fun onAudioFocusLost() {
            views.toList().forEach { it.onAudioFocusLost() }
        }

        // Activation

        private fun activate(
            view: BlueskyVideoView,
            sticky: Boolean,
        ) {
            if (view.isFullscreen) {
                return
            }
            // Set first, so the view counts as active (pinned) while it sets up its player.
            currentlyActiveView = view
            PlayerCache.setLastActiveUrl(view.scope, view.urlString)
            view.isStickyActive = sticky
            view.setIsCurrentlyActive(true)
            PlayerCache.scheduleApply()
        }

        private fun deactivate(view: BlueskyVideoView) {
            if (currentlyActiveView === view) {
                currentlyActiveView = null
            }
            view.isStickyActive = false
            if (pendingColdStart === view) {
                cancelColdStart()
            }
            view.setIsCurrentlyActive(false)
            PlayerCache.scheduleApply()
        }

        private fun scheduleFullPass() {
            needsFullPass = true
            scheduleFrame()
        }

        private fun scheduleFrame() {
            if (framePosted) {
                return
            }
            framePosted = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }

        /**
         * Measures the views that could have moved (those under a scroll container that
         * scrolled, plus the active one), then picks the active view. Keeps running while the
         * user drags: the active video keeps playing and a new one can take over mid-scroll.
         */
        private fun runPass() {
            val full = needsFullPass
            needsFullPass = false
            val moved: Set<View> = if (movedContainers.isEmpty()) emptySet() else HashSet(movedContainers)
            movedContainers.clear()
            if (views.isEmpty()) {
                return
            }

            val pass = Pass()
            for (view in views) {
                if (full ||
                    view === currentlyActiveView ||
                    view.wantsTakeover ||
                    view.scrollContainers.isEmpty() ||
                    view.scrollContainers.any { it in moved }
                ) {
                    pass.measure(view)
                }
            }
            selectActiveView(moved)
        }

        /** [moved]: the scroll containers that scrolled since the last pass. */
        private fun selectActiveView(moved: Set<View>) {
            var current = currentlyActiveView
            if (current != null && current.isFullscreen) {
                return
            }
            if (current != null &&
                (
                    current !in views ||
                        !PlayerCache.isScopeEnabled(current.scope) ||
                        current.visibleFraction < DEACTIVATE_FRACTION
                )
            ) {
                // Scrolled away rather than covered, unmounted or moved by a screen transition:
                // rank what's ahead normally.
                if (current in views &&
                    current.isShown &&
                    PlayerCache.isScopeEnabled(current.scope) &&
                    current.scrollContainers.any { it in moved }
                ) {
                    PlayerCache.setLastActiveUrl(current.scope, null)
                }
                deactivate(current)
                current = null
            }

            views
                .firstOrNull {
                    it.wantsTakeover && PlayerCache.isScopeEnabled(it.scope) && it.visibleFraction >= DEACTIVATE_FRACTION
                }?.let { takeover ->
                    takeover.wantsTakeover = false
                    if (takeover !== current) {
                        current?.let { deactivate(it) }
                        activate(takeover, sticky = true)
                    } else {
                        takeover.isStickyActive = true
                    }
                    return
                }

            // Most visible wins, ties go to the topmost.
            var best: BlueskyVideoView? = null
            for (view in views) {
                if (view.isFullscreen ||
                    view.visibleFraction < ACTIVATE_FRACTION ||
                    !PlayerCache.isScopeEnabled(view.scope)
                ) {
                    continue
                }
                val leader = best
                if (leader == null ||
                    view.visibleFraction > leader.visibleFraction + TIE_EPSILON ||
                    (abs(view.visibleFraction - leader.visibleFraction) <= TIE_EPSILON && view.screenTop < leader.screenTop)
                ) {
                    best = view
                }
            }

            if (best == null || best === current) {
                return
            }
            if (current == null) {
                activate(best, sticky = false)
            } else if (!current.isStickyActive && best.visibleFraction > current.visibleFraction + SWITCH_MARGIN) {
                deactivate(current)
                activate(best, sticky = false)
            }
        }

        /** Caches what's shared between views within one pass. */
        private class Pass {
            /** `getWindowVisibleDisplayFrame` is a binder call, so once per window. */
            private val displayFrames = HashMap<View, Rect>()
            private val containerRects = HashMap<View, Rect>()
            private val location = IntArray(2)

            fun measure(view: BlueskyVideoView) {
                view.visibleFraction = visibleFraction(view)
            }

            private fun visibleFraction(view: BlueskyVideoView): Float {
                val width = view.width
                val height = view.height
                if (!view.isShown || width <= 0 || height <= 0) {
                    return 0f
                }
                view.getLocationOnScreen(location)
                val viewRect = Rect(location[0], location[1], location[0] + width, location[1] + height)
                view.screenTop = viewRect.top

                val visible =
                    Rect(
                        displayFrames.getOrPut(view.rootView) {
                            Rect().also { view.getWindowVisibleDisplayFrame(it) }
                        },
                    )

                val (insetTopDp, insetBottomDp) = PlayerCache.activationInsets(view.scope)
                val density = view.resources.displayMetrics.density
                val insetTop = (insetTopDp * density).roundToInt()
                val insetBottom = (insetBottomDp * density).roundToInt()

                // The insets describe UI drawn over the feed, so they apply to the nearest
                // vertically scrolling container (not e.g. a horizontal carousel inside it).
                val vertical = view.scrollContainers.firstOrNull { isVertical(it) }
                for (container in view.scrollContainers) {
                    val containerRect = Rect(containerRects.getOrPut(container) { rectOnScreen(container) })
                    if (container === vertical) {
                        containerRect.top += insetTop
                        containerRect.bottom -= insetBottom
                    }
                    if (!visible.intersect(containerRect)) {
                        return 0f
                    }
                }
                if (vertical == null) {
                    visible.top += insetTop
                    visible.bottom -= insetBottom
                }

                if (!viewRect.intersect(visible)) {
                    return 0f
                }
                return (viewRect.width().toLong() * viewRect.height()).toFloat() / (width.toLong() * height)
            }

            private fun rectOnScreen(view: View): Rect {
                view.getLocationOnScreen(location)
                return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
            }
        }

        // Scroll observation

        private fun isScrollContainer(view: View): Boolean =
            view is RecyclerView || view is ScrollView || view is HorizontalScrollView || view is NestedScrollView

        private fun isVertical(container: View): Boolean =
            when (container) {
                is HorizontalScrollView -> false
                is RecyclerView -> container.layoutManager?.canScrollVertically() == true
                else -> true
            }

        /** Nearest first. React Native's ScrollView and FlatList are `ScrollView`s. */
        private fun findScrollContainers(view: View): List<View> {
            val containers = ArrayList<View>(2)
            var parent = view.parent
            while (parent is View) {
                if (isScrollContainer(parent)) {
                    containers.add(parent)
                }
                parent = parent.parent
            }
            return containers
        }

        private fun observe(container: View) {
            val observer = observers.getOrPut(container) { ScrollObserver(container).also { it.start() } }
            observer.refCount++
        }

        private fun unobserve(container: View) {
            val observer = observers[container] ?: return
            observer.refCount--
            if (observer.refCount <= 0) {
                observer.stop()
                observers.remove(container)
            }
        }

        private fun onContainerScrolled(container: View) {
            lastScrollAt = SystemClock.uptimeMillis()
            movedContainers.add(container)
            scheduleFrame()
        }

        private class ScrollObserver(
            private val container: View,
        ) {
            var refCount = 0
            private var lastScrollX = container.scrollX
            private var lastScrollY = container.scrollY
            private var treeObserver: ViewTreeObserver? = null

            // Called for any scroll in the window, hence the check.
            private val scrollChangedListener =
                ViewTreeObserver.OnScrollChangedListener {
                    if (container.scrollX != lastScrollX || container.scrollY != lastScrollY) {
                        lastScrollX = container.scrollX
                        lastScrollY = container.scrollY
                        onContainerScrolled(container)
                    }
                }

            // RecyclerView moves its children instead of scrolling itself.
            private val recyclerListener =
                object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(
                        recyclerView: RecyclerView,
                        dx: Int,
                        dy: Int,
                    ) {
                        if (dx != 0 || dy != 0) {
                            onContainerScrolled(container)
                        }
                    }
                }

            val isScrolling: Boolean
                get() = container is RecyclerView && container.scrollState != RecyclerView.SCROLL_STATE_IDLE

            fun start() {
                if (container is RecyclerView) {
                    container.addOnScrollListener(recyclerListener)
                } else {
                    treeObserver = container.viewTreeObserver.also { it.addOnScrollChangedListener(scrollChangedListener) }
                }
            }

            fun stop() {
                if (container is RecyclerView) {
                    container.removeOnScrollListener(recyclerListener)
                } else {
                    treeObserver?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scrollChangedListener)
                    treeObserver = null
                }
            }
        }

        // Deferred cold start

        /**
         * Builds a player for the active [view] from scratch, once it has stopped flying past.
         * Taps ([immediate]) don't wait.
         */
        fun requestColdStart(
            view: BlueskyVideoView,
            immediate: Boolean,
        ) {
            cancelColdStart()
            if (immediate || !isScrolling()) {
                view.startColdPlayer()
                return
            }
            pendingColdStart = view
            pendingColdStartPosition = view.getPositionOnScreen()
            handler.postDelayed(checkPendingColdStart, SETTLE_CHECK_INTERVAL_MS)
        }

        fun cancelColdStart(view: BlueskyVideoView) {
            if (pendingColdStart === view) {
                cancelColdStart()
            }
        }

        private fun cancelColdStart() {
            handler.removeCallbacks(checkPendingColdStart)
            pendingColdStart = null
            pendingColdStartPosition = null
        }

        private fun startPendingColdStartIfSettled() {
            val view = pendingColdStart ?: return
            val position = view.getPositionOnScreen()
            if (position == null || view !== currentlyActiveView) {
                cancelColdStart()
                return
            }

            val prevPosition = pendingColdStartPosition
            val maxTravel = SETTLE_MAX_TRAVEL_DP * view.resources.displayMetrics.density
            if (prevPosition == null ||
                abs(position.left - prevPosition.left) + abs(position.top - prevPosition.top) > maxTravel
            ) {
                pendingColdStartPosition = position
                handler.postDelayed(checkPendingColdStart, SETTLE_CHECK_INTERVAL_MS)
                return
            }

            cancelColdStart()
            view.startColdPlayer()
        }
    }
}
