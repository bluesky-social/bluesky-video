import {NativeSyntheticEvent, StyleProp, ViewStyle} from 'react-native'

export type BlueskyVideoError = {
  /** Generic message, the same on every platform */
  error: string
  errorDescription?: string
  /** iOS only: NSError domain */
  errorDomain?: string
  /** iOS: NSError code. Android: PlaybackException error code */
  errorCode?: number
  /** Android only: PlaybackException error code name, e.g. ERROR_CODE_IO_BAD_HTTP_STATUS */
  errorCodeName?: string
  /** Android only: the HTTP status, when the error is ERROR_CODE_IO_BAD_HTTP_STATUS */
  httpResponseCode?: number
  /** iOS only: the underlying error, which usually holds the real cause */
  underlyingErrorDomain?: string
  underlyingErrorCode?: number
}

/**
 * Static device class, computed once at startup from RAM, Android's media
 * performance class and hardware decoder limits.
 */
export type VideoDeviceTier = 'high' | 'mid' | 'low'

/**
 * Dynamic pressure from OS memory warnings, low headroom, thermal throttling
 * and low power mode. Lowers the tier's budget while it lasts.
 */
export type VideoPressure = 'normal' | 'elevated' | 'critical'

/** How far down the preload queues native currently goes. */
export type VideoBudget = {
  /** Paused players with media loaded and the first frame ready, not counting players in use */
  prepared: number
  /** Playlists and the first segment fetched, no player or decoder */
  prefetched: number
  /** Forward buffer for players that are prepared but not playing */
  forwardBufferSeconds: number
  /** Cap on the variant height a player starts on */
  maxStartHeight: number
}

/**
 * Areas of a scope's scroll view that are covered by other UI (e.g. a header
 * drawn on top of a feed), in points / dp. Covered pixels don't count as
 * visible when picking the active video.
 */
export type VideoActivationInsets = {
  top: number
  bottom: number
}

export type VideoDebugOverrides = {
  tier?: VideoDeviceTier
  pressure?: VideoPressure
}

export type VideoPreloadState = {
  tier: VideoDeviceTier
  pressure: VideoPressure
  /** Why pressure is what it is, e.g. ['thermal', 'low-power'] */
  pressureReasons: string[]
  budget: VideoBudget
  /** Learned from decoder failures on this device, null if none yet */
  learnedMaxPrepared: number | null
  /** Low Data Mode (iOS) or data saver / metered (Android) */
  isDataConstrained: boolean
  counts: {
    inUse: number
    prepared: number
    parked: number
    prefetched: number
  }
  stats: {
    /** Activations that found a prepared player ready */
    preparedHits: number
    /** Activations that had to build a player from scratch */
    coldStarts: number
    /** Prepared players released without ever being played */
    wastedPrepares: number
    evictions: number
    decoderFailures: number
  }
}

export type VideoBudgetChangeEvent = Pick<
  VideoPreloadState,
  'tier' | 'pressure' | 'pressureReasons' | 'budget' | 'learnedMaxPrepared'
>

export type BlueskyVideoViewProps = {
  url: string
  autoplay: boolean
  /**
   * Groups views for activation and preloading, usually one per feed. Native
   * only activates views whose scope is enabled (see `setVideoScopeEnabled`),
   * and the scope's preload queue decides which of its videos are prepared
   * ahead of time. Defaults to `'default'`, which is enabled unless disabled.
   */
  scope?: string
  beginMuted?: boolean
  forceTakeover?: boolean
  accessibilityHint?: string
  accessibilityLabel?: string

  onActiveChange?: (
    e: NativeSyntheticEvent<{
      isActive: boolean
      /**
       * Only set when `isActive` is true: whether a prepared player was
       * waiting for this video, i.e. whether preloading paid off.
       */
      wasPrepared?: boolean
    }>
  ) => void
  onLoadingChange?: (e: NativeSyntheticEvent<{isLoading: boolean}>) => void
  onMutedChange?: (e: NativeSyntheticEvent<{isMuted: boolean}>) => void
  onPlayerPress?: () => void
  /**
   * Follows the player, so it also reports pauses the system makes itself,
   * e.g. for an incoming call, another app taking audio focus, or headphones
   * being unplugged.
   */
  onStatusChange?: (
    e: NativeSyntheticEvent<{status: 'playing' | 'paused'}>
  ) => void
  /**
   * Playback stalled waiting for data after the video had loaded. Use
   * `onLoadingChange` for the initial load.
   */
  onBufferingChange?: (e: NativeSyntheticEvent<{isBuffering: boolean}>) => void
  onTimeRemainingChange?: (
    e: NativeSyntheticEvent<{
      timeRemaining: number
      /**
       * Total length of the video in seconds. Absent until the length is
       * known (e.g. before the video has loaded).
       */
      duration?: number
    }>
  ) => void
  onFullscreenChange?: (
    e: NativeSyntheticEvent<{isFullscreen: boolean}>
  ) => void
  onError?: (e: NativeSyntheticEvent<BlueskyVideoError>) => void
  style?: StyleProp<ViewStyle>
}
