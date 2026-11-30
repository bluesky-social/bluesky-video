# Feed video preloading and activation

Design for preloading feed videos ahead of time and picking the active video
natively. The JS surface is in `src/BlueskyVideoModule.ts` and
`src/BlueskyVideo.types.ts`; this doc is the contract both native
implementations follow.

## Split of responsibilities

- **JS decides what to preload**, from feed data rather than pixels, so it can
  look a screen or two ahead regardless of whether cells are mounted or
  clipped. It sends a short ranked list of URLs per scope with
  `setPreloadQueue(scope, urls)`.
- **Native decides what plays**, from on-screen geometry per video view
  (scroll observation, no JS round trips).
- **Native decides how much it can afford** (the budget). JS never sees the
  budget except for debugging.
- **JS turns scopes on and off** (screen focus, overlays) with
  `setScopeEnabled`.

## Player cache (keyed by URL)

One cache of players for the whole app, keyed by URL. Each entry is in one of
these states:

| state | what it holds |
|---|---|
| `prefetched` | no player. Media metadata/playlists (and ideally the first segment) fetched. iOS: an `AVURLAsset` with `playable` (and `duration`/`tracks`) loaded asynchronously. Android: a media3 `DefaultPreloadManager` entry (preload up to the first segment / tracks selected), no ExoPlayer instance. |
| `prepared` | a paused player with the item loaded and ready (first frame decodable). iOS: `AVPlayer` + `AVPlayerItem`, status `readyToPlay`, paused, not attached to a layer. Android: an `ExoPlayer` with the media source set and `prepare()`d, `playWhenReady=false`. |
| `inUse` | the player is attached to a view (`BlueskyVideoView`). Never evicted. |
| `parked` | was `inUse`, the view detached (unmounted, clipped, recycled) but its URL is still in a queue. Keeps position. Counts towards the `prepared` budget. |

Rules:

- When a view attaches to a window with a URL (or its URL changes), it takes
  the cached `prepared`/`parked` player for that URL if no other view is using
  it, and shows its frame immediately, paused. Otherwise (no cache entry, or
  another view holds it) it behaves as today: it creates its own player when it
  becomes active. A `prefetched` entry should be used to speed that up (iOS:
  build the item from the already-loaded asset; Android: take the media source
  from the preload manager).
- A view that becomes active also takes the cached player from an inactive view
  holding it (a handover), e.g. a thread opened over the feed showing the same
  video. Fullscreen and active views never hand theirs over.
- A taken prepared, parked or handed-over player keeps its position (no seek to
  0): it's the same video, so it continues where it was.
- When a view detaches: if its URL is still in any queue and the budget allows,
  the player becomes `parked` (paused, detached from the layer/surface);
  otherwise it's released.
- Evict in reverse rank order. Never evict `inUse`. Release, don't pool, players
  beyond the budget.
- Existing behaviour to keep: muting, `beginMuted`, `autoplay=false`,
  `forceTakeover`, fullscreen, audio session / audio focus handling, the
  playback robustness fixes in this branch's parent (stall recovery, failed
  players rebuilt on foreground, media services reset), `onTimeRemainingChange`,
  `onError`.

## Preload queues

`setPreloadQueue(scope, urls)` replaces that scope's ranked list. JS sends ~6
URLs: videos on screen first, then the next ones in the scroll direction, then
one behind. Queues from all scopes are merged: enabled scopes first
(interleaved by rank), then disabled scopes' queues after them. Duplicate URLs
keep their best rank.

Native also moves each scope's last active URL to the front of that scope's
queue, if the queue still contains it: the video someone just watched is the
likeliest to come back (back navigation, a lightbox). It's forgotten once its
view is scrolled away, so it doesn't hold a slot that the next video ahead
needs. Only a scroll of the view's own scroll containers counts (Android: a
container that moved in that pass; iOS: a `contentOffset` change). Being
covered, unmounted, moved by a screen transition or having its scope disabled
doesn't count.

Applying the merged queue against the budget:

```ts
// inUse: URLs whose cached player an active or fullscreen view holds (or will
// build). A view playing a private second player for a URL doesn't count, so
// the cached one stays prepared or parked for the views that share it.
const queue = mergedQueue.filter(url => !inUse.has(url))
ensurePrepared(queue.slice(0, budget.prepared))
ensurePrefetched(queue.slice(budget.prepared, budget.prepared + budget.prefetched))
evictEverythingElse() // except inUse
```

- Setup work (creating a player, building an item) is deferred while the user
  is scrolling or flinging: iOS via `RunLoop.main.perform(inModes: [.default])`
  (doesn't run during `.tracking`), Android via `Looper.myQueue().addIdleHandler`
  or by waiting for `SCROLL_STATE_IDLE`. At most one player setup per pass, so a
  queue change never builds several players in one frame. Prefetching (network
  only) can start immediately.
- Teardown/eviction can happen immediately.
- `clearScope(scope)` drops its queue, enabled flag and insets.

## Activation (native, per view)

Candidates: views attached to a window, whose scope is enabled, that are not
hidden. For each, visible fraction = area of the view's frame intersected with
the visible rect of its nearest enclosing scroll view (minus that scope's
activation insets, and clipped to the screen/window) divided by the view's
area.

- Becomes active at >= 0.5 visible. Stays active until it drops below 0.3
  (hysteresis), so two videos in one post don't flap. Among candidates
  >= 0.5, the most visible wins; ties go to the topmost. A newly winning view
  only replaces the current active one if the current one dropped below 0.3 or
  the new one is strictly more visible by a margin (e.g. > 0.15).
- **Tap override:** `togglePlayback()` on a non-active view makes it active
  and sticky until it drops below 0.3.
- Recompute is triggered by scroll observation of the enclosing scroll views
  (iOS: KVO on `contentOffset`; Android: `ViewTreeObserver.OnScrollChangedListener`
  or `RecyclerView`/`ScrollView` scroll listeners), coalesced to at most one
  pass per frame; also on view attach/detach, URL change, scope enable/insets
  change and `updateActiveVideoViewAsync()`. Observers are removed when no
  views need them.
- **No freeze while dragging.** Recompute keeps running while the finger is
  down. Keep it cheap: read the window's visible display frame once per pass,
  not per view (on Android `getWindowVisibleDisplayFrame` is a Binder call), and
  only walk views registered under the scroll view that moved.
- Deactivation pauses immediately. Activation plays immediately if the view
  already has a prepared/parked player; if it would have to build a player from
  scratch while scrolling, defer the build until scrolling settles (the video
  shows its poster in the meantime).
- `onActiveChange` gains `wasPrepared` when becoming active: true if a
  prepared/parked player was already attached or available.
- `setScopeEnabled(scope, false)` pauses and deactivates that scope's active
  view. Re-enabling recomputes.
- Prior art for the scroll observation: bluesky-video PR #41 (iOS,
  `hailey/ios-preload`) and #42 (Android, `hailey/android-preload`). Reuse
  their observer plumbing, not their geometry-based preload window or #42's
  drag freeze/pause.

## Budget

```ts
budget = min(tierBudget(tier), pressureCap(pressure), dataCap, learnedCap)
```

Tier table (starting points, will be tuned with telemetry):

| | high | mid | low |
|---|---|---|---|
| prepared | 2 | 1 | 0 |
| prefetched | 3 | 2 | 1 |
| forwardBufferSeconds | 4 | 3 | 2 |
| maxStartHeight | 1080 | 720 | 480 |

Pressure caps:

- `normal`: no cap.
- `elevated`: prepared <= 1, prefetched <= 1, drop forward buffers of inactive
  players to the minimum.
- `critical`: prepared = 0, prefetched = 0, release all parked/prepared players
  and prefetches; the active video keeps playing.
- App backgrounded: release everything except the active player (keep what
  the existing background/foreground logic needs).

Data constrained (iOS Low Data Mode via `NWPathMonitor.isConstrained`;
Android data saver via `ConnectivityManager.getRestrictBackgroundStatus()` ==
enabled): prepared <= 1, prefetched = 0, maxStartHeight <= 480.

`maxStartHeight` caps the variant a player starts on (iOS:
`AVPlayerItem.preferredMaximumResolution` for prepared/inactive items, lifted
once the item is active and playing if that's simple, otherwise leave it;
Android: `DefaultTrackSelector` parameters `setMaxVideoSize`). It must never
make the active video worse than today on high-tier devices.

### Tier (computed once at startup)

- iOS: `ProcessInfo.processInfo.physicalMemory`: <= 3 GB low, <= 4 GB mid,
  otherwise high.
- Android: `ActivityManager.isLowRamDevice()` or `totalMem` <= 3 GB -> low;
  `totalMem` <= 6 GB or `Build.VERSION.MEDIA_PERFORMANCE_CLASS == 0` (API 31+;
  treat below API 31 as 0) -> mid at best; otherwise high.
- Android decoder limit: query `MediaCodecList(REGULAR_CODECS)` for the
  hardware (non-software-only) `video/avc` decoder and its
  `getCapabilitiesForType("video/avc").maxSupportedInstances`. Then
  `prepared + 1 (active) <= maxInstances - 1`.

### Pressure (dynamic)

- iOS: `DispatchSource.makeMemoryPressureSource(eventMask: [.normal, .warning, .critical])`
  (warning -> elevated, critical -> critical, normal -> start recovery);
  `UIApplication.didReceiveMemoryWarningNotification` -> critical;
  `os_proc_available_memory()` checked whenever a queue is applied: below
  150 MB -> elevated. `ProcessInfo.thermalState` >= `.serious` -> elevated
  (observe `thermalStateDidChangeNotification`). Low Power Mode
  (`isLowPowerModeEnabled`, `NSProcessInfoPowerStateDidChange`) -> elevated.
- Android: register `ComponentCallbacks2` on the application context.
  `onTrimMemory`: `TRIM_MEMORY_RUNNING_CRITICAL`/`COMPLETE` -> critical,
  `RUNNING_LOW`/`MODERATE` -> elevated, `UI_HIDDEN`/`BACKGROUND` -> background
  release. `onLowMemory` -> critical. Since API 34 the `RUNNING_*` levels are
  no longer delivered in the foreground, so also check
  `ActivityManager.getMemoryInfo()` whenever a queue is applied (throttled to
  at most once per second): `lowMemory` or `availMem < threshold * 1.5` ->
  elevated. Thermal: `PowerManager.addThermalStatusListener` (API 29+),
  `>= THERMAL_STATUS_SEVERE` -> elevated. Battery saver:
  `PowerManager.isPowerSaveMode` + `ACTION_POWER_SAVE_MODE_CHANGED` ->
  elevated.
- The effective pressure is the max of all reasons. `pressureReasons` lists
  them (e.g. `['memory-warning', 'thermal']`).
- Recovery has hysteresis: after the last signal, step down one level (critical
  -> elevated -> normal) per 30 s without a new signal.

### Learning from decoder failures

If preparing a non-active player fails with a decoder/renderer init error
(Android: `ExoPlaybackException.TYPE_RENDERER`, or a cause that is a
`MediaCodec.CodecException` / `MediaCodecRenderer.DecoderInitializationException`;
iOS: item `.failed` with an `AVFoundationErrorDomain` decode error such as
`AVError.decoderNotFound`, `.decoderTemporarilyUnavailable`, `.decodeFailed`,
`.mediaServicesWereReset` excluded), then
`learnedMaxPrepared = max(0, preparedCountAtFailure - 1)`, persisted
(`UserDefaults` / `SharedPreferences`) keyed by the app's version, and the
failed URL is retried as a normal active-only player when it activates. Such
failures on a prepared (not active) player must never surface as `onError`.

## Debugging and telemetry

- `getPreloadStateAsync()` returns `VideoPreloadState` (see types): tier,
  pressure + reasons, current budget, learned cap, data-constrained flag,
  counts per state and cumulative stats (`preparedHits`, `coldStarts`,
  `wastedPrepares` = prepared/parked players released without ever playing,
  `evictions`, `decoderFailures`).
- `setDebugOverrides({tier, pressure})` forces either; `{}` clears.
- Module event `onBudgetChange` (`VideoBudgetChangeEvent`) whenever tier,
  pressure, reasons, budget or the learned cap change.
- Log (`os_log` / `Log.d`, tag `BlueskyVideo`) budget changes, evictions and
  decoder failures so they are visible when debugging on a device.

## Testing hooks

- iOS simulator: Debug > Simulate Memory Warning. Android:
  `adb shell am send-trim-memory <package> RUNNING_CRITICAL` (still works on 34+
  for testing).
- `setDebugOverrides({tier: 'low'})` on a high-end device.
