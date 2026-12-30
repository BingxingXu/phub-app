import { HostCapabilityError, isGroupedSessionId, type HostFeatures, type HostVideoSource, type HostVideoTracks } from './host';

export type HostDanmaku = Readonly<{atMs: number; text: string}>;

export type VideoAuthorization = {
  /** Explicit permission to play one native MP4. Requires the legacy mediaDecrypt capability. */
  cencKey?: string;
  /** Explicit permission to play one native MP4. Requires clearKey version 1. */
  clearKey?: Readonly<{kid: string; key: string}>;
};

type AuthorizedSource = VideoAuthorization & {
  type: 'hls' | 'mp4';
  sources?: readonly HostVideoSource[];
  splitTracks?: HostVideoTracks;
  qualities?: readonly HostVideoQuality[];
  defaultQuality?: string;
  resolveQuality?: ResolveQuality;
  audioAnalysis?: boolean;
};

function isHex128(value: unknown): boolean {
  return typeof value === 'string' && value.length === 32 && /^[0-9a-fA-F]+$/.test(value);
}

/** Only a mode leaves this check. Never serialize credentials into source metadata. */
export function authorizeVideo(input: AuthorizedSource, native: boolean, capabilities?: HostFeatures): 'clearKey' | 'mediaDecrypt' | undefined {
  const {clearKey, cencKey} = input;
  if (clearKey === undefined && cencKey === undefined) return undefined;
  const menu = input.qualities !== undefined || input.defaultQuality !== undefined || input.resolveQuality !== undefined;
  if (menu && (!clearKey || capabilities?.clearKeyQuality !== 1 || !input.defaultQuality ||
      !Array.isArray(input.qualities) || !input.qualities.some(q => q?.id === input.defaultQuality) ||
      input.qualities.some(q => !q || 'clearKey' in q || q.sources !== undefined || q.splitTracks !== undefined) ||
      typeof input.resolveQuality !== 'function')) throw new HostCapabilityError('invalid_value', '无效的授权视频参数');
  if (input.type !== 'mp4' || input.sources !== undefined || input.splitTracks !== undefined ||
      input.audioAnalysis ||
      (clearKey !== undefined && (cencKey !== undefined || !clearKey || typeof clearKey !== 'object' ||
        Array.isArray(clearKey) || !isHex128(clearKey.kid) || !isHex128(clearKey.key))) ||
      (cencKey !== undefined && !isHex128(cencKey))) {
    throw new HostCapabilityError('invalid_value', '无效的授权视频参数');
  }
  const mode = clearKey !== undefined ? 'clearKey' : 'mediaDecrypt';
  if (!native || capabilities?.[mode] !== 1) {
    throw new HostCapabilityError('unavailable', '当前播放器不支持此授权视频');
  }
  return mode;
}

/** This is a replaceable window, independent of the video source and its authorization. */
export function encodeDanmaku(rows?: readonly HostDanmaku[]): string | undefined {
  if (rows === undefined) return undefined;
  if (!Array.isArray(rows) || rows.length > 64) return '[]';
  const window: HostDanmaku[] = [];
  let previous = 0;
  for (const row of rows) {
    if (!row || !Number.isInteger(row.atMs) || row.atMs < previous || row.atMs > 86400000 ||
        typeof row.text !== 'string' || !row.text.trim() || row.text.length > 100 ||
        /[\x00-\x1f\x7f-\x9f]/.test(row.text)) return '[]';
    window.push({atMs: row.atMs, text: row.text});
    previous = row.atMs;
  }
  // PrimJS does not necessarily supply TextEncoder. Each UTF-16 unit takes at most
  // three UTF-8 bytes including BMP characters. Count JSON escapes after encoding.
  const json = JSON.stringify(window);
  let bytes = 0;
  for (let i = 0; i < json.length; ++i) {
    const c = json.charCodeAt(i);
    bytes += c < 128 ? 1 : c < 2048 ? 2 : 3;
    if (bytes > 32768) return '[]';
  }
  return json;
}

export type HostWebVideoOptions = {
  src: string;
  type: 'hls' | 'mp4';
  title?: string;
  poster?: string;
  controls?: boolean;
};

/** Deliberately portable to PrimJS: no DOM/URL constructor is required in Lynx code. */
export function requireHostVideoURL(value: string, native = false): string {
  // Only Android can check the exact origin against the user's service grants.
  if (native && /^http:\/\/(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?::[0-9]{1,5})?(?:[/?][^\s\\#]*)?$/i.test(value)) return value;
  const match = /^https:\/\/([^/?#]+)(?:[/?#].*)?$/i.exec(value);
  if (!match || /[\s\\\u0000-\u001f\u007f]/.test(value) || match[1]!.includes('@') ||
      !/^(?:\[[0-9a-f:.]+\]|[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?)(?::[0-9]{1,5})?$/i.test(match[1]!)) {
    throw new HostCapabilityError('invalid_url', '视频和封面必须使用不含账号密码的 HTTPS 地址');
  }
  return value;
}

function invalidMedia(): never {
  throw new HostCapabilityError('invalid_value', '无效的媒体来源、音视频轨道或请求头');
}

function checkedURL(value: string): string {
  if (typeof value !== 'string' || value.length > 4096 ||
      !/^https:\/\/[a-z0-9.-]+(?::443)?(?:[/?][^#]*)?$/i.test(value)) invalidMedia();
  return requireHostVideoURL(value);
}

function mediaSource(source: HostVideoSource, capabilities: HostFeatures): HostVideoSource {
  if (!source || Array.isArray(source) ||
      Object.keys(source).some(field => !['src','headers','sessionId'].includes(field))) invalidMedia();
  const item: HostVideoSource = {src:checkedURL(source.src)};
  if (/\.(?:mpd|m3u8)$/i.test(item.src.split('?')[0])) invalidMedia();
  if (source.sessionId !== undefined) {
    if (!isGroupedSessionId(source.sessionId)) invalidMedia();
    if (capabilities.networkGroups !== 1) throw new HostCapabilityError('unavailable', '宿主不支持媒体会话');
    item.sessionId = source.sessionId;
  }
  if (source.headers !== undefined) {
    if (capabilities.mediaHeaders !== 1) throw new HostCapabilityError('unavailable', '宿主不支持媒体请求头');
    if (!source.headers || typeof source.headers !== 'object' || Array.isArray(source.headers)) invalidMedia();
    item.headers = {};
    for (const [name,value] of Object.entries(source.headers)) {
      if (name !== 'Referer' && name !== 'User-Agent') invalidMedia();
      if (typeof value !== 'string' || !/^[\x20-\x7e]{1,1024}$/.test(value) || !value.trim()) invalidMedia();
      if (name === 'Referer' && checkedURL(value).includes('?')) invalidMedia();
      item.headers[name] = value;
    }
  }
  return item;
}

/** Enhanced requests stay on native players. Never feed this value to browser HTML. */
export function encodeHostMediaSources(
  sources: readonly HostVideoSource[], src: string, type: 'hls' | 'mp4', capabilities?: HostFeatures,
): string {
  if (type !== 'mp4' || capabilities?.mediaHeaders !== 1) {
    throw new HostCapabilityError('unavailable', '宿主不支持请求的原生 MP4 播放能力');
  }
  if (!Array.isArray(sources) || sources.length < 1 || sources.length > 4 || sources[0]?.src !== src) invalidMedia();
  if (sources.length > 1 && capabilities.backupSources !== 1) {
    throw new HostCapabilityError('unavailable', '宿主不支持备用播放源');
  }
  return JSON.stringify(sources.map(source => mediaSource(source, capabilities)));
}

export type NativeMediaProps = { mediaSources?: string; mediaTracks?: string; playbackId?: string };

/** Validate the whole pair before committing either URL to the native element. */
export function encodeNativeMedia(
  input: { src: string; type: 'hls' | 'mp4'; playbackId?: string; sources?: readonly HostVideoSource[]; splitTracks?: HostVideoTracks },
  capabilities?: HostFeatures,
): NativeMediaProps {
  const {src, type, sources, splitTracks, playbackId} = input;
  const props: NativeMediaProps = {};
  if (playbackId !== undefined) {
    if (typeof playbackId !== 'string' || !playbackId.trim() || playbackId.length > 128 ||
        /[\x00-\x1f\x7f-\x9f]/.test(playbackId)) invalidMedia();
    props.playbackId = playbackId;
  }
  if (splitTracks === undefined) {
    if (sources !== undefined) props.mediaSources = encodeHostMediaSources(sources, src, type, capabilities);
    return props;
  }
  if (sources !== undefined) invalidMedia();
  if (type !== 'mp4' || capabilities?.splitTracks !== 1) {
    throw new HostCapabilityError('unavailable', '宿主不支持独立音视频轨道');
  }
  if (!splitTracks || Object.keys(splitTracks).some(k => k !== 'videoSrc' && k !== 'audioSrc')) invalidMedia();
  const videoSrc = mediaSource(splitTracks.videoSrc, capabilities);
  const audioSrc = mediaSource(splitTracks.audioSrc, capabilities);
  if (videoSrc.src !== src || videoSrc.src === audioSrc.src) invalidMedia();
  return {...props, mediaTracks: JSON.stringify({videoSrc, audioSrc})};
}

/** Opaque image resources are resolved by the native host, never by browser HTML. */
export function requireHostVideoPosterURL(value: string, native: boolean): string {
  const uuid = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
  if (native && new RegExp(`^phub-image://${uuid}/${uuid}$`).test(value)) return value;
  return requireHostVideoURL(value, native);
}

function escapeHTML(value: string): string {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

// Static controller only. Never interpolate media URLs, titles, configuration or caller code here.
export const HOST_VIDEO_CONTROLLER = `(function () {
'use strict';
var byId = function (id) { return document.getElementById(id); };
var video = byId('player'), surface = byId('surface'), controls = byId('controls');
var play = byId('play'), seek = byId('seek'), buffered = byId('buffered'), time = byId('time');
var mute = byId('mute'), rate = byId('rate'), fullscreen = byId('fullscreen');
var status = byId('status'), retry = byId('retry'), hideTimer;
var enabled = surface.dataset.controls !== 'false';
function cancelHide() { clearTimeout(hideTimer); hideTimer = undefined; }
function showControls() {
  cancelHide(); controls.hidden = !enabled;
  if (enabled && !video.paused && !video.ended && status.hidden && !controls.contains(document.activeElement) && document.activeElement !== surface) {
    hideTimer = setTimeout(function () { controls.hidden = true; }, 3000);
  }
}
function message(text, failed) {
  status.textContent = text; status.hidden = !text; retry.hidden = !failed;
  showControls();
}
function clock(value) {
  value = Number.isFinite(value) && value >= 0 ? Math.floor(value) : 0;
  return Math.floor(value / 60) + ':' + ('0' + value % 60).slice(-2);
}
function update() {
  var duration = Number.isFinite(video.duration) && video.duration > 0 ? video.duration : 0;
  seek.disabled = duration === 0; seek.max = String(duration); seek.value = String(video.currentTime || 0);
  time.textContent = clock(video.currentTime) + ' / ' + clock(duration);
  var end = video.buffered.length ? video.buffered.end(video.buffered.length - 1) : 0;
  buffered.style.setProperty('width', (duration ? Math.min(100, end / duration * 100) : 0) + '%');
  play.textContent = video.paused || video.ended ? '播放' : '暂停';
  play.setAttribute('aria-label', play.textContent);
}
function start() {
  message('加载中…', false);
  var pending = video.play();
  if (pending && pending.catch) pending.catch(function () { message('无法播放，请重试', true); });
}
play.addEventListener('click', function () { if (video.paused || video.ended) start(); else video.pause(); });
seek.addEventListener('input', function () {
  var target = Number(seek.value);
  if (Number.isFinite(target) && Number.isFinite(video.duration) && video.duration > 0) {
    video.currentTime = Math.max(0, Math.min(video.duration, target)); update();
  }
  showControls();
});
mute.addEventListener('click', function () {
  video.muted = !video.muted; mute.textContent = video.muted ? '取消静音' : '静音';
  mute.setAttribute('aria-pressed', String(video.muted)); showControls();
});
rate.addEventListener('change', function () {
  var speed = Number(rate.value);
  if ([0.75, 1, 1.25, 1.5, 2].indexOf(speed) !== -1) video.playbackRate = speed;
  showControls();
});
fullscreen.addEventListener('click', function () {
  var pending;
  try {
    if (document.fullscreenElement && document.exitFullscreen) pending = document.exitFullscreen();
    else if (surface.requestFullscreen) pending = surface.requestFullscreen();
    else if (video.webkitEnterFullscreen) video.webkitEnterFullscreen();
    else { message('当前浏览器不支持全屏', false); return; }
    if (pending && pending.catch) pending.catch(function () { message('无法进入全屏', false); });
  } catch (_) { message('无法进入全屏', false); }
  showControls();
});
document.addEventListener('fullscreenchange', function () { fullscreen.textContent = document.fullscreenElement ? '退出全屏' : '全屏'; showControls(); });
retry.addEventListener('click', function () { video.load(); start(); });
video.addEventListener('playing', function () { message('', false); update(); });
video.addEventListener('pause', function () { update(); showControls(); });
video.addEventListener('ended', function () { update(); showControls(); });
video.addEventListener('waiting', function () { message('加载中…', false); });
video.addEventListener('loadstart', function () { message('加载中…', false); });
video.addEventListener('loadedmetadata', function () { update(); if (video.paused) message('', false); });
video.addEventListener('canplay', function () { message('', false); });
video.addEventListener('timeupdate', update);
video.addEventListener('progress', update);
video.addEventListener('error', function () {
  message(surface.dataset.type === 'hls' ? '当前浏览器无法播放此 HLS 视频，请在 WorkBench APP 中打开或重试' : '视频加载失败，请重试', true);
});
video.addEventListener('click', showControls);
surface.addEventListener('pointermove', showControls);
surface.addEventListener('focusin', function () { cancelHide(); controls.hidden = !enabled; });
surface.addEventListener('focusout', showControls);
surface.addEventListener('keydown', function (event) {
  cancelHide(); controls.hidden = !enabled;
  if (event.target !== surface || (event.key !== 'Enter' && event.key !== ' ')) return;
  event.preventDefault();
  if (video.paused || video.ended) start(); else video.pause();
});
document.addEventListener('visibilitychange', function () { if (document.hidden) { video.pause(); cancelHide(); } });
window.addEventListener('pagehide', function () { video.pause(); cancelHide(); });
document.addEventListener('freeze', function () { video.pause(); cancelHide(); });
controls.hidden = !enabled; update();
if (surface.dataset.type === 'hls' && video.canPlayType && !video.canPlayType('application/vnd.apple.mpegurl')) {
  message('当前浏览器不支持原生 HLS，请在 WorkBench APP 中打开', false);
}
}());`;

// SHA-256 of HOST_VIDEO_CONTROLLER UTF-8 bytes; generated during development, never in the app runtime.
export const HOST_VIDEO_SCRIPT_HASH = 'tTnx/YExaJ9N+Cngx5bmFCnSgrxbYs6+hCjBSgUQf68=';

export function buildHostVideoHTML(options: HostWebVideoOptions): string {
  const src = escapeHTML(requireHostVideoURL(options.src));
  const poster = options.poster ? ` poster="${escapeHTML(requireHostVideoURL(options.poster))}"` : '';
  const title = escapeHTML(options.title ?? '视频');
  const csp = `default-src 'none'; media-src https:; img-src https:; style-src 'unsafe-inline'; script-src 'sha256-${HOST_VIDEO_SCRIPT_HASH}'; connect-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'`;
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="${csp}"><title>${title}</title><style>
*{box-sizing:border-box}html,body{margin:0;width:100%;height:100%;background:#000;color:#fff;font-family:system-ui,sans-serif}#surface{position:relative;width:100%;height:100%;overflow:hidden;background:#000}video{width:100%;height:100%;object-fit:contain}#title{position:absolute;top:0;left:0;right:0;padding:12px 16px;background:linear-gradient(#000b,transparent);pointer-events:none;font-size:14px}#controls{position:absolute;bottom:0;left:0;right:0;background:linear-gradient(transparent,#000e);padding:16px 12px 8px}#row{display:flex;align-items:center;gap:4px;flex-wrap:wrap}button,select{min-width:48px;min-height:48px;border:0;border-radius:8px;background:#171717;color:#fff;font:inherit;font-size:13px;padding:8px;cursor:pointer}button:focus-visible,select:focus-visible,input:focus-visible{outline:2px solid #d9a7ff;outline-offset:2px}#surface:focus-visible{outline:2px solid #d9a7ff;outline-offset:-3px}#time{font-size:12px;font-variant-numeric:tabular-nums;flex:1;white-space:nowrap}#timeline{position:relative;height:48px;display:flex;align-items:center}#track{position:absolute;left:0;right:0;height:4px;background:#ffffff40;border-radius:2px}#buffered{height:100%;width:0;background:#ffffff70}#seek{position:relative;width:100%;height:48px;margin:0;accent-color:#d9a7ff;background:transparent}#status{position:absolute;left:16px;right:16px;top:30%;margin:0;text-align:center;background:#000c;border-radius:8px;padding:12px;font-size:14px}#retry{position:absolute;top:52%;left:50%;transform:translateX(-50%);background:#d9a7ff;color:#171019}#surface:fullscreen{width:100vw;height:100vh} [hidden]{display:none!important}@media(prefers-reduced-motion:reduce){*,*::before,*::after{animation:none!important;transition:none!important;scroll-behavior:auto!important}}
</style></head><body><main id="surface" tabindex="0" aria-label="${title} 视频控件" data-controls="${options.controls !== false}" data-type="${escapeHTML(options.type)}"><video id="player" src="${src}" playsinline preload="metadata" aria-label="${title}"${poster}></video><div id="title">${title}</div><p id="status" role="status" aria-live="polite" hidden></p><button id="retry" type="button" hidden>重试</button><div id="controls"><div id="timeline"><div id="track"><div id="buffered"></div></div><input id="seek" type="range" min="0" max="0" step="0.1" value="0" aria-label="播放进度" disabled></div><div id="row"><button id="play" type="button" aria-label="播放">播放</button><span id="time">0:00 / 0:00</span><button id="mute" type="button" aria-pressed="false">静音</button><select id="rate" aria-label="播放速度"><option value="0.75">0.75×</option><option value="1" selected>1×</option><option value="1.25">1.25×</option><option value="1.5">1.5×</option><option value="2">2×</option></select><button id="fullscreen" type="button">全屏</button></div></div></main><script>${HOST_VIDEO_CONTROLLER}</script></body></html>`;
}

export type QualitySource = {
  src: string;
  sources?: readonly HostVideoSource[];
  splitTracks?: HostVideoTracks;
};
export type HostVideoQuality = import('./host').HostQuality & Partial<QualitySource>;
/** A protected player must resolve a fresh authorized pair, including on return to the initial level. */
export type ResolvedQuality = QualitySource & Pick<VideoAuthorization, 'clearKey'>;
export type ResolveQuality = (id: string) => ResolvedQuality | Promise<ResolvedQuality>;

/** Use the same authorization and complete pair both initially and on return to the default. */
export function qualityChoices(
  choices: readonly HostVideoQuality[], current: string | undefined, primary: QualitySource,
): readonly HostVideoQuality[] {
  if (primary.sources === null || primary.splitTracks === null) invalidMedia();
  return choices.map(choice => {
    if (choice.id !== current) return choice;
    if (choice.src !== undefined && choice.src !== primary.src) invalidMedia();
    return {
      ...choice, src:primary.src,
      sources:primary.sources === undefined ? choice.sources : primary.sources,
      splitTracks:primary.splitTracks === undefined ? choice.splitTracks : primary.splitTracks,
    };
  });
}

/** The native menu never receives the unselected URLs, headers or session handles. */
export function encodeQualityMenu(
  choices: readonly HostVideoQuality[], current: string, src: string, dynamic: boolean,
): string {
  if (!Array.isArray(choices) || !choices.length || choices.length > 32) invalidMedia();
  const seen = new Set<string>();
  const options = choices.map(choice => {
    if (!choice || typeof choice.id !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(choice.id) ||
        choice.id === 'auto' || seen.has(choice.id) || typeof choice.label !== 'string' ||
        !choice.label.trim() || choice.label.length > 32 || /[\x00-\x1f\x7f-\x9f]/.test(choice.label)) invalidMedia();
    if (choice.id === current && choice.src !== src) invalidMedia();
    if (choice.src === undefined && (!dynamic || choice.sources !== undefined || choice.splitTracks !== undefined)) invalidMedia();
    seen.add(choice.id);
    return {id:choice.id, label:choice.label};
  });
  if (!seen.has(current)) invalidMedia();
  return JSON.stringify({current, options});
}

export async function resolveQualitySource(
  id: string, choices: readonly HostVideoQuality[], resolve: ResolveQuality | undefined, capabilities: HostFeatures,
  protectedQuality = false,
): Promise<NativeMediaProps & {src: string; clearKey?: VideoAuthorization['clearKey']}> {
  const item = choices.find(q => q.id === id);
  if (!item) invalidMedia();
  const source: Partial<ResolvedQuality> | undefined = protectedQuality || item.src === undefined ? await resolve?.(id) : item;
  if (!source || typeof source.src !== 'string') invalidMedia();
  const src = checkedURL(source.src);
  if (/\.(?:mpd|m3u8)$/i.test(src.split('?')[0])) invalidMedia();
  if (protectedQuality) {
    if (capabilities.clearKeyQuality !== 1 || !src.startsWith('https://') || !source.clearKey ||
        source.sources !== undefined || source.splitTracks !== undefined) invalidMedia();
    const clearKey = {kid:source.clearKey.kid, key:source.clearKey.key};
    authorizeVideo({type:'mp4',clearKey}, true, capabilities);
    return {src,clearKey};
  }
  if (source.clearKey !== undefined) invalidMedia();
  return {src, ...encodeNativeMedia({src, type:'mp4', sources:source.sources, splitTracks:source.splitTracks}, capabilities)};
}
