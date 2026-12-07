import AVFoundation
import ExpoModulesCore

class VideoView: ExpoView, AVPlayerViewControllerDelegate {
  private var pViewController: AVPlayerViewController?
  private var player: AVPlayer?
  private var periodicTimeObserver: Any?

  // props
  var autoplay: Bool = true
  var beginMuted = true
  var url: URL? {
    didSet {
      if url == nil || url == oldValue {
        return
      }

      if self.isViewActive {
        self.destroy()
        self.setup()
      }
    }
  }

  // controls
  private var isLoading: Bool = false {
    didSet {
      if isLoading == oldValue {
        return
      }
      self.onLoadingChange([
        "isLoading": isLoading
      ])
    }
  }

  private var isPlaying: Bool = false {
    didSet {
      if isPlaying == oldValue {
        return
      }

      self.onStatusChange([
        "status": isPlaying ? "playing" : "paused"
      ])
    }
  }

  /// Playback has started but is waiting for more data. Unlike `isLoading`, this only covers stalls
  /// after the video has loaded.
  private var isBuffering: Bool = false {
    didSet {
      if isBuffering == oldValue {
        return
      }
      self.onBufferingChange([
        "isBuffering": isBuffering
      ])
    }
  }

  private var isViewActive: Bool = false {
    didSet {
      if isViewActive == oldValue {
        return
      }
      self.onActiveChange([
        "isActive": isViewActive
      ])
    }
  }

  private var isFullscreen: Bool = false {
    didSet {
      if isFullscreen {
        self.pViewController?.showsPlaybackControls = isFullscreen
        self.play()
      } else {
        self.pViewController?.showsPlaybackControls = false
      }

      self.onFullscreenChange([
        "isFullscreen": isFullscreen
      ])
    }
  }

  var forceTakeover: Bool = false {
    didSet {
      if forceTakeover == oldValue {
        return
      }
      if forceTakeover {
        ViewManager.shared.setActiveView(self)
      }
    }
  }

  // event handlers
  private let onActiveChange = EventDispatcher()
  private let onLoadingChange = EventDispatcher()
  private let onMutedChange = EventDispatcher()
  private let onStatusChange = EventDispatcher()
  private let onBufferingChange = EventDispatcher()
  private let onTimeRemainingChange = EventDispatcher()
  private let onFullscreenChange = EventDispatcher()
  private let onError = EventDispatcher()

  private var enteredFullScreenMuted = true
  private var enteredFullScreenWithIdleTimerDisabled = false
  private var ignoreAutoplay = false
  private var isDestroyed = true

  /// The item reported a playback stall and hasn't buffered enough to continue yet.
  private var isStalled = false
  /// The item failed while the app was in the background, see `reloadIfFailed`.
  private var needsReloadOnForeground = false
  private var timeControlStatusObservation: NSKeyValueObservation?
  private var likelyToKeepUpObservation: NSKeyValueObservation?

  required init(appContext: AppContext? = nil) {
    super.init(appContext: appContext)
    self.clipsToBounds = true
  }

  // MARK: - lifecycle

  private func setup() {
    guard let url = url, self.player == nil else {
      return
    }

    self.isDestroyed = false
    self.isLoading = true

    // Setup the view controller
    let pViewController = AVPlayerViewController()
    pViewController.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    pViewController.view.backgroundColor = .clear
    pViewController.view.frame = self.frame
    pViewController.showsPlaybackControls = false
    pViewController.delegate = self
    pViewController.videoGravity = .resizeAspectFill
    if #available(iOS 16.0, *) {
      pViewController.allowsVideoFrameAnalysis = false
    }

    // Recycle the current player if there is one
    if let currentPlayer = self.player {
      PlayerManager.shared.recyclePlayer(currentPlayer)
    }

    // Get a new player to use
    let player = PlayerManager.shared.dequeuePlayer()

    // Add observers to the player
    self.periodicTimeObserver = self.createPeriodicTimeObserver(player)
    self.timeControlStatusObservation = player.observe(\.timeControlStatus) { [weak self] _, _ in
      self?.syncPlaybackStateOnMain()
    }

    pViewController.player = player
    self.addSubview(pViewController.view)

    self.pViewController = pViewController
    self.player = player
    self.attachPlayerViewController()

    // Get the player item and add it to the player
    DispatchQueue.global(qos: .background).async { [weak self] in
      let playerItem = AVPlayerItem(url: url)
      playerItem.preferredForwardBufferDuration = 5

      DispatchQueue.main.async {
        self?.player?.replaceCurrentItem(with: playerItem)
        self?.addObserversToPlayerItem(playerItem)
      }
    }
  }

  private func destroy() {
    self.isDestroyed = true

    guard let player = self.player else {
      return
    }

    self.ignoreAutoplay = false
    self.isStalled = false
    self.needsReloadOnForeground = false

    // Stop following the player before it goes back to the pool, where it's paused and reused
    self.timeControlStatusObservation?.invalidate()
    self.timeControlStatusObservation = nil

    // An unmuted player holds audio focus, so it has to be released (and other apps notified) when
    // the player goes away, otherwise their audio never resumes.
    let heldAudioFocus = !player.isMuted

    // Fire final events
    self.pause()
    self.isLoading = false
    self.isBuffering = false

    // Remove period time observer and nil it
    if let periodicTimeObserver = self.periodicTimeObserver {
      self.player?.removeTimeObserver(periodicTimeObserver)
      self.periodicTimeObserver = nil
    }

    // Remove any observers from the player item and nil the item
    if let playerItem = self.player?.currentItem {
      removeObserversFromPlayerItem(playerItem)
    }

    // Recycle the player and nil the player
    PlayerManager.shared.recyclePlayer(player)
    self.player = nil

    if heldAudioFocus {
      AudioManagement.shared.setPlayingVideo(false)
    }

    // Remove the player from the controller
    self.pViewController?.player = nil

    // Remove the view controller
    self.detachPlayerViewController()
    self.pViewController = nil
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    ViewManager.shared.add(self)
    if self.window != nil {
      self.attachPlayerViewController()
    }
  }

  // MARK: - view controller containment

  /**
   AVKit expects an embedded AVPlayerViewController to be a child of the view controller that owns
   its view, and relies on that hierarchy to present and dismiss fullscreen. Adding only the view
   leaves AVKit to work out the presentation context itself.

   The guards follow ExpoModulesCore's SwiftUIHostingView, which does the same thing for its
   hosting controller.
   */
  private func attachPlayerViewController() {
    guard let pViewController = self.pViewController,
      self.window != nil,
      let parent = self.reactViewController(),
      pViewController.parent !== parent
    else {
      return
    }

    // `reactViewController()` walks the responder chain, which can lead outside the view hierarchy
    // (e.g. from an input accessory view). UIKit throws if a child's view isn't inside its parent's.
    guard parent.viewIfLoaded.map({ self.isDescendant(of: $0) }) ?? false else {
      return
    }

    // These only expect screens or tabs as children
    if parent is UINavigationController || parent is UITabBarController {
      return
    }

    // Leave containment alone while AVKit has the controller fullscreen. The exit handler calls this
    // again once it's over.
    if self.isFullscreen {
      return
    }

    // The view was moved under a different view controller
    if pViewController.parent != nil {
      pViewController.willMove(toParent: nil)
      pViewController.removeFromParent()
    }

    parent.addChild(pViewController)
    pViewController.didMove(toParent: parent)
  }

  private func detachPlayerViewController() {
    guard let pViewController = self.pViewController else {
      return
    }

    if pViewController.parent != nil {
      pViewController.willMove(toParent: nil)
    }
    pViewController.view.removeFromSuperview()
    pViewController.removeFromParent()
  }

  override func willMove(toWindow newWindow: UIWindow?) {
    // Ignore anything that happens whenever we enter fullscreen. It's expected that the view will unmount here
    if self.isFullscreen {
      return
    }

    if newWindow == nil {
      ViewManager.shared.remove(self)
      self.destroy()
    }
  }

  // MARK: - observers

  @objc func playerDidFinishPlaying(notification: NSNotification) {
    self.player?.seek(to: CMTime.zero)
    self.play()
  }

  @objc func playerItemPlaybackStalled(notification: NSNotification) {
    DispatchQueue.main.async { [weak self] in
      guard let self, self.isPlaying else {
        return
      }
      self.isStalled = true
      self.syncPlaybackState()
    }
  }

  private func syncPlaybackStateOnMain() {
    if Thread.isMainThread {
      self.syncPlaybackState()
    } else {
      DispatchQueue.main.async { [weak self] in
        self?.syncPlaybackState()
      }
    }
  }

  /// AVPlayer pauses itself on audio interruptions (calls, Siri, other apps' audio), when
  /// headphones are unplugged, and from the fullscreen controls, so the reported status follows the
  /// player instead of only our own `play()` and `pause()` calls. This reads the player's current
  /// state rather than the KVO change, so a late callback can't apply a stale value.
  private func syncPlaybackState() {
    guard let player = self.player, !self.isDestroyed else {
      return
    }

    switch player.timeControlStatus {
    case .playing:
      self.isPlaying = true
      if player.currentItem?.isPlaybackLikelyToKeepUp != false {
        self.isStalled = false
      }
    case .paused:
      if self.isStalled {
        // With `automaticallyWaitsToMinimizeStalling` off, a stall can leave the player paused
        // rather than waiting, so resume ourselves once enough has buffered.
        if player.currentItem?.isPlaybackLikelyToKeepUp == true {
          self.isStalled = false
          self.play()
        }
      } else if !self.isAtEnd(player) {
        // At the end the player pauses itself, and `playerDidFinishPlaying` restarts the loop.
        self.isPlaying = false
      }
    case .waitingToPlayAtSpecifiedRate:
      break
    @unknown default:
      break
    }

    self.isBuffering =
      !self.isLoading && self.isPlaying
      && (self.isStalled || player.timeControlStatus == .waitingToPlayAtSpecifiedRate)
  }

  private func isAtEnd(_ player: AVPlayer) -> Bool {
    guard let item = player.currentItem, item.duration.isNumeric else {
      return false
    }
    return item.duration.seconds - item.currentTime().seconds < 0.1
  }

  override func observeValue(
    forKeyPath keyPath: String?,
    of object: Any?,
    change: [NSKeyValueChangeKey: Any]?,
    context: UnsafeMutableRawPointer?
  ) {

    // This shouldn't happen, but just guard nil values
    guard let player = self.player,
      let playerItem = player.currentItem
    else {
      return
    }

    // status changes for the player item, i.e. for loading
    if keyPath == "status" {
      if playerItem.status == AVPlayerItem.Status.readyToPlay {
        self.isLoading = false
        if self.autoplay || self.ignoreAutoplay {
          self.play()

          if !self.beginMuted {
            self.unmute()
          }
        }
      }
      if playerItem.status == AVPlayerItem.Status.failed {
        self.isLoading = false

        // iOS can tear down the decoding pipeline of a backgrounded app, failing the item. That
        // isn't the video's fault, so reload it when the app comes back instead of reporting it.
        if UIApplication.shared.applicationState == .background {
          self.needsReloadOnForeground = true
          return
        }

        var event: [String: Any] = ["error": "Failed to load video"]
        if let error = playerItem.error as NSError? {
          event["errorDescription"] = error.localizedDescription
          event["errorDomain"] = error.domain
          event["errorCode"] = error.code
          // AVFoundation usually reports a generic -11800 and keeps the real cause here
          if let underlying = error.userInfo[NSUnderlyingErrorKey] as? NSError {
            event["underlyingErrorDomain"] = underlying.domain
            event["underlyingErrorCode"] = underlying.code
          }
        }
        self.onError(event)
      }
    }
  }

  func createPeriodicTimeObserver(_ player: AVPlayer) -> Any? {
    let interval = CMTime(
      seconds: 1,
      preferredTimescale: CMTimeScale(NSEC_PER_SEC))

    return player.addPeriodicTimeObserver(
      forInterval: interval,
      queue: .main
    ) { [weak self] time in
      guard let duration = self?.player?.currentItem?.duration else {
        return
      }
      let timeRemaining = (duration.seconds - time.seconds).rounded()
      var event: [String: Any] = [
        "timeRemaining": timeRemaining
      ]
      // The duration is indefinite until the item is ready (and for live
      // streams), so only report it once it's a real length.
      if duration.isNumeric && duration.seconds.isFinite && duration.seconds > 0 {
        event["duration"] = duration.seconds
      }
      self?.onTimeRemainingChange(event)
    }
  }

  func addObserversToPlayerItem(_ playerItem: AVPlayerItem) {
    if self.isDestroyed {
      return
    }

    NotificationCenter.default.addObserver(
      self,
      selector: #selector(playerDidFinishPlaying),
      name: .AVPlayerItemDidPlayToEndTime,
      object: playerItem)
    NotificationCenter.default.addObserver(
      self,
      selector: #selector(playerItemPlaybackStalled),
      name: .AVPlayerItemPlaybackStalled,
      object: playerItem)
    playerItem.addObserver(self, forKeyPath: "status", options: [.old, .new], context: nil)
    self.likelyToKeepUpObservation = playerItem.observe(\.isPlaybackLikelyToKeepUp) {
      [weak self] _, _ in
      self?.syncPlaybackStateOnMain()
    }
  }

  func removeObserversFromPlayerItem(_ playerItem: AVPlayerItem) {
    NotificationCenter.default.removeObserver(
      self, name: .AVPlayerItemDidPlayToEndTime, object: playerItem)
    NotificationCenter.default.removeObserver(
      self, name: .AVPlayerItemPlaybackStalled, object: playerItem)
    playerItem.removeObserver(self, forKeyPath: "status")
    self.likelyToKeepUpObservation?.invalidate()
    self.likelyToKeepUpObservation = nil
  }

  // MARK: - recovery

  /// Called when the app returns to the foreground. An item that failed in the background (see the
  /// status observer) or a player that failed outright is rebuilt instead of staying broken.
  func reloadIfFailed(wasPlayingPlayer: AVPlayer?) {
    guard let player = self.player else {
      return
    }
    if self.needsReloadOnForeground || player.status == .failed
      || player.currentItem?.status == .failed
    {
      self.reload(resume: self.isPlaying || player === wasPlayingPlayer)
    }
  }

  /// Replaces the player and its item, e.g. after the system reset its media services, which
  /// invalidates every existing player.
  func reload(resume: Bool? = nil) {
    guard let player = self.player, !self.isFullscreen else {
      return
    }
    let resume = resume ?? self.isPlaying
    let wasMuted = player.isMuted

    self.destroy()
    // The next player starts muted, so keep JS in sync until it's unmuted again
    if !wasMuted {
      self.onMutedChange([
        "isMuted": true
      ])
    }

    self.ignoreAutoplay = resume
    self.setup()
  }

  // MARK: - AVPlayerViewControllerDelegate

  func playerViewController(
    _ playerViewController: AVPlayerViewController,
    willEndFullScreenPresentationWithAnimationCoordinator coordinator:
      UIViewControllerTransitionCoordinator
  ) {
    coordinator.animate(alongsideTransition: nil) { context in
      if context.isCancelled {
        return
      }

      self.isFullscreen = false
      if !self.enteredFullScreenWithIdleTimerDisabled {
        UIApplication.shared.isIdleTimerDisabled = false
      }

      // willMove(toWindow:) ignores the inline view leaving the window while fullscreen is up (e.g.
      // the screen was popped underneath it), so nothing tore it down. Do that now rather than
      // resuming playback offscreen. Wait for the next run loop turn so AVKit has finished with
      // the transition before the player view controller is released.
      if self.window == nil {
        DispatchQueue.main.async { [weak self] in
          guard let self = self, self.window == nil, !self.isFullscreen else {
            return
          }
          ViewManager.shared.remove(self)
          self.destroy()
        }
        return
      }

      // In case the view moved under a different view controller while fullscreen was up. Also
      // after AVKit is done with the transition.
      DispatchQueue.main.async { [weak self] in
        self?.attachPlayerViewController()
      }

      if self.enteredFullScreenMuted {
        self.mute()
      }
      self.play()
    }
  }

  // MARK: - visibility

  func setIsCurrentlyActive(active: Bool) -> Bool {
    if self.isFullscreen {
      return false
    }

    self.isViewActive = active
    if active {
      if self.autoplay || self.forceTakeover {
        self.setup()
      }
    } else {
      self.destroy()
    }
    return true
  }

  // MARK: - controls

  private func play() {
    if self.player?.isMuted == true {
      AudioManagement.shared.ensureMixing()
    }
    self.player?.play()
    self.isPlaying = true
  }

  private func pause() {
    self.isStalled = false
    self.player?.pause()
    self.isPlaying = false
  }

  func togglePlayback() {
    if self.isPlaying {
      self.pause()
    } else {
      if self.player == nil {
        ViewManager.shared.setActiveView(self)
        self.ignoreAutoplay = true
        self.setup()
      } else {
        self.play()
      }
    }
  }

  private func mute() {
    AudioManagement.shared.setPlayingVideo(false)
    self.player?.isMuted = true
    onMutedChange([
      "isMuted": true
    ])
  }

  private func unmute() {
    AudioManagement.shared.setPlayingVideo(true)
    self.player?.isMuted = false
    onMutedChange([
      "isMuted": false
    ])
  }

  func toggleMuted() {
    if self.player?.isMuted == true {
      self.unmute()
    } else if self.player?.isMuted == false {
      self.mute()
    }
  }

  func enterFullscreen(keepDisplayOn: Bool) {
    guard let pViewController = self.pViewController,
      !isFullscreen
    else {
      return
    }

    let selectorName = "enterFullScreenAnimated:completionHandler:"
    let selectorToForceFullScreenMode = NSSelectorFromString(selectorName)

    if pViewController.responds(to: selectorToForceFullScreenMode) {
      pViewController.perform(selectorToForceFullScreenMode, with: true, with: nil)
      self.enteredFullScreenMuted = self.player?.isMuted ?? true
      self.unmute()
      self.isFullscreen = true
      self.enteredFullScreenWithIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
      if keepDisplayOn {
        UIApplication.shared.isIdleTimerDisabled = true
      }
    }
  }
}

// 🚨 DANGER 🚨
// These functions need to be called from the main thread. Xcode will warn you if you call one of them
// off the main thread, so pay attention!
extension UIView {
  func getPositionOnScreen() -> CGRect? {
    if let window = self.window {
      return self.convert(self.bounds, to: window)
    }
    return nil
  }

  func isViewableEnough() -> Bool {
    return calculateVisibilityPercentage() >= 0.5
  }

  func calculateVisibilityPercentage() -> CGFloat {
    guard let window = self.window else {
      return 0
    }

    let position = self.convert(self.bounds, to: window)

    // Create screen bounds with 100px top margin to account for fixed header
    var screenBounds = window.bounds
    screenBounds.origin.y += 100
    screenBounds.size.height -= 100

    let intersection = position.intersection(screenBounds)
    let viewArea = position.width * position.height
    let visibleArea = intersection.width * intersection.height

    return viewArea > 0 ? visibleArea / viewArea : 0
  }
}
