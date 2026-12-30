import { useEffect, useMemo, useRef, useState } from '@lynx-js/react';
import { videoQualityCommand, type HostFeatures, getHostCapabilitySDK, HostCapabilityError, asHostVideoError, type HostVideoSource, type HostVideoTracks } from './host';
export type { HostVideoSource, HostVideoTracks } from './host';
import { authorizeVideo, buildHostVideoHTML, encodeDanmaku, encodeNativeMedia, type HostDanmaku, type NativeMediaProps, type VideoAuthorization, requireHostVideoURL, requireHostVideoPosterURL } from './host-video-web';
export type { HostDanmaku } from './host-video-web';
import { qualityChoices, encodeQualityMenu, resolveQualitySource, type HostVideoQuality, type ResolveQuality } from './host-video-web';
export type { HostVideoQuality, QualitySource, ResolveQuality } from './host-video-web';
import './host-ui.css';

export type HostVideoProps = VideoAuthorization & {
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
  /** Short time-ordered window. Replace on seek, clear with an empty array. */
  danmaku?: readonly HostDanmaku[];
  /** Native end-of-item notification, never inferred from progress or a network failure. */
  onEnded?: () => void;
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
    danmaku?: string;
    bindqualityrequest?: (event: { detail: { id: string; token: string } }) => void;
    bindqualitychange?: (event: { detail: { id: string } }) => void;
    bindqualityerror?: (event: { detail: { id: string; code: string } }) => void;
    'media-type'?: 'mp4' | 'hls';
    'media-sources'?: string;
    'media-tracks'?: string;
    'cenc-key'?: string;
    'cenc-kid'?: string;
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
  | ({ key: object; mode: 'native'; type: 'mp4' | 'hls'; authorization?: ReturnType<typeof authorizeVideo>; id: string; src: string; poster?: string; menu?: string; choices?: readonly HostVideoQuality[]; capabilities?: HostFeatures } & NativeMediaProps)
  | { key: object; mode: 'web' }
  | { key: object; mode: 'error'; message: string };

/** One player: native hosts never fall back to a WebView, including outdated hosts. */
export function HostVideo({ id, src, playbackId, sources, splitTracks, qualities, defaultQuality, resolveQuality, onQualityChange, onQualityError, muted, onFirstFrame, onTimeUpdate, danmaku, onEnded, type, cencKey, clearKey, title, poster, className = '', controls = true, audioAnalysis = false, waveform = "controls", showWaveformButton = true, onError }: HostVideoProps) {
  const protectedSource = cencKey !== undefined || clearKey !== undefined;
  // Snapshot the two fields before negotiation, even if the caller reuses a mutable object.
  const pair = clearKey && typeof clearKey === 'object' && !Array.isArray(clearKey)
    ? {kid:clearKey.kid, key:clearKey.key} : clearKey;
  const metadata = protectedSource ? qualities?.map(q => ({id:q?.id,label:q?.label})) : qualities;
  const source = JSON.stringify({id, src, playbackId, type, poster, sources, splitTracks, qualities:metadata, defaultQuality, dynamic:resolveQuality !== undefined});
  // Opaque identity only. Never put keys into serialized metadata or React element keys.
  const key = useMemo(() => ({}), [source, cencKey, clearKey !== undefined, pair?.kid, pair?.key, protectedSource && audioAnalysis]);
  const [state, setState] = useState<PlayerState | null>(null);
  const errorCallback = useRef(onError);
  const latestKey = useRef(key);
  latestKey.current = key;
  useEffect(() => { errorCallback.current = onError; }, [onError]);

  useEffect(() => {
    'background only';
    let active = true;
    async function selectPlayer() {
      try {
        const native = typeof NativeModules !== 'undefined' && NativeModules.MiniAppHost != null &&
          NativeModules.MiniAppHost.webPreview !== true;
        const protectedSupport = protectedSource && native
          ? await getHostCapabilitySDK().video.getSupport().catch(() => undefined) : undefined;
        const authorization = authorizeVideo({
          type, cencKey, clearKey:pair, sources, splitTracks, qualities, defaultQuality, resolveQuality, audioAnalysis,
        }, native, protectedSupport?.capabilities);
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
          const support = protectedSupport ?? await getHostCapabilitySDK().video.getSupport();
          let menu: string | undefined;
          if (choices.length && support.qualityVersion === 1) {
            if (type !== 'mp4' || !playbackId || !defaultQuality) throw new HostCapabilityError('invalid_value', '请声明视频标识和初始清晰度');
            menu = encodeQualityMenu(choices, defaultQuality, src, !!resolveQuality);
          }
          const media = encodeNativeMedia({src, playbackId, type, sources:primarySources, splitTracks:primaryTracks}, support.capabilities);
          if (active) setState({ key, mode: 'native', type, authorization, id, src, poster, menu, choices, capabilities:support.capabilities, ...media });
        } else if (active) {
          setState({ key, mode: 'web' });
        }
      } catch (reason) {
        if (!active || latestKey.current !== key) return;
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
  const sameItem = !protectedSource && state?.mode === 'native' && !state.authorization && state.id === id &&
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
  const plain = !state.authorization && state.mediaSources === undefined && state.mediaTracks === undefined;
  return (
    <video id={state.id} className={classes} muted={muted} media-type={state.type} media-sources={state.mediaSources}
      media-tracks={state.mediaTracks} playback-id={state.playbackId}
      cenc-key={state.authorization === 'clearKey' ? pair?.key : state.authorization === 'mediaDecrypt' ? cencKey : undefined}
      cenc-kid={state.authorization === 'clearKey' ? pair?.kid : undefined} src={state.src}
      quality-menu={state.menu}
      danmaku={encodeDanmaku(danmaku)}
      bindended={onEnded ? (event) => {
        'background only';
        const detail = (event as {detail?: {playbackId?: string}}).detail;
        if (state.key === latestKey.current && (!detail?.playbackId || detail.playbackId === state.playbackId)) onEnded();
      } : undefined}
      bindqualityrequest={state.menu ? async (event) => {
        'background only';
        const {id:quality, token} = event.detail;
        if (state.key !== latestKey.current || !state.choices) return;
        let reply: Record<string, unknown>;
        try {
          const source = await resolveQualitySource(quality, state.choices, resolveQuality, state.capabilities ?? {}, state.authorization === 'clearKey');
          reply = {action:'resolve', token, ...source};
        } catch (error) {
          reply = {action:'reject', token, code:error instanceof HostCapabilityError ? error.code : 'network_error'};
        }
        // Tokens belong to a single native request. Late replies after navigation are discarded.
        if (state.key === latestKey.current) await videoQualityCommand(state.id, reply).catch(() => {});
      } : undefined}
      bindqualitychange={(event) => {
        'background only';
        if ((state.menu || state.type === 'hls') && state.key === latestKey.current) onQualityChange?.(event.detail.id);
      }}
      bindqualityerror={(event) => {
        'background only';
        if ((state.menu || state.type === 'hls') && state.key === latestKey.current) onQualityError?.(event.detail.id, new HostCapabilityError(event.detail.code, '清晰度切换失败'));
      }}
      bindtimeupdate={onTimeUpdate ? (event) => {
        'background only';
        const {current, duration} = event.detail;
        if (state.key === latestKey.current && Number.isFinite(current) && current >= 0 && Number.isFinite(duration) && duration > 0) {
          onTimeUpdate(current, duration);
        }
      } : undefined}
      bindfirstframe={() => { 'background only'; if (state.key === latestKey.current) onFirstFrame?.(); }}
      object-fit="contain" controls={controls}
      audio-analysis={plain && audioAnalysis} waveform={state.authorization ? 'off' : waveform} show-waveform-button={plain && showWaveformButton}
      title={title} poster={state.poster} show-fullscreen-btn={true} show-playback-rate-btn={true} enable-progress-gesture={true}
      binderror={(event) => {
        'background only';
        if (state.key === latestKey.current) errorCallback.current?.(state.authorization
          ? new HostCapabilityError('video_error', '授权视频加载失败') : asHostVideoError(event.detail));
      }} />
  );
}
