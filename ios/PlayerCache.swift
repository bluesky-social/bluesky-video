import AVFoundation
import UIKit

extension AVPlayer {
  var isPlaying: Bool {
    return self.rate != 0 && self.error == nil
  }
}

/// One cache of players for the whole app, keyed by URL. See `docs/feed-preloading.md`.
///
/// An entry is `prefetched` (an `AVURLAsset` with its keys loaded, no player), `prepared` (a paused
/// player whose item is loading or ready, not attached to any view), `inUse` (attached to a
/// `VideoView`) or `parked` (was in use, the view let go of it, still queued).
///
/// Players held by inactive views count against the prepared budget the same way parked ones do,
/// otherwise every mounted view that ever played would keep its decoder and buffers alive. Only
/// the active (and fullscreen) view's player is exempt from eviction.
///
/// Main thread only.
final class PlayerCache {
  static let shared = PlayerCache()

  /// Forward buffer for the active player, what every player used before preloading existed.
  static let activeForwardBufferSeconds: Double = 5

  private final class Entry {
    let url: URL
    var asset: AVURLAsset?
    var isAssetLoaded = false
    /// Loading the asset failed, so don't try again until the entry is dropped.
    var assetFailed = false
    var player: AVPlayer?
    /// The view using `player`, nil while it's prepared or parked.
    weak var owner: VideoView?
    var wasInUse = false
    /// Built ahead of time by the cache rather than for an active view.
    var wasPreloaded = false
    var hasPlayed = false
    /// Watches the item for failures while no view is.
    var statusObservation: NSKeyValueObservation?

    init(url: URL) {
      self.url = url
    }

    var isIdle: Bool {
      return self.player != nil && self.owner == nil
    }
  }

  private var entries: [URL: Entry] = [:]
  private var preparedTargets: [URL] = []
  private var prefetchTargets: [URL] = []
  /// URLs whose preparation failed. They only get a player when they activate, so failures go
  /// through the active view's normal error handling.
  private var activeOnlyURLs: Set<URL> = []
  private var isBackgrounded = false
  private var isSetupPassScheduled = false
  private var isReconcileScheduled = false

  private(set) var preparedHits = 0
  private(set) var coldStarts = 0
  private(set) var wastedPrepares = 0
  private(set) var evictions = 0
  private(set) var decoderFailures = 0

  private init() {
    BudgetMonitor.shared.addListener { [weak self] _ in
      self?.reconcile()
    }
  }

  // MARK: - queue

  /// Brings the cache in line with the merged queues and the budget. Teardown happens right away;
  /// building players is deferred to `runSetupPass`.
  func reconcile() {
    self.isReconcileScheduled = false

    let budget = BudgetMonitor.shared.budget
    let views = ViewManager.shared.allViews()
    let targets = self.computeTargets(views: views)
    self.preparedTargets = targets.prepared
    self.prefetchTargets = targets.prefetch

    let preparedSet = Set(targets.prepared)
    let assetSet = preparedSet.union(targets.prefetch)

    var heldURLs = Set<URL>()
    for view in views where view.holdsInactivePlayer {
      guard let url = view.playerURL, let player = view.player else {
        continue
      }
      if preparedSet.contains(url) && self.entries[url]?.player === player {
        heldURLs.insert(url)
        view.applyInactiveForwardBuffer(budget.forwardBufferSeconds)
      } else {
        self.evictions += 1
        Log.info("evict held player \(Log.short(url))")
        view.releasePlayer(failed: false)
      }
    }

    for (url, entry) in self.entries {
      if entry.owner != nil {
        continue
      }
      if let player = entry.player {
        if preparedSet.contains(url) && !heldURLs.contains(url) {
          player.currentItem?.preferredForwardBufferDuration = budget.forwardBufferSeconds
          continue
        }
        self.evictions += 1
        Log.info("evict \(entry.wasInUse ? "parked" : "prepared") player \(Log.short(url))")
        self.releasePlayer(of: entry)
      }
      if !assetSet.contains(url) {
        if entry.asset != nil {
          self.evictions += 1
          Log.info("evict prefetch \(Log.short(url))")
        }
        self.dropEntry(entry)
      }
    }

    for url in targets.prepared + targets.prefetch where !heldURLs.contains(url) {
      self.ensureAsset(url)
    }

    let queued = Set(ScopeRegistry.shared.mergedQueue())
    self.activeOnlyURLs.formIntersection(queued)

    if !self.pendingSetups(heldURLs: heldURLs).isEmpty {
      self.scheduleSetupPass()
    }
  }

  /// For changes made in the middle of an activation pass, so views aren't released while
  /// `ViewManager` is iterating them.
  func scheduleReconcile() {
    if self.isReconcileScheduled {
      return
    }
    self.isReconcileScheduled = true
    DispatchQueue.main.async { [weak self] in
      guard let self = self, self.isReconcileScheduled else {
        return
      }
      self.reconcile()
    }
  }

  /// URLs whose cached player the active or fullscreen view holds (or will build) don't take a
  /// slot; the rest of the merged queue fills the prepared budget, then the prefetched budget.
  private func computeTargets(views: [VideoView]) -> (prepared: [URL], prefetch: [URL]) {
    if self.isBackgrounded {
      return ([], [])
    }

    let budget = BudgetMonitor.shared.budget
    var exempt = Set<URL>()
    for view in views where view.isViewActive || view.isFullscreenPresented {
      guard let url = view.playerURL ?? view.url else {
        continue
      }
      // A view playing a second player for this URL leaves the cached one to other views, e.g.
      // the feed's player while a thread shows the same video.
      let cachedPlayer = self.entries[url]?.player
      if cachedPlayer == nil || cachedPlayer === view.player {
        exempt.insert(url)
      }
    }

    var prepared: [URL] = []
    var prefetch: [URL] = []
    for url in ScopeRegistry.shared.mergedQueue() where !exempt.contains(url) {
      if prepared.count < budget.prepared && !self.activeOnlyURLs.contains(url) {
        prepared.append(url)
      } else if prefetch.count < budget.prefetched {
        prefetch.append(url)
      } else if prepared.count >= budget.prepared {
        break
      }
    }
    return (prepared, prefetch)
  }

  /// Whether a player may stay alive without being active: it's the cache's player for its URL
  /// and the URL is a prepared target. Judged against the current state rather than the last
  /// reconcile, since the caller is usually changing it.
  func shouldKeep(_ player: AVPlayer, url: URL) -> Bool {
    return self.entries[url]?.player === player
      && self.computeTargets(views: ViewManager.shared.allViews()).prepared.contains(url)
  }

  // MARK: - prefetching

  /// Starts loading the asset's keys. Network only, so it isn't deferred while scrolling.
  private func ensureAsset(_ url: URL) {
    let entry = self.entry(for: url)
    if entry.asset != nil || entry.player != nil || entry.assetFailed {
      return
    }

    let asset = AVURLAsset(url: url)
    entry.asset = asset
    PlayerCache.loadKeys(of: asset) { [weak self] isPlayable, error in
      DispatchQueue.main.async {
        guard let self = self, let entry = self.entries[url], entry.asset === asset else {
          return
        }
        if isPlayable {
          entry.isAssetLoaded = true
          if self.preparedTargets.contains(url) {
            self.scheduleSetupPass()
          }
        } else {
          // Leave the error for the view to report if the video ever becomes active
          let nsError = error as NSError?
          Log.info(
            "prefetch failed \(Log.short(url)): \(nsError.map { "\($0.domain) \($0.code)" } ?? "not playable")"
          )
          entry.asset = nil
          entry.assetFailed = true
          self.activeOnlyURLs.insert(url)
        }
      }
    }
  }

  /// Loads `playable`, `duration` and `tracks` without blocking. `cancelLoading()` stops either
  /// path.
  private static func loadKeys(
    of asset: AVURLAsset, completion: @escaping (_ isPlayable: Bool, _ error: Error?) -> Void
  ) {
    if #available(iOS 15.0, tvOS 15.0, *) {
      Task {
        do {
          let (isPlayable, _, _) = try await asset.load(.isPlayable, .duration, .tracks)
          completion(isPlayable, nil)
        } catch {
          completion(false, error)
        }
      }
    } else {
      asset.loadValuesAsynchronously(forKeys: ["playable", "duration", "tracks"]) {
        var error: NSError?
        let status = asset.statusOfValue(forKey: "playable", error: &error)
        completion(status == .loaded && asset.isPlayable, error)
      }
    }
  }

  /// A loaded asset for building an active player's item faster, if we prefetched one.
  func loadedAsset(for url: URL) -> AVURLAsset? {
    guard let entry = self.entries[url], entry.isAssetLoaded else {
      return nil
    }
    return entry.asset
  }

  // MARK: - preparing

  /// Runs in the default run loop mode only, which UIKit leaves while a scroll view is tracking or
  /// decelerating, so players are never built mid-scroll. One player per pass.
  private func scheduleSetupPass() {
    if self.isSetupPassScheduled {
      return
    }
    self.isSetupPassScheduled = true
    RunLoop.main.perform(inModes: [.default]) { [weak self] in
      self?.runSetupPass()
    }
    // Blocks added this way don't wake the run loop on their own
    CFRunLoopWakeUp(CFRunLoopGetMain())
  }

  private func runSetupPass() {
    self.isSetupPassScheduled = false
    if self.isBackgrounded {
      return
    }

    let heldURLs = self.heldURLs()
    let pending = self.pendingSetups(heldURLs: heldURLs)
    guard let url = pending.first, let entry = self.entries[url], let asset = entry.asset else {
      return
    }

    self.buildPreparedPlayer(entry: entry, asset: asset)

    if pending.count > 1 {
      self.scheduleSetupPass()
    }
  }

  /// Prepared targets that still need a player and are ready to get one, best rank first.
  private func pendingSetups(heldURLs: Set<URL>) -> [URL] {
    return self.preparedTargets.filter { url in
      guard let entry = self.entries[url] else {
        return false
      }
      return entry.player == nil && entry.isAssetLoaded && !heldURLs.contains(url)
        && !self.activeOnlyURLs.contains(url)
    }
  }

  private func buildPreparedPlayer(entry: Entry, asset: AVURLAsset) {
    let budget = BudgetMonitor.shared.budget

    let item = AVPlayerItem(asset: asset)
    item.preferredForwardBufferDuration = budget.forwardBufferSeconds
    item.preferredMaximumResolution = PlayerCache.maximumResolution(height: budget.maxStartHeight)

    let player = AVPlayer(playerItem: item)
    PlayerCache.applyDefaults(player)

    entry.player = player
    entry.owner = nil
    entry.wasInUse = false
    entry.wasPreloaded = true
    entry.hasPlayed = false
    self.observeWhileIdle(entry)

    Log.info("prepare \(Log.short(entry.url))")
  }

  private func observeWhileIdle(_ entry: Entry) {
    entry.statusObservation?.invalidate()
    guard let item = entry.player?.currentItem else {
      return
    }
    let url = entry.url
    entry.statusObservation = item.observe(\.status, options: [.initial]) { [weak self] item, _ in
      DispatchQueue.main.async {
        self?.idleItemStatusChanged(url: url, item: item)
      }
    }
  }

  private func idleItemStatusChanged(url: URL, item: AVPlayerItem) {
    guard let entry = self.entries[url], entry.isIdle, entry.player?.currentItem === item,
      item.status == .failed
    else {
      return
    }
    // Never surfaces as onError: the view retries with a normal player if it becomes active
    self.reportPreparedFailure(
      url: url, error: item.error, preparedCount: self.nonActivePlayerCount())
    self.releasePlayer(of: entry, countWasted: false)
    self.scheduleReconcile()
  }

  // MARK: - views

  /// Hands a prepared or parked player to a view, if there's one for the URL that nobody's using.
  /// With `takeFromInactiveView` (for a view becoming active), an inactive view holding it hands
  /// it over, keeping its position.
  func checkout(url: URL, for view: VideoView, takeFromInactiveView: Bool = false) -> AVPlayer? {
    guard let entry = self.entries[url], let player = entry.player else {
      return nil
    }
    let owner = entry.owner
    if let owner = owner, !(takeFromInactiveView && owner.holdsInactivePlayer) {
      return nil
    }
    if player.status == .failed || player.currentItem == nil || player.currentItem?.status == .failed {
      // A holder finds out from its own item observer
      if owner == nil {
        self.releasePlayer(of: entry, countWasted: false)
      }
      return nil
    }
    if let owner = owner {
      owner.handOverPlayer()
      Log.info("hand over \(Log.short(url))")
    }

    entry.statusObservation?.invalidate()
    entry.statusObservation = nil
    entry.owner = view
    entry.wasInUse = true
    Log.info("take \(Log.short(url))")
    return player
  }

  /// A new player for a view that's becoming active without a prepared one. It joins the cache
  /// (so it can be parked later) unless another view already holds this URL's cached player.
  /// The caller gives it an item.
  func makeColdPlayer(url: URL, for view: VideoView) -> AVPlayer {
    let player = AVPlayer()
    PlayerCache.applyDefaults(player)

    let entry = self.entry(for: url)
    if entry.player == nil {
      entry.player = player
      entry.owner = view
      entry.wasInUse = true
      entry.wasPreloaded = false
      entry.hasPlayed = false
    }
    return player
  }

  /// A view is done with its player: park it if it's still worth keeping, otherwise release it.
  func checkin(player: AVPlayer, url: URL, failed: Bool) {
    player.pause()
    player.isMuted = true

    guard let entry = self.entries[url], entry.player === player else {
      // A second player for a URL whose cached player another view holds
      player.replaceCurrentItem(with: nil)
      return
    }

    entry.owner = nil
    let isHealthy =
      !failed && player.status != .failed && player.currentItem != nil
      && player.currentItem?.status != .failed
    if isHealthy && !self.isBackgrounded && self.shouldKeep(player, url: url) {
      entry.wasInUse = true
      player.currentItem?.preferredForwardBufferDuration =
        BudgetMonitor.shared.budget.forwardBufferSeconds
      self.observeWhileIdle(entry)
      Log.info("park \(Log.short(url))")
    } else {
      if isHealthy && entry.hasPlayed {
        Log.info("release \(Log.short(url)) (not kept)")
      }
      self.releasePlayer(of: entry, countWasted: !failed)
    }
    // Something else may fit in the budget now
    self.scheduleReconcile()
  }

  func markPlayed(_ player: AVPlayer, url: URL) {
    if let entry = self.entries[url], entry.player === player {
      entry.hasPlayed = true
    }
  }

  func recordActivation(wasPrepared: Bool) {
    if wasPrepared {
      self.preparedHits += 1
    } else {
      self.coldStarts += 1
    }
  }

  /// A preloaded player failed before it got to play. Decoder failures teach the budget how many
  /// players this device can keep around. `preparedCount` is the number of non-active players
  /// alive at the time, nil to not learn from it.
  func reportPreparedFailure(url: URL, error: Error?, preparedCount: Int?) {
    self.activeOnlyURLs.insert(url)

    let nsError = error as NSError?
    let isDecoderError = PlayerCache.isDecoderError(error)
    Log.notice(
      "prepared player failed \(Log.short(url)): \(nsError.map { "\($0.domain) \($0.code)" } ?? "unknown")\(isDecoderError ? " (decoder)" : "")"
    )
    if isDecoderError {
      self.decoderFailures += 1
      if let count = preparedCount, count > 0 {
        BudgetMonitor.shared.recordDecoderFailure(preparedCount: count)
      }
    }
  }

  /// Players that exist without being the active one: prepared, parked and held by inactive views.
  func nonActivePlayerCount() -> Int {
    let idle = self.entries.values.filter { $0.isIdle }.count
    let held = ViewManager.shared.allViews().filter { $0.holdsInactivePlayer }.count
    return idle + held
  }

  // MARK: - app state

  /// Only the active player survives backgrounding.
  func enterBackground() {
    self.isBackgrounded = true
    self.reconcile()
  }

  func enterForeground() {
    self.isBackgrounded = false
    self.reconcile()
  }

  /// A media services reset invalidates every player. Views rebuild their own.
  func releaseIdlePlayers() {
    for entry in self.entries.values where entry.isIdle {
      self.releasePlayer(of: entry, countWasted: false)
    }
    self.scheduleReconcile()
  }

  // MARK: - state

  func stateDictionary() -> [String: Any?] {
    let monitor = BudgetMonitor.shared
    let snapshot = monitor.snapshot
    let views = ViewManager.shared.allViews()

    var prepared = 0
    var parked = 0
    var prefetched = 0
    for entry in self.entries.values {
      if entry.isIdle {
        if entry.wasInUse {
          parked += 1
        } else {
          prepared += 1
        }
      } else if entry.player == nil && entry.asset != nil {
        prefetched += 1
      }
    }

    return [
      "tier": snapshot.tier.rawValue,
      "pressure": snapshot.pressure.name,
      "pressureReasons": snapshot.pressureReasons,
      "budget": snapshot.budget.dictionary,
      "learnedMaxPrepared": snapshot.learnedMaxPrepared,
      "isDataConstrained": monitor.isDataConstrained,
      "counts": [
        "inUse": views.filter { $0.player != nil }.count,
        "prepared": prepared,
        "parked": parked,
        "prefetched": prefetched,
      ],
      "stats": [
        "preparedHits": self.preparedHits,
        "coldStarts": self.coldStarts,
        "wastedPrepares": self.wastedPrepares,
        "evictions": self.evictions,
        "decoderFailures": self.decoderFailures,
      ],
    ]
  }

  // MARK: - helpers

  private func entry(for url: URL) -> Entry {
    if let entry = self.entries[url] {
      return entry
    }
    let entry = Entry(url: url)
    self.entries[url] = entry
    return entry
  }

  private func heldURLs() -> Set<URL> {
    var urls = Set<URL>()
    for view in ViewManager.shared.allViews() where view.player != nil {
      if let url = view.playerURL {
        urls.insert(url)
      }
    }
    return urls
  }

  private func releasePlayer(of entry: Entry, countWasted: Bool = true) {
    entry.statusObservation?.invalidate()
    entry.statusObservation = nil
    guard let player = entry.player else {
      return
    }
    if countWasted && entry.wasPreloaded && !entry.hasPlayed {
      self.wastedPrepares += 1
    }
    player.pause()
    player.replaceCurrentItem(with: nil)
    entry.player = nil
    entry.owner = nil
    entry.wasInUse = false
    entry.wasPreloaded = false
    entry.hasPlayed = false
  }

  private func dropEntry(_ entry: Entry) {
    self.releasePlayer(of: entry)
    entry.asset?.cancelLoading()
    self.entries.removeValue(forKey: entry.url)
  }

  static func applyDefaults(_ player: AVPlayer) {
    player.automaticallyWaitsToMinimizeStalling = false
    player.preventsDisplaySleepDuringVideoPlayback = true
    player.isMuted = true
  }

  /// `maxStartHeight` is for the video's short side, and feed videos can be portrait or landscape,
  /// so cap both dimensions at the matching 16:9 long side.
  static func maximumResolution(height: Int) -> CGSize {
    let longSide = (CGFloat(height) * 16 / 9).rounded(.up)
    return CGSize(width: longSide, height: longSide)
  }

  /// Media services resets are excluded: they break every player, not just ones we preloaded.
  static func isDecoderError(_ error: Error?) -> Bool {
    let codes: Set<Int> = [
      AVError.Code.decoderNotFound.rawValue,
      AVError.Code.decoderTemporarilyUnavailable.rawValue,
      AVError.Code.decodeFailed.rawValue,
    ]
    var current = error as NSError?
    while let error = current {
      if error.domain == AVFoundationErrorDomain && codes.contains(error.code) {
        return true
      }
      current = error.userInfo[NSUnderlyingErrorKey] as? NSError
    }
    return false
  }
}
