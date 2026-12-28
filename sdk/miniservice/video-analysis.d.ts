/** HostVideo local MiniService ABI v1. Import as types only. */
export type VideoAnalysisManifest = {
  apiVersion: 1
  id: string
  version: string
  name: string
  /** 1000–600000 milliseconds. Samples are evenly distributed over the film. */
  intervalMs: number
} & (
  | { hook: "audio.ready"; permissions: ["video.audio.read"] }
  | {
      hook: "frames.analyze"
      permissions: ["video.frames.read"] | ["video.frames.read", "video.audio.read"]
        | ["video.audio.read", "video.frames.read"]
    }
)

export interface VideoThumbnail {
  readonly width: number
  readonly height: number
  /** Row-major RGB888, six hexadecimal characters per pixel. */
  readonly rgb: string
}

export interface VideoAudioSample {
  readonly activity?: number
  readonly voice?: number
  readonly whisper?: number
}

export type VideoAnalysisInput = {
  readonly positionMs: number
  readonly durationMs: number
} & (
  | { readonly hook: "audio.ready"; readonly audio: VideoAudioSample }
  | {
      readonly hook: "frames.analyze"
      readonly frame: VideoThumbnail
      readonly audio?: VideoAudioSample
    }
)

export interface VideoAnalysisPoint {
  /** Finite value from 0 to 1 inclusive. */
  value: number
  /** Up to 80 characters. */
  label?: string
}

export interface VideoAnalysisService {
  methods: {
    analyze(input: VideoAnalysisInput): VideoAnalysisPoint
  }
}
