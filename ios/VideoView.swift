import AVFoundation
import AVKit
import ExpoModulesCore

/// Renders the inline (feed) video. A bare AVPlayerLayer-backed view is far cheaper to attach a
/// player to than AVPlayerViewController, whose view hierarchy is created, laid out and drawn
/// even with its controls hidden, which matters now that views pick up cached players while the
/// user scrolls.
private class PlayerLayerView: UIView {
  override class var layerClass: AnyClass {
    return AVPlayerLayer.self
  }

  var playerLayer: AVPlayerLayer {
    // swiftlint:disable:next force_cast
    return layer as! AVPlayerLayer
  }
}

class VideoView: ExpoView, AVPlayerViewControllerDelegate {
  private let playerLayerView = PlayerLayerView()
  /// Only exists while presenting fullscreen, see `enterFullscreen`.
  private var pViewController: AVPlayerViewController?
  private(set) var player: AVPlayer?
  /// The URL `player` plays, which lags behind `url` while the prop changes.
  private(set) var playerURL: URL?
  private var playerItem: AVPlayerItem?
  /// The player came from the cache (prepared or parked) rather than being built for this view.
  private var playerWasPrepared = false
  /// A prepared player already failed for this URL and was replaced by a normal one.
  private var didRetryPreparedFailure = false
  private var periodicTimeObserver: Any?
  private var timeControlStatusObservation: NSKeyValueObservation?
  private var itemObservations: [NSKeyValueObservation] = []
  private var itemNotificationObservers: [NSObjectProtocol] = []
  /// A cold player build is waiting for scrolling to settle.
  private var isColdStartPending = false

  // activation state, owned by ViewManager
  weak var nearestScrollView: UIScrollView?
  var isActivationCandidate = false
  var activationVisibility: CGFloat = 0
  var activationMinY: CGFloat = 0
  var isActivationSticky = false

  // props
  var autoplay: Bool = true
  var beginMuted = true
  var scope: String = ScopeRegistry.defaultScope {
    didSet {
      if scope != oldValue && self.window != nil {
        ViewManager.shared.markDirty(self)
        PlayerCache.shared.scheduleReconcile()
      }
    }
  }
  var url: URL? {
    didSet {
      if url == oldValue {
        return
      }
      self.urlDidChange()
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

  private(set) var isViewActive: Bool = false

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

  var isFullscreenPresented: Bool {
    return self.isFullscreen
  }

  var forceTakeover: Bool = false {
    didSet {
      if forceTakeover == oldValue {
        return
      }
      if forceTakeover && self.window != nil {
        ViewManager.shared.setActiveView(self)
      }
    }
  }

  /// Holds a player without being the active (or fullscreen) view. These count against the
  /// preload budget.
  var holdsInactivePlayer: Bool {
    return self.player != nil && !self.isViewActive && !self.isFullscreen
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

  /// The item reported a playback stall and hasn't buffered enough to continue yet.
  private var isStalled = false
  /// The item failed while the app was in the background, see `reloadIfFailed`.
  private var needsReloadOnForeground = false

  required init(appContext: AppContext? = nil) {
    super.init(appContext: appContext)
    self.clipsToBounds = true

    self.playerLayerView.frame = self.bounds
    self.playerLayerView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    self.playerLayerView.backgroundColor = .clear
    self.playerLayerView.isUserInteractionEnabled = false
    self.playerLayerView.playerLayer.videoGravity = .resizeAspectFill
    self.addSubview(self.playerLayerView)
  }

  // MARK: - lifecycle

  override func didMoveToWindow() {
    super.didMoveToWindow()

    if self.window != nil {
      ViewManager.shared.add(self)
      // Show the first frame (or where a parked player left off) straight away
      self.takeCachedPlayer()
      if self.forceTakeover {
        ViewManager.shared.setActiveView(self)
      }
    } else {
      // Ignore anything that happens while fullscreen, the view is expected to unmount here.
      // The fullscreen delegate cleans up once fullscreen ends.
      if self.isFullscreen {
        return
      }
      self.didLeaveWindow()
    }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    if self.window != nil {
      ViewManager.shared.markDirty(self)
    }
  }

  private func didLeaveWindow() {
    ViewManager.shared.remove(self)
    self.isColdStartPending = false
    self.releasePlayer(failed: false)
  }

  private func urlDidChange() {
    self.didRetryPreparedFailure = false
    self.isColdStartPending = false
    if self.player != nil {
      self.releasePlayer(failed: false)
    }

    if self.isViewActive {
      self.takeCachedPlayer(fromInactiveView: true)
      self.startActivePlayback(immediate: false)
    } else {
      self.takeCachedPlayer()
    }

    if self.window != nil {
      ViewManager.shared.markDirty(self)
      PlayerCache.shared.scheduleReconcile()
    }
  }

  /// Takes the cache's prepared or parked player for our URL, if nobody else is using it. An active
  /// view also takes it from an inactive view holding it.
  private func takeCachedPlayer(fromInactiveView: Bool = false) {
    guard let url = self.url, self.player == nil, self.window != nil else {
      return
    }
    if let player = PlayerCache.shared.checkout(
      url: url, for: self, takeFromInactiveView: fromInactiveView)
    {
      self.attach(player: player, url: url, wasPrepared: true)
    }
  }

  /// Builds a player from scratch for the active view, using the prefetched asset if there is one.
  private func coldStart() {
    guard let url = self.url, self.player == nil, self.isViewActive else {
      return
    }

    // Something may have been prepared since we asked
    self.takeCachedPlayer(fromInactiveView: true)
    if self.player != nil {
      self.playIfReady()
      return
    }

    let player = PlayerCache.shared.makeColdPlayer(url: url, for: self)
    self.attach(player: player, url: url, wasPrepared: false)

    if let asset = PlayerCache.shared.loadedAsset(for: url) {
      let item = AVPlayerItem(asset: asset)
      item.preferredForwardBufferDuration = PlayerCache.activeForwardBufferSeconds
      player.replaceCurrentItem(with: item)
      self.observe(item: item)
      return
    }

    // Creating the item can block, so keep it off the main thread
    DispatchQueue.global(qos: .userInitiated).async { [weak self] in
      let item = AVPlayerItem(url: url)
      item.preferredForwardBufferDuration = PlayerCache.activeForwardBufferSeconds

      DispatchQueue.main.async {
        guard let self = self, self.player === player, player.currentItem == nil else {
          return
        }
        player.replaceCurrentItem(with: item)
        self.observe(item: item)
      }
    }
  }

  /// Builds the player once scrolling settles: blocks scheduled for the default run loop mode
  /// don't run while a scroll view is tracking or decelerating.
  private func scheduleColdStart() {
    if self.isColdStartPending {
      return
    }
    self.isColdStartPending = true
    RunLoop.main.perform(inModes: [.default]) { [weak self] in
      guard let self = self, self.isColdStartPending else {
        return
      }
      self.isColdStartPending = false
      self.coldStart()
    }
    // Blocks added this way don't wake the run loop on their own
    CFRunLoopWakeUp(CFRunLoopGetMain())
  }

  private func attach(player: AVPlayer, url: URL, wasPrepared: Bool) {
    self.player = player
    self.playerURL = url
    self.playerWasPrepared = wasPrepared
    self.playerLayerView.playerLayer.player = player

    self.periodicTimeObserver = self.createPeriodicTimeObserver(player)
    self.timeControlStatusObservation = player.observe(\.timeControlStatus) { [weak self] _, _ in
      self?.syncPlaybackStateOnMain()
    }

    if let item = player.currentItem {
      self.observe(item: item)
    }
  }

  /// Lets go of the player: the cache parks it if it's still queued, otherwise it's released.
  func releasePlayer(failed: Bool) {
    guard let detached = self.detachPlayer() else {
      return
    }
    if let url = detached.url {
      PlayerCache.shared.checkin(player: detached.player, url: url, failed: failed)
    } else {
      detached.player.replaceCurrentItem(with: nil)
    }
  }

  /// Another view showing our URL became active and takes the player, see `PlayerCache.checkout`.
  func handOverPlayer() {
    self.detachPlayer()?.player.isMuted = true
  }

  /// Stops showing and following the player without giving it back to anyone.
  @discardableResult
  private func detachPlayer() -> (player: AVPlayer, url: URL?)? {
    guard let player = self.player else {
      return nil
    }
    let url = self.playerURL

    self.ignoreAutoplay = false
    self.isStalled = false
    self.needsReloadOnForeground = false

    // Stop following the player before pausing it, which would otherwise report back to us
    self.timeControlStatusObservation?.invalidate()
    self.timeControlStatusObservation = nil
    if let periodicTimeObserver = self.periodicTimeObserver {
      player.removeTimeObserver(periodicTimeObserver)
      self.periodicTimeObserver = nil
    }
    self.stopObservingItem()

    // An unmuted player holds audio focus, so it has to be released (and other apps notified) when
    // the player goes away, otherwise their audio never resumes.
    let heldAudioFocus = !player.isMuted

    // Fire final events
    self.pause()
    self.isLoading = false
    self.isBuffering = false

    self.playerLayerView.playerLayer.player = nil
    self.removeFullscreenController()
    self.player = nil
    self.playerURL = nil
    self.playerWasPrepared = false

    if heldAudioFocus {
      AudioManagement.shared.setPlayingVideo(false)
    }
    return (player, url)
  }

  /// Tears down the controller created for fullscreen, if any.
  private func removeFullscreenController() {
    guard let pViewController = self.pViewController else {
      return
    }
    pViewController.player = nil
    pViewController.view.removeFromSuperview()
    pViewController.removeFromParent()
    self.pViewController = nil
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
    guard let player = self.player else {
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

  private func itemStatusChanged(_ item: AVPlayerItem) {
    guard item === self.playerItem, self.player != nil else {
      return
    }

    switch item.status {
    case .readyToPlay:
      self.playIfReady()
    case .failed:
      self.itemFailed(item)
    default:
      break
    }
  }

  private func itemFailed(_ item: AVPlayerItem) {
    guard let url = self.playerURL else {
      return
    }
    self.isLoading = false

    // Held for preloading, not playing: never an onError. The cache won't prepare this URL again,
    // so it gets a normal player if it becomes active.
    if !self.isViewActive && !self.isFullscreen {
      PlayerCache.shared.reportPreparedFailure(
        url: url, error: item.error, preparedCount: PlayerCache.shared.nonActivePlayerCount())
      self.releasePlayer(failed: true)
      return
    }

    // iOS can tear down the decoding pipeline of a backgrounded app, failing the item. That
    // isn't the video's fault, so reload it when the app comes back instead of reporting it.
    if UIApplication.shared.applicationState == .background {
      self.needsReloadOnForeground = true
      return
    }

    // A preloaded player can fail once it starts decoding, e.g. if the device ran out of
    // decoders. Retry once with a normal player before reporting anything.
    if self.playerWasPrepared && !self.didRetryPreparedFailure {
      self.didRetryPreparedFailure = true
      let others = PlayerCache.shared.nonActivePlayerCount()
      PlayerCache.shared.reportPreparedFailure(
        url: url, error: item.error, preparedCount: others > 0 ? others : nil)
      let resume = self.autoplay || self.ignoreAutoplay
      self.releasePlayer(failed: true)
      self.ignoreAutoplay = resume
      self.isLoading = true
      self.coldStart()
      return
    }

    var event: [String: Any] = ["error": "Failed to load video"]
    if let error = item.error as NSError? {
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

  private func observe(item: AVPlayerItem) {
    self.stopObservingItem()
    self.playerItem = item
    self.applyPlaybackSettings()

    let center = NotificationCenter.default
    center.addObserver(
      self,
      selector: #selector(playerDidFinishPlaying),
      name: .AVPlayerItemDidPlayToEndTime,
      object: item)
    center.addObserver(
      self,
      selector: #selector(playerItemPlaybackStalled),
      name: .AVPlayerItemPlaybackStalled,
      object: item)

    // `.initial` covers prepared items that are already ready (or failed). Always hop, so the
    // handler never runs in the middle of attaching a player or activating.
    self.itemObservations = [
      item.observe(\.status, options: [.initial]) { [weak self] item, _ in
        DispatchQueue.main.async {
          self?.itemStatusChanged(item)
        }
      },
      item.observe(\.isPlaybackLikelyToKeepUp) { [weak self] _, _ in
        self?.syncPlaybackStateOnMain()
      },
    ]
  }

  private func stopObservingItem() {
    guard let item = self.playerItem else {
      return
    }
    let center = NotificationCenter.default
    center.removeObserver(self, name: .AVPlayerItemDidPlayToEndTime, object: item)
    center.removeObserver(self, name: .AVPlayerItemPlaybackStalled, object: item)
    self.itemObservations.forEach { $0.invalidate() }
    self.itemObservations = []
    self.playerItem = nil
  }

  // MARK: - recovery

  /// Called when the app returns to the foreground. An item that failed in the background (see
  /// `itemFailed`) or a player that failed outright is rebuilt instead of staying broken.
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
  /// invalidates every existing player. Inactive views just drop theirs.
  func reload(resume: Bool? = nil) {
    guard let player = self.player, !self.isFullscreen else {
      return
    }
    if !self.isViewActive {
      self.releasePlayer(failed: true)
      return
    }

    let resume = resume ?? self.isPlaying
    let wasMuted = player.isMuted

    self.releasePlayer(failed: true)
    // The next player starts muted, so keep JS in sync until it's unmuted again
    if !wasMuted {
      self.onMutedChange([
        "isMuted": true
      ])
    }

    self.ignoreAutoplay = resume
    self.isLoading = true
    self.coldStart()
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
      // Back inline, the player layer takes over again
      self.removeFullscreenController()
      if self.enteredFullScreenMuted {
        self.mute()
      }
      self.play()
      if !self.enteredFullScreenWithIdleTimerDisabled {
        UIApplication.shared.isIdleTimerDisabled = false
      }

      // Unmounted while fullscreen, see `didMoveToWindow`
      if self.window == nil {
        self.didLeaveWindow()
      } else {
        ViewManager.shared.updateActiveView()
      }
    }
  }

  // MARK: - visibility

  /// Called by ViewManager. Returns false if the change was refused (fullscreen).
  func setIsCurrentlyActive(active: Bool) -> Bool {
    if self.isFullscreen {
      return false
    }
    if active == self.isViewActive {
      return true
    }

    self.isViewActive = active
    if active {
      if let url = self.url {
        ScopeRegistry.shared.setLastActiveURL(url, scope: self.scope)
      }
      self.takeCachedPlayer(fromInactiveView: true)
      let wasPrepared =
        self.player != nil && self.playerWasPrepared
        && self.player?.currentItem?.status == .readyToPlay
      if self.url != nil && (self.autoplay || self.forceTakeover || self.ignoreAutoplay) {
        PlayerCache.shared.recordActivation(wasPrepared: wasPrepared)
      }
      self.onActiveChange([
        "isActive": true,
        "wasPrepared": wasPrepared,
      ])
      self.applyPlaybackSettings()
      self.startActivePlayback(immediate: self.ignoreAutoplay || self.forceTakeover)
    } else {
      self.onActiveChange([
        "isActive": false
      ])
      self.deactivate()
    }
    return true
  }

  /// Plays straight away with a prepared player. Otherwise builds one, which is deferred while
  /// scrolling unless the user asked for this video (`immediate`).
  private func startActivePlayback(immediate: Bool) {
    guard self.isViewActive, self.autoplay || self.forceTakeover || self.ignoreAutoplay else {
      return
    }

    if self.player != nil {
      if self.player?.currentItem?.status == .readyToPlay {
        self.playIfReady()
      } else {
        // The item status observer starts playback once it's ready
        self.isLoading = true
      }
      return
    }

    guard self.url != nil else {
      return
    }
    self.isLoading = true
    if immediate {
      self.isColdStartPending = false
      self.coldStart()
    } else {
      self.scheduleColdStart()
    }
  }

  private func playIfReady() {
    guard self.isViewActive, let player = self.player,
      player.currentItem?.status == .readyToPlay
    else {
      return
    }
    self.isLoading = false
    guard self.autoplay || self.ignoreAutoplay else {
      return
    }
    if !self.isPlaying {
      self.play()
    }
    if !self.beginMuted && player.isMuted {
      self.unmute()
    }
  }

  /// Pauses, and keeps the player only if it's still within the preload budget. JS keeps the
  /// mute state globally, so the player is muted silently: reporting it would mute the next video
  /// too. Its `beginMuted` decides when it activates again.
  private func deactivate() {
    self.isColdStartPending = false
    self.ignoreAutoplay = false

    guard let player = self.player else {
      self.isLoading = false
      return
    }

    self.pause()
    self.isLoading = false
    self.isBuffering = false
    if !player.isMuted {
      player.isMuted = true
      AudioManagement.shared.setPlayingVideo(false)
    }

    if let url = self.playerURL, PlayerCache.shared.shouldKeep(player, url: url) {
      self.applyPlaybackSettings()
    } else {
      self.releasePlayer(failed: false)
    }
  }

  /// The active player buffers like it always has, at any resolution. Inactive ones follow the
  /// preload budget.
  private func applyPlaybackSettings() {
    guard let item = self.player?.currentItem else {
      return
    }
    if self.isViewActive || self.isFullscreen {
      item.preferredForwardBufferDuration = PlayerCache.activeForwardBufferSeconds
      item.preferredMaximumResolution = .zero
    } else {
      item.preferredForwardBufferDuration = BudgetMonitor.shared.budget.forwardBufferSeconds
    }
  }

  func applyInactiveForwardBuffer(_ seconds: Double) {
    if self.holdsInactivePlayer {
      self.player?.currentItem?.preferredForwardBufferDuration = seconds
    }
  }

  // MARK: - controls

  private func play() {
    guard let player = self.player else {
      return
    }
    if player.isMuted {
      AudioManagement.shared.ensureMixing()
    }
    player.play()
    self.isPlaying = true
    if let url = self.playerURL {
      PlayerCache.shared.markPlayed(player, url: url)
    }
  }

  private func pause() {
    self.isStalled = false
    self.player?.pause()
    self.isPlaying = false
  }

  func togglePlayback() {
    if self.isPlaying {
      self.pause()
      return
    }

    self.ignoreAutoplay = true
    if !self.isViewActive {
      // Tap override: this view takes over until it scrolls out of view
      ViewManager.shared.setActiveView(self)
      return
    }

    self.isActivationSticky = true
    if self.player == nil {
      self.isLoading = true
      self.isColdStartPending = false
      self.coldStart()
    } else {
      self.play()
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
    guard let player = self.player, !isFullscreen else {
      return
    }
    // An inactive view can hold a preloaded player, which mustn't play alongside the active one
    if !self.isViewActive {
      ViewManager.shared.setActiveView(self)
      guard self.isViewActive, self.player === player else {
        return
      }
    }

    // Inline playback renders through `playerLayerView`. The system fullscreen presentation needs
    // an AVPlayerViewController, so it's created over the inline view only now, and removed again
    // when fullscreen ends or the player goes away.
    let pViewController = self.pViewController ?? AVPlayerViewController()
    if self.pViewController == nil {
      pViewController.view.frame = self.bounds
      pViewController.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
      pViewController.view.backgroundColor = .clear
      pViewController.showsPlaybackControls = false
      pViewController.delegate = self
      pViewController.videoGravity = .resizeAspectFill
      if #available(iOS 16.0, *) {
        pViewController.allowsVideoFrameAnalysis = false
      }
      pViewController.player = player
      self.addSubview(pViewController.view)
      pViewController.view.layoutIfNeeded()
      self.pViewController = pViewController
    }

    let selectorName = "enterFullScreenAnimated:completionHandler:"
    let selectorToForceFullScreenMode = NSSelectorFromString(selectorName)

    if pViewController.responds(to: selectorToForceFullScreenMode) {
      pViewController.perform(selectorToForceFullScreenMode, with: true, with: nil)
      self.enteredFullScreenMuted = player.isMuted
      self.unmute()
      self.isFullscreen = true
      self.enteredFullScreenWithIdleTimerDisabled = UIApplication.shared.isIdleTimerDisabled
      if keepDisplayOn {
        UIApplication.shared.isIdleTimerDisabled = true
      }
    } else {
      self.removeFullscreenController()
    }
  }
}
