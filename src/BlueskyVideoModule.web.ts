import type {
  VideoActivationInsets,
  VideoBudgetChangeEvent,
  VideoDebugOverrides,
  VideoPreloadState
} from './BlueskyVideo.types'

export async function updateActiveVideoViewAsync() {
  throw new Error('BlueskyVideoModule is not available on web')
}

/* The preload and scope APIs are no-ops on web so shared code can call them. */

export function setVideoPreloadQueue(_scope: string, _urls: string[]) {}

export function setVideoScopeEnabled(_scope: string, _enabled: boolean) {}

export function setVideoScopeActivationInsets(
  _scope: string,
  _insets: VideoActivationInsets
) {}

export function clearVideoScope(_scope: string) {}

export async function getVideoPreloadStateAsync(): Promise<VideoPreloadState> {
  throw new Error('BlueskyVideoModule is not available on web')
}

export function setVideoDebugOverrides(_overrides: VideoDebugOverrides | null) {}

export function addVideoBudgetChangeListener(
  _listener: (event: VideoBudgetChangeEvent) => void
): {remove: () => void} {
  return {remove: () => {}}
}
