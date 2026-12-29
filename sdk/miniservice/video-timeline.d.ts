/** Type-only contract. Times are integer milliseconds from the start of a verified video. */
import type { VideoAudioSample, VideoThumbnail } from './video-analysis'

export type TrackKind = 'curve' | 'event' | 'segment' | 'summary'
export interface TrackSpec {
  id: string
  kind: TrackKind
  name: string
}
export interface TrackSource {
  /** Stable producer ID, or a legacy digest alias for an old result. */
  extension: string
  version: string
  /** Script digest or native producer identifier. */
  digest: string
}
export type Sample =
  | { kind: 'curve'; startMs: number; endMs?: number; value: number; label?: string }
  | { kind: 'event'; startMs: number; endMs?: number; text: string }
  | { kind: 'segment' | 'summary'; startMs: number; endMs: number; text: string }
export type TimelineEntry = Sample & {
  track: string
  source: TrackSource
  /** Host-set visibility time. Dialogue and summaries become visible at their end. */
  availableAtMs: number
}

export type PreparationTrack = 'dialogue' | 'scene.description' | 'scene.summary'
export type PreparationEntry = Extract<TimelineEntry, { kind: 'segment' | 'summary' }> & {
  source: TrackSource & { extension: 'builtin.preparation' }
} & (
  | { track: 'dialogue' | 'scene.description'; kind: 'segment' }
  | { track: 'scene.summary'; kind: 'summary' }
)

type FrameRead = 'video.frames.read'
type AudioRead = 'video.audio.read'
type TrackRead = 'video.tracks.read'
type Ordered<T extends string, K extends T = T> =
  [T] extends [never] ? [] : K extends T ? [K, ...Ordered<Exclude<T, K>>] : never

type TrackGrant = {
  /** Nonempty and duplicate-free. Only these AI tracks can enter the window. */
  inputs: [PreparationTrack, ...PreparationTrack[]]
}
type WithoutTracks = { inputs?: [] }

/** First line must be a single JSON object prefixed by "// ". */
export type AnalysisManifestV2 = {
  apiVersion: 2
  /** 1–64 ASCII letters, digits, dots, underscores or hyphens. Avoid builtin.* and digest IDs. */
  id: string
  version: string
  name: string
  /** 1000–600000. Choose an interval yielding no more than 10000 windows. */
  intervalMs: number
  output: TrackSpec
} & (
  | ({ hook: 'frames.analyze' } & (
    | ({ permissions: [FrameRead] | Ordered<FrameRead | AudioRead> } & WithoutTracks)
    | ({ permissions: Ordered<FrameRead | TrackRead> | Ordered<FrameRead | AudioRead | TrackRead> } & TrackGrant)
  ))
  | ({ hook: 'audio.ready' } & (
    | ({ permissions: [AudioRead] } & WithoutTracks)
    | ({ permissions: Ordered<AudioRead | TrackRead> } & TrackGrant)
  ))
  | ({ hook: 'tracks.analyze'; permissions: [TrackRead] } & TrackGrant)
)

/** Read-only, projected input. An empty audio object or tracks list is valid. */
export type WindowInput = {
  readonly positionMs: number
  readonly endMs: number
  readonly durationMs: number
} & (
  | {
      readonly hook: 'frames.analyze'
      readonly frame: VideoThumbnail
      readonly audio?: VideoAudioSample
      readonly tracks?: readonly PreparationEntry[]
    }
  | {
      readonly hook: 'audio.ready'
      readonly frame?: never
      readonly audio: VideoAudioSample
      readonly tracks?: readonly PreparationEntry[]
    }
  | {
      readonly hook: 'tracks.analyze'
      readonly frame?: never
      readonly audio?: never
      /** At most 16 authorized entries, each visible by endMs. */
      readonly tracks: readonly PreparationEntry[]
    }
)

/** Curves require one finite value in [0,1]. Omit text to skip a non-curve window. */
export type WindowResult<Kind extends TrackKind = TrackKind> = Kind extends 'curve'
  ? { value: number; label?: string; text?: never }
  : { text?: string; value?: never; label?: never }

export interface VideoAnalysisServiceV2<Kind extends TrackKind = TrackKind> {
  methods: {
    /** Synchronous. The host supplies source, times, output ID and kind. */
    analyze(input: WindowInput): WindowResult<Kind>
  }
}

/**
 * Design vocabulary for native builtins only. There is no injected JS AnalysisHost.
 * Imported code receives WindowInput and only returns WindowResult.
 */
export interface AnalysisHost {
  video: {
    getInfo(): Promise<{durationMs: number; title: string; width: number; height: number}>
    getFrames(timesMs: number[]): Promise<Uint8Array[]>
    getAudio(startMs: number, endMs: number): Promise<Uint8Array>
    getMetadata(): Promise<Readonly<Record<string, unknown>>>
  }
  tracks: {
    list(): Promise<TrackSpec[]>
    query(id: string, startMs: number, endMs: number): Promise<TimelineEntry[]>
    write(id: string, rows: Sample[]): Promise<void>
  }
  ai: {
    transcribe(startMs: number, endMs: number): Promise<Sample[]>
    generate(prompt: string): Promise<string>
    vision(prompt: string, timesMs: number[]): Promise<string>
  }
  task: {
    progress(percent: number, stage: string): void
    checkpoint(cursorMs: number): Promise<void>
    isCancelled(): boolean
  }
}
