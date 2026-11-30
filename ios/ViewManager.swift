//
//  ViewManager.swift
//  BlueskyVideo
//
//  Created by Hailey on 9/10/24.
//

import AVFoundation
import UIKit

/// Picks the active video natively from on-screen geometry, without JS round trips.
///
/// Every scroll view enclosing a registered video view is observed (KVO on `contentOffset`), and
/// changes are coalesced into at most one pass per main queue turn, which UIKit runs while the
/// finger is down too. A pass only re-measures views under the scroll views that moved, plus
/// anything explicitly marked dirty, and keeps the last measurement for the rest.
///
/// A view becomes active at >= 0.5 visible and stays active until it drops below 0.3. A more
/// visible view only takes over if it beats the current one by `switchMargin`, so two videos in
/// one post don't flap. Tapping a video (or `forceTakeover`) makes it sticky until it drops
/// below 0.3.
class ViewManager: Manager<VideoView> {
  static let shared = ViewManager()

  private static let activateThreshold: CGFloat = 0.5
  private static let deactivateThreshold: CGFloat = 0.3
  private static let switchMargin: CGFloat = 0.15

  private weak var currentlyActiveView: VideoView?

  private final class ObservedScrollView {
    weak var scrollView: UIScrollView?
    let views = NSHashTable<VideoView>.weakObjects()
    var observation: NSKeyValueObservation?
  }

  private var observedScrollViews: [ObjectIdentifier: ObservedScrollView] = [:]
  private var dirtyScrollViews: Set<ObjectIdentifier> = []
  private let dirtyViews = NSHashTable<VideoView>.weakObjects()
  private var needsFullPass = false
  private var isPassScheduled = false

  var activeView: VideoView? {
    return self.currentlyActiveView
  }

  func allViews() -> [VideoView] {
    return (self.getEnumerator()?.allObjects as? [VideoView]) ?? []
  }

  override func add(_ object: VideoView) {
    super.add(object)
    self.observeScrollViews(around: object)
    self.markDirty(object)
  }

  override func remove(_ object: VideoView) {
    super.remove(object)

    if self.currentlyActiveView === object {
      self.currentlyActiveView = nil
      _ = object.setIsCurrentlyActive(active: false)
    }
    object.isActivationSticky = false
    object.isActivationCandidate = false

    for (key, observed) in self.observedScrollViews {
      observed.views.remove(object)
      if observed.views.allObjects.isEmpty || observed.scrollView == nil {
        observed.observation?.invalidate()
        self.observedScrollViews.removeValue(forKey: key)
      }
    }

    // Another view may take over
    self.scheduleFullPass()
    PlayerCache.shared.scheduleReconcile()
  }

  /// Recomputes from scratch. Called from JS, and when scopes or insets change.
  func updateActiveView() {
    self.scheduleFullPass()
  }

  /// The view's geometry or eligibility changed without a scroll (layout, URL, scope).
  func markDirty(_ view: VideoView) {
    self.dirtyViews.add(view)
    self.schedulePass()
  }

  /// Makes a view active right away and keeps it active until it drops below the deactivate
  /// threshold, e.g. after the user tapped it.
  func setActiveView(_ view: VideoView, sticky: Bool = true) {
    if sticky {
      view.isActivationSticky = true
    }
    if self.currentlyActiveView === view {
      return
    }
    if let current = self.currentlyActiveView {
      if !current.setIsCurrentlyActive(active: false) {
        // Fullscreen keeps its slot
        return
      }
      current.isActivationSticky = false
      self.currentlyActiveView = nil
    }
    if view.setIsCurrentlyActive(active: true) {
      self.currentlyActiveView = view
    }
    PlayerCache.shared.scheduleReconcile()
  }

  /// Deactivates a scope's active view right away when the scope is disabled.
  func scopeEnablementChanged() {
    if let current = self.currentlyActiveView, !ScopeRegistry.shared.isEnabled(current.scope),
      current.setIsCurrentlyActive(active: false)
    {
      current.isActivationSticky = false
      self.currentlyActiveView = nil
      PlayerCache.shared.scheduleReconcile()
    }
    self.scheduleFullPass()
  }

  /// See `VideoView.reloadIfFailed`.
  func reloadFailedViews(wasPlayingPlayer: AVPlayer?) {
    for view in self.allViews() {
      view.reloadIfFailed(wasPlayingPlayer: wasPlayingPlayer)
    }
  }

  /// Rebuilds every player, which a media services reset leaves unusable.
  func reloadAllViews() {
    for view in self.allViews() {
      view.reload()
    }
  }

  // MARK: - passes

  private func scheduleFullPass() {
    self.needsFullPass = true
    self.schedulePass()
  }

  /// The main queue keeps being serviced while a scroll view tracks, unlike the default run loop
  /// mode, so activation doesn't freeze while dragging.
  private func schedulePass() {
    if self.isPassScheduled {
      return
    }
    self.isPassScheduled = true
    DispatchQueue.main.async { [weak self] in
      self?.runPass()
    }
  }

  private func runPass() {
    self.isPassScheduled = false

    let views = self.allViews()
    if self.needsFullPass {
      for view in views {
        self.measure(view)
      }
    } else {
      var measured = Set<ObjectIdentifier>()
      for key in self.dirtyScrollViews {
        for view in self.observedScrollViews[key]?.views.allObjects ?? []
        where measured.insert(ObjectIdentifier(view)).inserted {
          self.measure(view)
        }
      }
      for view in self.dirtyViews.allObjects where measured.insert(ObjectIdentifier(view)).inserted {
        if self.has(view) {
          self.measure(view)
        }
      }
    }
    let scrolled = self.dirtyScrollViews
    self.needsFullPass = false
    self.dirtyScrollViews.removeAll()
    self.dirtyViews.removeAllObjects()

    self.chooseActiveView(from: views, scrolled: scrolled)
  }

  /// `scrolled`: the observed scroll views whose content offset changed since the last pass.
  private func chooseActiveView(from views: [VideoView], scrolled: Set<ObjectIdentifier>) {
    var best: VideoView?
    for view in views where view.isActivationCandidate {
      if view.activationVisibility < ViewManager.activateThreshold {
        continue
      }
      guard let currentBest = best else {
        best = view
        continue
      }
      if view.activationVisibility > currentBest.activationVisibility
        || (view.activationVisibility == currentBest.activationVisibility
          && view.activationMinY < currentBest.activationMinY)
      {
        best = view
      }
    }

    if let current = self.currentlyActiveView {
      if current.isFullscreenPresented {
        return
      }
      let currentVisibility = current.isActivationCandidate ? current.activationVisibility : 0
      if currentVisibility >= ViewManager.deactivateThreshold {
        guard let best = best, best !== current, !current.isActivationSticky,
          best.activationVisibility > currentVisibility + ViewManager.switchMargin
        else {
          return
        }
      } else if current.isActivationCandidate
        && scrolled.contains(where: { self.observedScrollViews[$0]?.views.contains(current) == true })
      {
        // Scrolled away rather than covered, unmounted or moved by a screen transition: rank
        // what's ahead normally
        ScopeRegistry.shared.setLastActiveURL(nil, scope: current.scope)
      }
    }

    self.switchActiveView(to: best)
  }

  private func switchActiveView(to view: VideoView?) {
    if view === self.currentlyActiveView {
      return
    }
    if let current = self.currentlyActiveView {
      if !current.setIsCurrentlyActive(active: false) {
        return
      }
      current.isActivationSticky = false
      self.currentlyActiveView = nil
    }
    if let view = view, view.setIsCurrentlyActive(active: true) {
      self.currentlyActiveView = view
    }
    PlayerCache.shared.scheduleReconcile()
  }

  /// Visible fraction of the view within its nearest scroll view's visible rect, less the scope's
  /// activation insets, clipped to the window.
  private func measure(_ view: VideoView) {
    guard let window = view.window, ScopeRegistry.shared.isEnabled(view.scope),
      !ViewManager.isHiddenInHierarchy(view)
    else {
      view.isActivationCandidate = false
      view.activationVisibility = 0
      return
    }

    let frame = view.convert(view.bounds, to: nil)
    let area = frame.width * frame.height
    if area <= 0 {
      view.isActivationCandidate = false
      view.activationVisibility = 0
      return
    }

    var visibleRect = window.bounds
    if let scrollView = view.nearestScrollView, scrollView.window === window {
      visibleRect = visibleRect.intersection(scrollView.convert(scrollView.bounds, to: nil))
    }
    let insets = ScopeRegistry.shared.insets(for: view.scope)
    visibleRect.origin.y += insets.top
    visibleRect.size.height = max(0, visibleRect.height - insets.top - insets.bottom)

    let intersection = frame.intersection(visibleRect)
    let visibleArea = intersection.isNull ? 0 : intersection.width * intersection.height

    view.isActivationCandidate = true
    view.activationVisibility = min(1, visibleArea / area)
    view.activationMinY = frame.minY
  }

  private static func isHiddenInHierarchy(_ view: UIView) -> Bool {
    var current: UIView? = view
    while let candidate = current, !(candidate is UIWindow) {
      if candidate.isHidden || candidate.alpha < 0.01 {
        return true
      }
      current = candidate.superview
    }
    return false
  }

  // MARK: - scroll observation

  private func observeScrollViews(around view: VideoView) {
    var nearest: UIScrollView?
    var superview = view.superview
    while let current = superview {
      if let scrollView = current as? UIScrollView {
        if nearest == nil {
          nearest = scrollView
        }
        let key = ObjectIdentifier(scrollView)
        let observed: ObservedScrollView
        if let existing = self.observedScrollViews[key], existing.scrollView === scrollView {
          observed = existing
        } else {
          // A new scroll view, or a new one reusing a deallocated one's address
          self.observedScrollViews[key]?.observation?.invalidate()
          observed = ObservedScrollView()
          observed.scrollView = scrollView
          observed.observation = scrollView.observe(\.contentOffset, options: []) {
            [weak self] _, _ in
            self?.scrollViewDidScroll(key)
          }
          self.observedScrollViews[key] = observed
        }
        observed.views.add(view)
      }
      superview = current.superview
    }
    view.nearestScrollView = nearest
  }

  private func scrollViewDidScroll(_ key: ObjectIdentifier) {
    if Thread.isMainThread {
      self.dirtyScrollViews.insert(key)
      self.schedulePass()
    } else {
      DispatchQueue.main.async { [weak self] in
        self?.dirtyScrollViews.insert(key)
        self?.schedulePass()
      }
    }
  }
}
