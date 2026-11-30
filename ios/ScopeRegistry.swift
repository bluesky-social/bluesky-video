import UIKit

/// Per-scope state set from JS: the ranked preload queue, whether activation is enabled, and the
/// activation insets. Main thread only.
final class ScopeRegistry {
  static let shared = ScopeRegistry()

  static let defaultScope = "default"

  private var queues: [String: [URL]] = [:]
  /// Scopes in the order their queues were last set, most recent first. Breaks ties between
  /// scopes when merging, on the basis that the screen the user is looking at updates most.
  private var queueOrder: [String] = []
  private var disabledScopes: Set<String> = []
  private var activationInsets: [String: UIEdgeInsets] = [:]
  private var lastActiveURLs: [String: URL] = [:]

  func setQueue(scope: String, urls: [String]) {
    var seen = Set<URL>()
    let parsed = urls.compactMap { URL(string: $0) }.filter { seen.insert($0).inserted }
    self.queues[scope] = parsed
    self.queueOrder.removeAll { $0 == scope }
    self.queueOrder.insert(scope, at: 0)
  }

  /// Returns whether anything changed.
  @discardableResult
  func setEnabled(scope: String, enabled: Bool) -> Bool {
    if enabled {
      return self.disabledScopes.remove(scope) != nil
    }
    return self.disabledScopes.insert(scope).inserted
  }

  func setInsets(scope: String, top: CGFloat, bottom: CGFloat) {
    self.activationInsets[scope] = UIEdgeInsets(
      top: max(0, top), left: 0, bottom: max(0, bottom), right: 0)
  }

  func clear(scope: String) {
    self.queues.removeValue(forKey: scope)
    self.queueOrder.removeAll { $0 == scope }
    self.disabledScopes.remove(scope)
    self.activationInsets.removeValue(forKey: scope)
    self.lastActiveURLs.removeValue(forKey: scope)
  }

  /// Set on activation, cleared (nil) when the view is scrolled away. See `rankedQueue`.
  func setLastActiveURL(_ url: URL?, scope: String) {
    self.lastActiveURLs[scope] = url
  }

  /// The video someone just watched is the likeliest to come back (back navigation, a lightbox),
  /// so it goes first while JS still queues it.
  private func rankedQueue(_ scope: String) -> [URL]? {
    guard let queue = self.queues[scope], let url = self.lastActiveURLs[scope],
      queue.first != url, let index = queue.firstIndex(of: url)
    else {
      return self.queues[scope]
    }
    var ranked = queue
    ranked.remove(at: index)
    ranked.insert(url, at: 0)
    return ranked
  }

  func isEnabled(_ scope: String) -> Bool {
    return !self.disabledScopes.contains(scope)
  }

  func insets(for scope: String) -> UIEdgeInsets {
    return self.activationInsets[scope] ?? .zero
  }

  /// Every scope's queue merged into one ranking: enabled scopes first, interleaved by rank, then
  /// disabled scopes the same way. A URL in several queues keeps its best position.
  func mergedQueue() -> [URL] {
    let enabled = self.queueOrder.filter { self.isEnabled($0) }
    let disabled = self.queueOrder.filter { !self.isEnabled($0) }

    var seen = Set<URL>()
    var result: [URL] = []
    for group in [enabled, disabled] {
      let lists = group.compactMap { self.rankedQueue($0) }
      let longest = lists.map { $0.count }.max() ?? 0
      for rank in 0..<longest {
        for list in lists where rank < list.count {
          let url = list[rank]
          if seen.insert(url).inserted {
            result.append(url)
          }
        }
      }
    }
    return result
  }
}
