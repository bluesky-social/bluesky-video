import ExpoModulesCore
import AVKit

struct ActivationInsetsRecord: Record {
  @Field var top: Double = 0
  @Field var bottom: Double = 0
}

struct DebugOverridesRecord: Record {
  @Field var tier: String?
  @Field var pressure: String?
}

public class BlueskyVideoModule: Module {
  private var wasPlayingPlayer: AVPlayer?
  private var mediaServicesResetObserver: NSObjectProtocol?

  public func definition() -> ModuleDefinition {
    Name("BlueskyVideo")

    Events("onBudgetChange")

    OnCreate {
      AudioManagement.shared.setPlayingVideo(false)

      // When the system resets its media services (e.g. after the media server crashes), every
      // player and the audio session configuration become invalid and have to be rebuilt.
      self.mediaServicesResetObserver = NotificationCenter.default.addObserver(
        forName: AVAudioSession.mediaServicesWereResetNotification,
        object: nil,
        queue: .main
      ) { _ in
        AudioManagement.shared.onMediaServicesReset()
        PlayerCache.shared.releaseIdlePlayers()
        ViewManager.shared.reloadAllViews()
      }

      self.startPreloading()
    }

    OnDestroy {
      if let observer = self.mediaServicesResetObserver {
        NotificationCenter.default.removeObserver(observer)
        self.mediaServicesResetObserver = nil
      }
    }

    OnAppEntersForeground {
      let wasPlayingPlayer = self.wasPlayingPlayer
      self.wasPlayingPlayer = nil
      wasPlayingPlayer?.play()
      ViewManager.shared.reloadFailedViews(wasPlayingPlayer: wasPlayingPlayer)
      PlayerCache.shared.enterForeground()
    }

    OnAppEntersBackground {
      for view in ViewManager.shared.allViews() {
        if let player = view.player, player.isPlaying {
          player.pause()
          self.wasPlayingPlayer = player
          break
        }
      }
      PlayerCache.shared.enterBackground()
    }

    AsyncFunction("updateActiveVideoViewAsync") {
      ViewManager.shared.updateActiveView()
    }.runOnQueue(.main)

    Function("setPreloadQueue") { (scope: String, urls: [String]) in
      DispatchQueue.main.async {
        ScopeRegistry.shared.setQueue(scope: scope, urls: urls)
        BudgetMonitor.shared.checkAvailableMemory()
        PlayerCache.shared.reconcile()
      }
    }

    Function("setScopeEnabled") { (scope: String, enabled: Bool) in
      DispatchQueue.main.async {
        if ScopeRegistry.shared.setEnabled(scope: scope, enabled: enabled) {
          Log.info("scope \(scope) \(enabled ? "enabled" : "disabled")")
          ViewManager.shared.scopeEnablementChanged()
          PlayerCache.shared.reconcile()
        }
      }
    }

    Function("setScopeActivationInsets") { (scope: String, insets: ActivationInsetsRecord) in
      let top = CGFloat(insets.top)
      let bottom = CGFloat(insets.bottom)
      DispatchQueue.main.async {
        ScopeRegistry.shared.setInsets(scope: scope, top: top, bottom: bottom)
        ViewManager.shared.updateActiveView()
      }
    }

    Function("clearScope") { (scope: String) in
      DispatchQueue.main.async {
        ScopeRegistry.shared.clear(scope: scope)
        ViewManager.shared.scopeEnablementChanged()
        PlayerCache.shared.reconcile()
      }
    }

    AsyncFunction("getPreloadStateAsync") { () -> [String: Any?] in
      return PlayerCache.shared.stateDictionary()
    }.runOnQueue(.main)

    Function("setDebugOverrides") { (overrides: DebugOverridesRecord) in
      let tier = overrides.tier.flatMap { DeviceTier(rawValue: $0) }
      let pressure = overrides.pressure.flatMap { Pressure(name: $0) }
      DispatchQueue.main.async {
        BudgetMonitor.shared.setDebugOverrides(tier: tier, pressure: pressure)
      }
    }

    View(VideoView.self) {
      Events([
        "onActiveChange",
        "onLoadingChange",
        "onMutedChange",
        "onStatusChange",
        "onBufferingChange",
        "onTimeRemainingChange",
        "onFullscreenChange",
        "onError"
      ])

      Prop("url") { (view: VideoView, prop: URL) in
        view.url = prop
      }

      Prop("autoplay") { (view: VideoView, prop: Bool) in
        view.autoplay = prop
      }

      Prop("beginMuted") { (view: VideoView, prop: Bool) in
        view.beginMuted = prop
      }

      Prop("forceTakeover") { (view: VideoView, prop: Bool) in
        view.forceTakeover = prop
      }

      Prop("scope") { (view: VideoView, prop: String?) in
        view.scope = prop ?? ScopeRegistry.defaultScope
      }

      AsyncFunction("togglePlayback") { (view: VideoView) in
        view.togglePlayback()
      }

      AsyncFunction("toggleMuted") { (view: VideoView) in
        view.toggleMuted()
      }

      AsyncFunction("enterFullscreen") { (view: VideoView, keepDisplayOn: Bool) in
        view.enterFullscreen(keepDisplayOn: keepDisplayOn)
      }
    }
  }

  private func startPreloading() {
    DispatchQueue.main.async { [weak self] in
      let monitor = BudgetMonitor.shared
      monitor.addListener { [weak self] snapshot in
        self?.sendEvent("onBudgetChange", snapshot.dictionary)
      }
      monitor.start()
      // Creates the cache, which follows budget changes from here on
      _ = PlayerCache.shared
    }
  }
}
