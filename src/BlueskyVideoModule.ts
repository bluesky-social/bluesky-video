import {requireNativeModule} from 'expo-modules-core'

import type {
  VideoActivationInsets,
  VideoBudgetChangeEvent,
  VideoDebugOverrides,
  VideoPreloadState
} from './BlueskyVideo.types'

const NativeModule = requireNativeModule('BlueskyVideo')

/**
 * Asks native to recompute the active video. Scroll observation makes this
 * unnecessary for scrolling; it is still useful after layout changes that
 * move videos without a scroll.
 */
export async function updateActiveVideoViewAsync() {
  NativeModule.updateActiveVideoViewAsync()
}

/**
 * Replaces the preload queue for a scope. `urls` is ranked, most important
 * first (videos on screen, then the next ones in the scroll direction, then
 * one behind), and should be a handful long. Native decides how far down it
 * can afford to go based on the device and memory pressure. URLs that drop out
 * of every queue are released unless a view is using them.
 */
export function setVideoPreloadQueue(scope: string, urls: string[]) {
  NativeModule.setPreloadQueue(scope, urls)
}

/**
 * Enables or disables activation for a scope, e.g. when its screen loses
 * focus or an overlay covers it. A disabled scope's active video pauses and
 * its queue is ranked after every enabled scope's. Scopes are enabled until
 * disabled.
 */
export function setVideoScopeEnabled(scope: string, enabled: boolean) {
  NativeModule.setScopeEnabled(scope, enabled)
}

export function setVideoScopeActivationInsets(
  scope: string,
  insets: VideoActivationInsets
) {
  NativeModule.setScopeActivationInsets(scope, insets)
}

/** Drops a scope's queue, enabled state and insets, e.g. when its screen unmounts. */
export function clearVideoScope(scope: string) {
  NativeModule.clearScope(scope)
}

export async function getVideoPreloadStateAsync(): Promise<VideoPreloadState> {
  return NativeModule.getPreloadStateAsync()
}

/** For testing low-end behaviour on any device. Pass null to clear. */
export function setVideoDebugOverrides(overrides: VideoDebugOverrides | null) {
  NativeModule.setDebugOverrides(overrides ?? {})
}

export function addVideoBudgetChangeListener(
  listener: (event: VideoBudgetChangeEvent) => void
): {remove: () => void} {
  return NativeModule.addListener('onBudgetChange', listener)
}
