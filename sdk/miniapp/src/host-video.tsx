import { useEffect, useRef, useState } from '@lynx-js/react';
import { videoQualityCommand, type HostFeatures, getHostCapabilitySDK, HostCapabilityError, asHostVideoError, type HostVideoSource, type HostVideoTracks } from './host';
export type { HostVideoSource, HostVideoTracks } from './host';
import { buildHostVideoHTML, encodeNativeMedia, type NativeMediaProps, requireHostVideoURL, requireHostVideoPosterURL } from './host-video-web';
import { qualityChoices, encodeQualityMenu, resolveQualitySource, type HostVideoQuality, type ResolveQuality } from './host-video-web';
export type { HostVideoQuality, QualitySource, ResolveQuality } from './host-video-web';
import './host-ui.css';

export type HostVideoProps = {
  id: string;
  src: string;
  /** Stable content identity for in-place quality changes. Never use a signed URL or session token. */
  playbackId?: string;
  /** Native MP4 only. Include the primary URL first, then up to three backups. */
  sources?: readonly HostVideoSource[];
  /** One progressive video/audio pair. Mutually exclusive with sources. */
  splitTracks?: HostVideoTracks;
  qualities?: readonly HostVideoQuality[];
  defaultQuality?: string;
  resolveQuality?: ResolveQuality;
  onQualityChange?: (id: string) => void;
  onQualityError?: (id: string, error: HostCapabilityError) => void;
  muted?: boolean;
  onFirstFrame?: () => void;
  /** Native timeline in seconds, including position changes after a seek. */
  onTimeUpdate?: (current: number, duration: number) => void;
  type: 'hls' | 'mp4';
  title?: string;
  poster?: string;
  className?: string;
  controls?: boolean;
  audioAnalysis?: boolean;
  waveform?: import("./host").WaveformMode;
  showWaveformButton?: boolean;
  onError?: (error: HostCapabilityError) => void;
};

declare module '@lynx-js/types' {
  interface VideoErrorEventDetail { code?: string }
  interface VideoProps {
    controls?: boolean;
    'quality-menu'?: string;
    bindqualityrequest?: (event: { detail: { id: string; token: string } }) => void;
    bindqualitychange?: (event: { detail: { id: string } }) => void;
    bindqualityerror?: (event: { detail: { id: string; code: string } }) => void;
    'media-sources'?: string;
    'media-tracks'?: string;
    'playback-id'?: string;
    'audio-analysis'?: boolean;
    waveform?: string;
    'show-waveform-button'?: boolean;
    title?: string;
    poster?: string;
    'show-fullscreen-btn'?: boolean;
    'show-playback-rate-btn'?: boolean;
    'enable-progress-gesture'?: boolean;
    bindfullscreenchange?: (event: { detail: { fullScreen: boolean; direction: 'horizontal' | 'vertical' } }) => void;
    bindcontrolstoggle?: (event: { detail: { show: boolean } }) => void;
  }
}

type PlayerState =
  | ({ key: string; mode: 'native'; id: string; src: string; poster?: string; menu?: string; choices?: readonly HostVideoQuality[]; capabilities?: HostFeatures } & NativeMediaProps)
  | { key: string; mode: 'web' }
  | { key: string; mode: 'error'; message: string };

/** One player: native hosts never fall back to a WebView, including outdated hosts. */
export function HostVideo({ id, src, playbackId, sources, splitTracks, qualities, defaultQuality, resolveQuality, onQualityChange, onQualityError, muted, onFirstFrame, onTimeUpdate, type, title, poster, className = '', controls = true, audioAnalysis = false, waveform = "controls", showWaveformButton = true, onError }: HostVideoProps) {
  const key = JSON.stringify({id, src, playbackId, type, poster, sources, splitTracks, qualities, defaultQuality, dynamic:!!resolveQuality});
  const [state, setState] = useState<PlayerState | null>(null);
  const errorCallback = useRef(onError);
  useEffect(() => { errorCallback.current = onError; }, [onError]);

  useEffect(() => {
    'background only';
    let active = true;
    async function selectPlayer() {
      try {
        const native = typeof NativeModules !== 'undefined' && NativeModules.MiniAppHost != null &&
          NativeModules.MiniAppHost.webPreview !== true;
        const choices = qualityChoices(qualities ?? [], defaultQuality, {src, sources, splitTracks});
        const initial = choices.find(q => q.id === defaultQuality);
        const primarySources = initial ? initial.sources : sources;
        const primaryTracks = initial ? initial.splitTracks : splitTracks;
        if (!native && (primarySources !== undefined || primaryTracks !== undefined)) {
          throw new HostCapabilityError('unavailable', '浏览器预览不支持原生媒体请求');
        }
        requireHostVideoURL(src, native);
        if (poster) requireHostVideoPosterURL(poster, native);
        if (native) {
          const support = await getHostCapabilitySDK().video.getSupport();
          let menu: string | undefined;
          if (choices.length && support.qualityVersion === 1) {
            if (type !== 'mp4' || !playbackId || !defaultQuality) throw new HostCapabilityError('invalid_value', '请声明视频标识和初始清晰度');
            menu = encodeQualityMenu(choices, defaultQuality, src, !!resolveQuality);
          }
          const media = encodeNativeMedia({src, playbackId, type, sources:primarySources, splitTracks:primaryTracks}, support.capabilities);
          if (active) setState({ key, mode: 'native', id, src, poster, menu, choices, capabilities:support.capabilities, ...media });
        } else if (active) {
          setState({ key, mode: 'web' });
        }
      } catch (reason) {
        if (!active) return;
        const error = reason instanceof HostCapabilityError ? reason : new HostCapabilityError('video_error', '播放器不可用');
        setState({ key, mode: 'error', message: error.message });
        errorCallback.current?.(error);
      }
    }
    void selectPlayer();
    return () => { active = false; };
  }, [key]);

  const classes = `host-video ${className}`;
  // Keep the current native element mounted during capability negotiation. Only
  // render the last approved source tuple until its replacement is fully checked.
  const sameItem = state?.mode === 'native' && state.id === id &&
    playbackId !== undefined && state.playbackId === playbackId;
  if (!state || (state.key !== key && !sameItem)) {
    return <view className={classes}><text className="host-video-message">正在准备播放器…</text></view>;
  }
  if (state.mode === 'error') {
    return <view className={classes}><text className="host-video-message">{state.message}</text></view>;
  }
  if (state.mode === 'web') {
    return <webview id={id} className={classes} html={buildHostVideoHTML({ src, type, title, poster, controls })} />;
  }
  const plain = state.mediaSources === undefined && state.mediaTracks === undefined;
  return (
    <video id={state.id} className={classes} muted={muted} media-sources={state.mediaSources}
      media-tracks={state.mediaTracks} playback-id={state.playbackId} src={state.src}
      quality-menu={state.menu}
      bindqualityrequest={state.menu ? async (event) => {
        'background only';
        const {id:quality, token} = event.detail;
        if (state.key !== key || !state.choices) return;
        let reply: Record<string, unknown>;
        try {
          const source = await resolveQualitySource(quality, state.choices, resolveQuality, state.capabilities ?? {});
          reply = {action:'resolve', token, ...source};
        } catch (error) {
          reply = {action:'reject', token, code:error instanceof HostCapabilityError ? error.code : 'network_error'};
        }
        // Tokens belong to a single native request. Late replies after navigation are discarded.
        await videoQualityCommand(state.id, reply).catch(() => {});
      } : undefined}
      bindqualitychange={(event) => {
        'background only';
        if (state.key === key) onQualityChange?.(event.detail.id);
      }}
      bindqualityerror={(event) => {
        'background only';
        if (state.key === key) onQualityError?.(event.detail.id, new HostCapabilityError(event.detail.code, '清晰度切换失败'));
      }}
      bindtimeupdate={onTimeUpdate ? (event) => {
        'background only';
        const {current, duration} = event.detail;
        if (state.key === key && Number.isFinite(current) && current >= 0 && Number.isFinite(duration) && duration > 0) {
          onTimeUpdate(current, duration);
        }
      } : undefined}
      bindfirstframe={() => { 'background only'; if (state.key === key) onFirstFrame?.(); }}
      object-fit="contain" controls={controls}
      audio-analysis={plain && audioAnalysis} waveform={waveform} show-waveform-button={plain && showWaveformButton}
      title={title} poster={state.poster} show-fullscreen-btn={true} show-playback-rate-btn={true} enable-progress-gesture={true}
      binderror={(event) => {
        'background only';
        if (state.key === key) errorCallback.current?.(asHostVideoError(event.detail));
      }} />
  );
}
