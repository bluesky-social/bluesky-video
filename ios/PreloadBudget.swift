import Foundation
import Network
import UIKit
import os

enum DeviceTier: String {
  case high
  case mid
  case low
}

enum Pressure: Int, Comparable {
  case normal = 0
  case elevated = 1
  case critical = 2

  var name: String {
    switch self {
    case .normal: return "normal"
    case .elevated: return "elevated"
    case .critical: return "critical"
    }
  }

  init?(name: String) {
    switch name {
    case "normal": self = .normal
    case "elevated": self = .elevated
    case "critical": self = .critical
    default: return nil
    }
  }

  static func < (lhs: Pressure, rhs: Pressure) -> Bool {
    return lhs.rawValue < rhs.rawValue
  }
}

/// How far down the preload queues the cache goes. See `docs/feed-preloading.md`.
struct Budget: Equatable {
  /// Players that exist without being the active one: prepared, parked, and players held by
  /// inactive views.
  var prepared: Int
  var prefetched: Int
  /// Forward buffer for players that aren't playing.
  var forwardBufferSeconds: Double
  /// Cap on the variant height an inactive player starts on.
  var maxStartHeight: Int

  static func forTier(_ tier: DeviceTier) -> Budget {
    switch tier {
    case .high:
      return Budget(prepared: 2, prefetched: 3, forwardBufferSeconds: 4, maxStartHeight: 1080)
    case .mid:
      return Budget(prepared: 1, prefetched: 2, forwardBufferSeconds: 3, maxStartHeight: 720)
    case .low:
      return Budget(prepared: 0, prefetched: 1, forwardBufferSeconds: 2, maxStartHeight: 480)
    }
  }

  var dictionary: [String: Any] {
    return [
      "prepared": prepared,
      "prefetched": prefetched,
      "forwardBufferSeconds": forwardBufferSeconds,
      "maxStartHeight": maxStartHeight,
    ]
  }
}

/// What `onBudgetChange` reports. A new event is only sent when this changes.
struct BudgetSnapshot: Equatable {
  let tier: DeviceTier
  let pressure: Pressure
  let pressureReasons: [String]
  let budget: Budget
  let learnedMaxPrepared: Int?

  var dictionary: [String: Any?] {
    return [
      "tier": tier.rawValue,
      "pressure": pressure.name,
      "pressureReasons": pressureReasons,
      "budget": budget.dictionary,
      "learnedMaxPrepared": learnedMaxPrepared,
    ]
  }
}

/// Works out the preload budget from the device tier, memory/thermal/power pressure, Low Data Mode
/// and what decoder failures have taught us about this device. Main thread only.
final class BudgetMonitor {
  static let shared = BudgetMonitor()

  /// Forward buffer for inactive players under elevated pressure.
  private static let minimumForwardBufferSeconds: Double = 1
  /// Below this much headroom before the app hits its memory limit, preloading backs off.
  private static let lowAvailableMemoryBytes: UInt64 = 150 * 1024 * 1024
  /// How long pressure has to stay quiet before it steps down a level.
  private static let recoveryStepSeconds: TimeInterval = 30
  private static let learnedCapDefaultsKey = "BlueskyVideo.learnedMaxPrepared"

  let deviceTier: DeviceTier = BudgetMonitor.computeDeviceTier()
  private(set) var isDataConstrained = false
  private(set) var learnedMaxPrepared: Int?

  private var debugTier: DeviceTier?
  private var debugPressure: Pressure?

  /// One entry per pressure reason. Ongoing signals (thermal state, low power mode, an
  /// unresolved memory pressure event) hold their level; the rest step down a level every
  /// `recoveryStepSeconds` after they were last seen.
  private struct Signal {
    var level: Pressure
    var lastSeen: Date
    var isOngoing: Bool
  }
  private var signals: [String: Signal] = [:]
  private var recoveryWorkItem: DispatchWorkItem?

  private var memoryPressureSource: DispatchSourceMemoryPressure?
  private var pathMonitor: NWPathMonitor?
  private var observers: [NSObjectProtocol] = []
  private var isStarted = false

  private var lastSnapshot: BudgetSnapshot?
  private var listeners: [(BudgetSnapshot) -> Void] = []

  private init() {
    self.learnedMaxPrepared = BudgetMonitor.loadLearnedCap()
  }

  // MARK: - public

  var tier: DeviceTier {
    return self.debugTier ?? self.deviceTier
  }

  var pressure: Pressure {
    if let debugPressure = self.debugPressure {
      return debugPressure
    }
    return self.activeSignals().values.max() ?? .normal
  }

  var pressureReasons: [String] {
    if self.debugPressure != nil {
      return ["debug-override"]
    }
    return self.activeSignals().keys.sorted()
  }

  var budget: Budget {
    var budget = Budget.forTier(self.tier)

    switch self.pressure {
    case .normal:
      break
    case .elevated:
      budget.prepared = min(budget.prepared, 1)
      budget.prefetched = min(budget.prefetched, 1)
      budget.forwardBufferSeconds = min(
        budget.forwardBufferSeconds, BudgetMonitor.minimumForwardBufferSeconds)
    case .critical:
      budget.prepared = 0
      budget.prefetched = 0
      budget.forwardBufferSeconds = min(
        budget.forwardBufferSeconds, BudgetMonitor.minimumForwardBufferSeconds)
    }

    if self.isDataConstrained {
      budget.prepared = min(budget.prepared, 1)
      budget.prefetched = 0
      budget.maxStartHeight = min(budget.maxStartHeight, 480)
    }

    if let learned = self.learnedMaxPrepared {
      budget.prepared = min(budget.prepared, learned)
    }

    return budget
  }

  var snapshot: BudgetSnapshot {
    return BudgetSnapshot(
      tier: self.tier,
      pressure: self.pressure,
      pressureReasons: self.pressureReasons,
      budget: self.budget,
      learnedMaxPrepared: self.learnedMaxPrepared
    )
  }

  func addListener(_ listener: @escaping (BudgetSnapshot) -> Void) {
    self.listeners.append(listener)
  }

  /// Starts observing the system. Safe to call more than once.
  func start() {
    if self.isStarted {
      return
    }
    self.isStarted = true
    self.lastSnapshot = self.snapshot

    Log.notice(
      "device tier \(self.deviceTier.rawValue) (\(ProcessInfo.processInfo.physicalMemory / 1024 / 1024) MB), learned cap \(self.learnedMaxPrepared.map(String.init) ?? "none")"
    )

    let center = NotificationCenter.default

    self.observers.append(
      center.addObserver(
        forName: UIApplication.didReceiveMemoryWarningNotification, object: nil, queue: .main
      ) { [weak self] _ in
        self?.recordEvent("memory-warning", level: .critical)
      })

    self.observers.append(
      center.addObserver(
        forName: ProcessInfo.thermalStateDidChangeNotification, object: nil, queue: .main
      ) { [weak self] _ in
        self?.updateThermalState()
      })
    self.updateThermalState()

    #if os(iOS)
      self.observers.append(
        center.addObserver(
          forName: Notification.Name.NSProcessInfoPowerStateDidChange, object: nil, queue: .main
        ) { [weak self] _ in
          self?.updateLowPowerMode()
        })
      self.updateLowPowerMode()
    #endif

    let source = DispatchSource.makeMemoryPressureSource(
      eventMask: [.normal, .warning, .critical], queue: .main)
    source.setEventHandler { [weak self, weak source] in
      guard let self = self, let event = source?.data else {
        return
      }
      if event.contains(.critical) {
        self.setOngoing("memory-pressure", level: .critical, ongoing: true)
      } else if event.contains(.warning) {
        self.setOngoing("memory-pressure", level: .elevated, ongoing: true)
      } else if event.contains(.normal) {
        // Start stepping down from whatever level the pressure reached
        self.setOngoing("memory-pressure", level: nil, ongoing: false)
      }
    }
    source.resume()
    self.memoryPressureSource = source

    let monitor = NWPathMonitor()
    monitor.pathUpdateHandler = { [weak self] path in
      let isConstrained = path.isConstrained
      DispatchQueue.main.async {
        guard let self = self, self.isDataConstrained != isConstrained else {
          return
        }
        self.isDataConstrained = isConstrained
        Log.notice("data constrained: \(isConstrained)")
        self.emitIfChanged()
      }
    }
    monitor.start(queue: DispatchQueue(label: "app.bsky.video.path-monitor", qos: .utility))
    self.pathMonitor = monitor
  }

  /// Checks the app's remaining memory headroom. Called whenever a queue is applied, since iOS
  /// doesn't notify us before it gets low.
  func checkAvailableMemory() {
    let available = os_proc_available_memory()
    // 0 means there's no limit to measure against, e.g. in the simulator
    if available > 0 && UInt64(available) < BudgetMonitor.lowAvailableMemoryBytes {
      self.recordEvent("low-memory", level: .elevated)
    }
  }

  /// A prepared (not active) player failed to decode with `preparedCount` non-active players
  /// alive, so this device can't sustain that many. Never raises an existing cap.
  func recordDecoderFailure(preparedCount: Int) {
    let cap = max(0, preparedCount - 1)
    if let existing = self.learnedMaxPrepared, existing <= cap {
      return
    }
    self.learnedMaxPrepared = cap
    BudgetMonitor.saveLearnedCap(cap)
    Log.notice("decoder failure with \(preparedCount) prepared players, learned cap now \(cap)")
    self.emitIfChanged()
  }

  func setDebugOverrides(tier: DeviceTier?, pressure: Pressure?) {
    self.debugTier = tier
    self.debugPressure = pressure
    Log.notice(
      "debug overrides: tier \(tier?.rawValue ?? "none"), pressure \(pressure?.name ?? "none")")
    self.emitIfChanged()
  }

  // MARK: - signals

  private func recordEvent(_ reason: String, level: Pressure) {
    let now = Date()
    let current = self.decayedLevel(self.signals[reason], at: now) ?? .normal
    self.signals[reason] = Signal(level: max(current, level), lastSeen: now, isOngoing: false)
    self.signalsChanged()
  }

  /// `level` nil keeps the reason's current level, i.e. only changes whether it's ongoing.
  private func setOngoing(_ reason: String, level: Pressure?, ongoing: Bool) {
    let now = Date()
    if ongoing, let level = level {
      self.signals[reason] = Signal(level: level, lastSeen: now, isOngoing: true)
    } else if var signal = self.signals[reason], signal.isOngoing {
      if let level = level {
        signal.level = level
      }
      signal.isOngoing = ongoing
      signal.lastSeen = now
      self.signals[reason] = signal
    } else {
      return
    }
    self.signalsChanged()
  }

  private func updateThermalState() {
    let state = ProcessInfo.processInfo.thermalState
    let isHot = state == .serious || state == .critical
    self.setOngoing("thermal", level: .elevated, ongoing: isHot)
  }

  #if os(iOS)
    private func updateLowPowerMode() {
      let isLowPower = ProcessInfo.processInfo.isLowPowerModeEnabled
      self.setOngoing("low-power", level: .elevated, ongoing: isLowPower)
    }
  #endif

  private func decayedLevel(_ signal: Signal?, at now: Date) -> Pressure? {
    guard let signal = signal else {
      return nil
    }
    if signal.isOngoing {
      return signal.level
    }
    let steps = Int(now.timeIntervalSince(signal.lastSeen) / BudgetMonitor.recoveryStepSeconds)
    let level = signal.level.rawValue - steps
    return level > Pressure.normal.rawValue ? Pressure(rawValue: level) : nil
  }

  private func activeSignals() -> [String: Pressure] {
    let now = Date()
    var result: [String: Pressure] = [:]
    for (reason, signal) in self.signals {
      if let level = self.decayedLevel(signal, at: now) {
        result[reason] = level
      }
    }
    return result
  }

  private func signalsChanged() {
    let now = Date()
    self.signals = self.signals.filter { self.decayedLevel($0.value, at: now) != nil }
    self.scheduleRecovery()
    self.emitIfChanged()
  }

  /// Wakes up when the next decaying signal steps down. Uses the main queue rather than a Timer,
  /// which wouldn't fire while the user is scrolling.
  private func scheduleRecovery() {
    self.recoveryWorkItem?.cancel()
    self.recoveryWorkItem = nil

    let now = Date()
    let step = BudgetMonitor.recoveryStepSeconds
    let delays = self.signals.values.filter { !$0.isOngoing }.map { signal -> TimeInterval in
      let elapsed = now.timeIntervalSince(signal.lastSeen)
      return step - elapsed.truncatingRemainder(dividingBy: step)
    }
    guard let delay = delays.min() else {
      return
    }

    let workItem = DispatchWorkItem { [weak self] in
      self?.recoveryWorkItem = nil
      self?.signalsChanged()
    }
    self.recoveryWorkItem = workItem
    // A little slack so the signal has definitely crossed the step boundary
    DispatchQueue.main.asyncAfter(deadline: .now() + delay + 0.05, execute: workItem)
  }

  private func emitIfChanged() {
    let snapshot = self.snapshot
    if snapshot == self.lastSnapshot {
      return
    }
    let previous = self.lastSnapshot
    self.lastSnapshot = snapshot

    if previous?.pressure != snapshot.pressure || previous?.pressureReasons != snapshot.pressureReasons {
      Log.notice(
        "pressure \(snapshot.pressure.name) [\(snapshot.pressureReasons.joined(separator: ", "))]")
    }
    let budget = snapshot.budget
    Log.notice(
      "budget: tier \(snapshot.tier.rawValue), prepared \(budget.prepared), prefetched \(budget.prefetched), buffer \(budget.forwardBufferSeconds)s, maxStartHeight \(budget.maxStartHeight)"
    )

    for listener in self.listeners {
      listener(snapshot)
    }
  }

  // MARK: - tier

  /// `physicalMemory` reports a bit less than the marketed size (a 4 GB iPhone reports ~3.6 GiB),
  /// so the thresholds have some slack above the nominal 3 GB / 4 GB.
  private static func computeDeviceTier() -> DeviceTier {
    let gib = Double(ProcessInfo.processInfo.physicalMemory) / 1024 / 1024 / 1024
    if gib <= 3.25 {
      return .low
    }
    if gib <= 4.25 {
      return .mid
    }
    return .high
  }

  // MARK: - learned cap persistence

  /// Keyed by app version, since an update can change how many decoders we can get away with.
  private static var appVersion: String {
    let info = Bundle.main.infoDictionary
    let version = info?["CFBundleShortVersionString"] as? String ?? "?"
    let build = info?["CFBundleVersion"] as? String ?? "?"
    return "\(version) (\(build))"
  }

  private static func loadLearnedCap() -> Int? {
    let defaults = UserDefaults.standard
    guard let stored = defaults.dictionary(forKey: learnedCapDefaultsKey) else {
      return nil
    }
    guard stored["appVersion"] as? String == appVersion, let value = stored["value"] as? Int else {
      defaults.removeObject(forKey: learnedCapDefaultsKey)
      return nil
    }
    return value
  }

  private static func saveLearnedCap(_ value: Int) {
    UserDefaults.standard.set(
      ["appVersion": appVersion, "value": value], forKey: learnedCapDefaultsKey)
  }
}
