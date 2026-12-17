package expo.modules.blueskyvideo

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

@UnstableApi
class BlueskyVideoModule : Module() {
    companion object {
        lateinit var audioFocusManager: AudioFocusManager
    }

    private var wasPlaying = false

    override fun definition() =
        ModuleDefinition {
            Name("BlueskyVideo")

            OnCreate {
                audioFocusManager = AudioFocusManager(appContext)
            }

            OnActivityEntersForeground {
                ViewManager.isAppBackgrounded = false
                ViewManager.getActiveView()?.onAppForegrounded(wasPlaying)
                wasPlaying = false
            }

            OnActivityEntersBackground {
                ViewManager.isAppBackgrounded = true
                wasPlaying = ViewManager.getActiveView()?.onAppBackgrounded() ?: false
            }

            AsyncFunction("updateActiveVideoViewAsync") {
                val handler = Handler(Looper.getMainLooper())
                handler.post {
                    ViewManager.updateActiveView()
                }
            }

            View(BlueskyVideoView::class) {
                Events(
                    "onActiveChange",
                    "onLoadingChange",
                    "onMutedChange",
                    "onPlayerPress",
                    "onStatusChange",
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

                Prop("beginMuted") { view: BlueskyVideoView, prop: Boolean ->
                    view.beginMuted = prop
                }

                Prop("loop") { view: BlueskyVideoView, prop: Boolean ->
                    view.loop = prop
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
