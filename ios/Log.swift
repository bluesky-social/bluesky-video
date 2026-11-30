import Foundation
import os.log

/// Logs under the `BlueskyVideo` category so budget changes, evictions and decoder failures can be
/// followed in Console.app or the Xcode console while debugging on a device.
enum Log {
  private static let log = OSLog(subsystem: "app.bsky.video", category: "BlueskyVideo")

  /// Budget, pressure and failure events. Persisted by the OS, so keep them infrequent.
  static func notice(_ message: @autoclosure () -> String) {
    os_log("%{public}@", log: log, type: .default, message())
  }

  /// Per-player events (prepares, parks, evictions). Shown in the Xcode console, and in Console.app
  /// with info messages enabled.
  static func info(_ message: @autoclosure () -> String) {
    os_log("%{public}@", log: log, type: .info, message())
  }

  /// Shortens a URL for logging, playlist URLs are long and mostly identical.
  static func short(_ url: URL?) -> String {
    guard let url = url else {
      return "nil"
    }
    let parts = url.pathComponents.filter { $0 != "/" }
    return parts.suffix(2).joined(separator: "/")
  }
}
