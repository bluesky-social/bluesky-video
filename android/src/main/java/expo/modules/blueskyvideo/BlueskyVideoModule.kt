package expo.modules.blueskyvideo

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record

class ActivationInsets : Record {
    @Field
    val top: Double = 0.0

    @Field
    val bottom: Double = 0.0
}

class DebugOverrides : Record {
    @Field
    val tier: String? = null

    @Field
    val pressure: String? = null
}

@UnstableApi
class BlueskyVideoModule : Module() {
    companion object {
        lateinit var audioFocusManager: AudioFocusManager
    }

    private var wasPlaying = false

    /** Players, views and the preload manager all live on the main thread. */
    private val mainHandler = Handler(Looper.getMainLooper())

    private val eventSink: (Map<String, Any?>) -> Unit = { body -> sendEvent("onBudgetChange", body) }

    private fun onMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    override fun definition() =
        ModuleDefinition {
            Name("BlueskyVideo")

            Events("onBudgetChange")

            OnCreate {
                audioFocusManager = AudioFocusManager(appContext)
                BudgetController.eventSink = eventSink
                val context = appContext.reactContext?.applicationContext
                if (context != null) {
                    onMain { PlayerCache.initialize(context) }
                }
            }

            OnDestroy {
                // After a reload, the new module may have been created first.
                if (BudgetController.eventSink === eventSink) {
                    BudgetController.eventSink = null
                }
                onMain { PlayerCache.onModuleDestroyed() }
            }

            OnActivityEntersForeground {
                ViewManager.isAppBackgrounded = false
                ViewManager.getActiveView()?.onAppForegrounded(wasPlaying)
                wasPlaying = false
                PlayerCache.onAppForegrounded()
            }

            OnActivityEntersBackground {
                ViewManager.isAppBackgrounded = true
                wasPlaying = ViewManager.getActiveView()?.onAppBackgrounded() ?: false
                PlayerCache.onAppBackgrounded()
            }

            AsyncFunction("updateActiveVideoViewAsync") {
                onMain { ViewManager.updateActiveView() }
            }

            Function("setPreloadQueue") { scope: String, urls: List<String> ->
                onMain { PlayerCache.setQueue(scope, urls) }
            }

            Function("setScopeEnabled") { scope: String, enabled: Boolean ->
                onMain { PlayerCache.setScopeEnabled(scope, enabled) }
            }

            Function("setScopeActivationInsets") { scope: String, insets: ActivationInsets ->
                onMain { PlayerCache.setScopeInsets(scope, insets.top, insets.bottom) }
            }

            Function("clearScope") { scope: String ->
                onMain { PlayerCache.clearScope(scope) }
            }

            AsyncFunction("getPreloadStateAsync") {
                PlayerCache.stateMap()
            }.runOnQueue(Queues.MAIN)

            Function("setDebugOverrides") { overrides: DebugOverrides ->
                val tier = DeviceTier.fromJs(overrides.tier)
                val pressure = Pressure.fromJs(overrides.pressure)
                onMain { BudgetController.setDebugOverrides(tier, pressure) }
            }

            View(BlueskyVideoView::class) {
                Events(
                    "onActiveChange",
                    "onLoadingChange",
                    "onMutedChange",
                    "onPlayerPress",
                    "onStatusChange",
                    "onBufferingChange",
                    "onTimeRemainingChange",
                    "onFullscreenChange",
                    "onError",
                )

                Prop("url") { view: BlueskyVideoView, prop: Uri ->
                    view.url = prop
                }

                Prop("autoplay") { view: BlueskyVideoView, prop: Boolean ->
                    view.autoplay = prop
                }

                Prop("scope") { view: BlueskyVideoView, prop: String? ->
                    view.scope = prop ?: BlueskyVideoView.DEFAULT_SCOPE
                }

                Prop("beginMuted") { view: BlueskyVideoView, prop: Boolean ->
                    view.beginMuted = prop
                }

                Prop("forceTakeover") { view: BlueskyVideoView, prop: Boolean ->
                    view.forceTakeover = prop
                }

                AsyncFunction("togglePlayback") { view: BlueskyVideoView ->
                    view.togglePlayback()
                }

                AsyncFunction("toggleMuted") { view: BlueskyVideoView ->
                    view.toggleMuted()
                }

                AsyncFunction("enterFullscreen") { view: BlueskyVideoView, keepDisplayOn: Boolean ->
                    view.enterFullscreen(keepDisplayOn)
                }
            }
        }
}
