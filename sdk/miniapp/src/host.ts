// Business capability boundary; not a Lynx built-in. Explorer needs no registration.
import { AuthError, createHostAuth, type HostAuth } from './host-auth';
export { AuthError, type HostAuth, type SignInOptions, type SignedInUser, type AuthCode, type AuthOptions, type AuthScope, type AuthSetting, type AuthStateChange } from './host-auth';
import type { HostServiceSDK } from './miniservice-contract';
import { hostServices } from './host-services';
import { createContextAgent, recentProgress, recentProgressFrame, type AgentContextResponse, type ContextAgent } from './host-agent-context';
export type { AgentConfig, AgentContext, AppAgent, EventOptions, EventReceipt } from './host-agent-context';
import { createAgentSDK } from './host-agent';
import type { AgentSDK, LiveCoach, LiveState, ActInput, Choice, Session, SessionSpec } from './host-agent';
export type { SessionEntry, PublicHistory, LiveCoach, LiveState, ActInput, Choice, Session, SessionSpec, TurnInput, CommitInput, Receipt, Progress } from './host-agent';

export type Device = { id: string; name: string };
export type HostSDK = {
  media?: { play(url: string): Promise<void>; pause(): Promise<void>; seek(seconds: number): Promise<void> };
  device?: { scan(): Promise<Device[]>; connect(id: string): Promise<void>; sendCommand(command: string): Promise<void> };
  vr?: { start(): Promise<void>; switchScene(id: string): Promise<void> };
};

export type HostThemeMode = 'dark' | 'light';

export type JsonValue = null | boolean | number | string | JsonValue[] | { [key: string]: JsonValue };
export type HostStorageInfo = { keys: string[]; currentSize: number; limitSize: number };

export type HostCapabilityName = 'network' | 'storage' | 'bluetooth';
export type HostCapabilityGrant = Record<HostCapabilityName, boolean>;
export type HostCapabilityConsent = {
  granted: HostCapabilityGrant;
  declared: HostCapabilityGrant;
};
/** Only version 1 is understood. Absence means unsupported, never implicit consent. */
const hostFeatures = ['networkGroups','securePersistence','mediaHeaders','backupSources','splitTracks','mediaDecrypt','clearKey','clearKeyQuality'] as const;
export type HostFeature = (typeof hostFeatures)[number];
export type HostFeatures = Partial<Record<HostFeature, 1>>;
export type HostNetworkSupport = { capabilities: HostFeatures };
export type HostNetworkSessionOptions = { group: string; persist?: boolean };
export type HostVideoSource = {
  src: string;
  headers?: { Referer?: string; 'User-Agent'?: string };
  sessionId?: string;
};

/** Two independently authorized progressive files. No DASH manifest or inherited headers. */
export type HostVideoTracks = { videoSrc: HostVideoSource; audioSrc: HostVideoSource };

export type HostNetworkRequestOptions = {
  method?: 'GET'|'POST'|'PUT'|'PATCH'|'DELETE';
  body?: string;
  json?: unknown;
  timeout?: number;
  requestId?: string;
  sessionId?: string;
  headers?: Record<string, string>;
  /** Android grouped text GET. Keep selected JSON paths with their nesting and array order. */
  responseFields?: string[];
  /** A selected HTTPS link becomes {origin, ref}, scoped to this session for 60 s. */
  resourceField?: string;
  /** One anonymous text GET at the returned origin. Do not attach a session. */
  resourceRef?: string;
  /** Use status during a credential exchange to receive only numeric code and data.code. */
  responseType?: 'text' | 'base64' | 'status';
};
export type HostNetworkSession = {
  readonly id: string;
  request(url:string, options?:HostNetworkRequestOptions):Promise<HostNetworkResponse>;
  clear():Promise<void>;
};
export type HostNetworkResponse = { headers?:Record<string,string>; status: number; body: string; contentType?: string; encoding?: string };
/** Image bytes stay in the host; the page receives a session-scoped display resource. */
export type HostImageLoadOptions = {
  sessionId?:string;
  headers?: Record<string, string>;
  decrypt?: { algorithm: 'aes-128-cbc'; key: string; iv: string };
};
export type HostImageResource = { src: string; width: number; height: number; byteLength: number };
export type HostBluetoothDevice = { id: string; name: string };
export type HostBluetoothState =
  | 'disconnected'
  | 'connecting'
  | 'connected'
  | 'disconnecting'
  | 'failed';
export type HostBluetoothStatus = {
  state: HostBluetoothState;
  device?: HostBluetoothDevice;
  bluetoothEnabled: boolean;
};
/** Only the current native-mediated turn is returned; chats and tokens stay in the host. */
export type HostAgentReply = { reply: string };

export type HostCapabilityErrorCode =
  | 'unavailable'
  | 'invalid_response'
  | 'closed'
  | 'internal'
  | 'not_declared'
  | 'consent_required'
  | 'permission_required'
  | 'invalid_url'
  | 'host_not_allowed'
  | 'blocked_address'
  | 'network_error'
  | 'timeout'
  | 'busy'
  | 'response_too_large'
  | 'invalid_key'
  | 'invalid_value'
  | 'value_too_large'
  | 'storage_full'
  | 'storage_error'
  | 'bluetooth_off'
  | 'bluetooth_unsupported'
  | 'device_required'
  | 'ble_picker_unavailable'
  | 'picker_cancelled'
  | 'picker_failed'
  | 'picker_timeout'
  | 'connect_failed'
  | 'connect_timeout'
  | 'disconnect_failed'
  | 'cancelled'
  | 'invalid_scenario'
  | 'account_required'
  | 'session_expired'
  | 'character_required'
  | 'inference_failed'
  | 'invalid_reply'
  | 'invalid_action'
  | 'stale_turn'
  | 'budget_exhausted'
  | 'version_mismatch'
  | (string & {});

export class HostCapabilityError extends Error {
  readonly code: HostCapabilityErrorCode;

  constructor(code: HostCapabilityErrorCode, message: string) {
    super(message);
    this.name = 'HostCapabilityError';
    this.code = code;
    Object.setPrototypeOf(this, HostCapabilityError.prototype);
  }
}

/** Native error events carry a policy code separately from the numeric player diagnostic. */
export function asHostVideoError(detail: { code?: unknown; errorCode?: unknown; errorMsg?: unknown }): HostCapabilityError {
  return new HostCapabilityError(
    typeof detail.code === 'string' && detail.code.length > 0 ? detail.code : 'video_error',
    typeof detail.errorMsg === 'string' && detail.errorMsg.length > 0 ? detail.errorMsg : '视频加载失败',
  );
}

export type HostVideoSupport = { controlsVersion: 1; qualityVersion?: 1; audioAnalysisVersion?: 1; webMediaVersion?: 1; capabilities?: HostFeatures };
export type AudioScores = {
  wailMoan: number; groan: number; whimper: number; whispering: number;
  speech: number; breathing: number; snoring: number;
};
export type AudioFrame = {
  startMs: number; endMs: number; centerMs: number;
  scores: AudioScores; rmsDbfs: number | null;
};
export type AnalysisStatus = {
  state: 'pending' | 'analyzing' | 'ready' | 'failed' | 'cancelled';
  durationMs: number | null;
  availableRanges: Array<{startMs:number; endMs:number}>;
  errorCode?: string;
};
export type AcousticFeatures = {
  startMs: number; peak: number; rmsDbfs: number; energyDelta: number;
  pitchHz: number | null; voicing: number;
};
export type PlaybackSample = {
  features: AcousticFeatures | null;
  sourceId: string; epoch: number; sequence: number;
  positionMs: number; playbackRate: number;
  state: 'playing' | 'paused' | 'buffering' | 'seeking' | 'ended' | 'closed';
  // Null if unavailable. A missing frame never means silence.
  frame: AudioFrame | null;
  reason?: 'pending' | 'gap' | 'failed' | 'closed';
};
type Off = () => void;
export interface AudioAnalysisSession {
  readonly sourceId: string;
  readonly model: { id: string; version: string; windowMs: number; hopMs: number };
  status(): Promise<AnalysisStatus>;
  onStatus(callback: (s:AnalysisStatus) => void): Off;
  // Returns available frames ordered by center, in [startMs,endMs). Max 256 per page.
  getFrames(query: {startMs:number; endMs:number; cursor?:string}):
    Promise<{frames:AudioFrame[]; nextCursor?:string; complete:boolean}>;
  getFeaturesAt(positionMs:number): Promise<AcousticFeatures | null>;
  getAt(positionMs:number): Promise<AudioFrame | null>;
  getWaveform(query: {startMs:number; endMs:number; bins:number}):
    Promise<{peaks:(number|null)[]; complete:boolean}>;
  // Initial snapshot, changed active frame and playback state transitions only.
  // Reposition increments epoch. Late results from an old epoch must be discarded.
  onPlayback(callback: (s:PlaybackSample)=>void): Off;
  // Hiding this layer does not stop analysis or subscriptions.
  setOverlay(mode:'off'|'controls'|'pinned'): Promise<void>;
  cancel(): Promise<void>;
  close(): Promise<void>;
}

export type WaveformMode = 'off' | 'controls' | 'pinned';
export type AnalysisOptions = { mode?: 'precompute'; overlay?: WaveformMode };

async function openAnalysis(id: string, opts: AnalysisOptions = {}): Promise<AudioAnalysisSession> {
  'background only';
  const support = await capabilitySDK.video.getSupport();
  if (support.audioAnalysisVersion !== 1) {
    throw new HostCapabilityError('unavailable', '当前宿主未提供音轨分析能力');
  }
  let closed = false;
  let sourceId = '';
  const request = async <T>(op: string, args: object = {}): Promise<T> => {
    if (closed) throw new HostCapabilityError('closed', '分析会话已关闭');
    const values = args as Record<string, unknown>;
    for (const key of ['positionMs', 'startMs', 'endMs', 'bins']) {
      if (key in values && (!Number.isSafeInteger(values[key]) || Number(values[key]) < 0)) {
        throw new HostCapabilityError('invalid_value', '时间和采样数量必须为非负整数');
      }
    }
    const data = await invokeVideo<string>(id, 'audioAnalysis', {
      request: JSON.stringify({ ...args, op, sourceId }),
    });
    if (closed) throw new HostCapabilityError('closed', '分析会话已关闭');
    try { return JSON.parse(data) as T; }
    catch { throw new HostCapabilityError('invalid_response', '音频分析结果无效'); }
  };
  sourceId = (await request<{sourceId:string}>('open', { overlay: opts.overlay ?? 'controls' })).sourceId;
  if (!sourceId) throw new HostCapabilityError('invalid_response', '分析会话无效');
  const playback = new Set<(sample: PlaybackSample) => void>();
  const status = new Set<(value: AnalysisStatus) => void>();
  let active = false;
  let last: PlaybackSample | undefined;
  let lastStatus = '';
  const stop = () => {
    closed = true;
    playback.clear();
    status.clear();
  };
  // One outstanding query per subscription group. Never replay skipped frames after a seek.
  async function poll() {
    if (closed || (!playback.size && !status.size)) { active = false; return; }
    active = true;
    let snapshot: PlaybackSample & {status: AnalysisStatus};
    try { snapshot = await request('snapshot'); }
    catch {
      if (closed) return;
      const listeners = [...playback];
      stop();
      for (const notify of listeners) notify({
        sourceId, epoch: last?.epoch ?? 0, sequence: (last?.sequence ?? 0) + 1,
        positionMs: last?.positionMs ?? 0, playbackRate: last?.playbackRate ?? 1,
        state: 'closed', features: null, frame: null, reason: 'closed',
      });
      return;
    }
    const { status: progress, ...sample } = snapshot;
    const key = JSON.stringify(progress);
    try {
      if (key !== lastStatus) {
        lastStatus = key;
        status.forEach(fn => fn(progress));
      }
      if (!last || last.epoch !== sample.epoch || last.state !== sample.state ||
          last.frame?.centerMs !== sample.frame?.centerMs || last.reason !== sample.reason ||
          last.playbackRate !== sample.playbackRate) {
        last = sample;
        playback.forEach(fn => fn(sample));
      }
    } finally {
      if (!closed && (playback.size || (status.size && ['analyzing', 'pending'].includes(progress.state)))) {
        setTimeout(poll, playback.size ? 125 : 500);
      } else {
        active = false;
      }
    }
  }
  return {
    sourceId, model: { id: 'zipformer-small-int8', version: '2024-04-15', windowMs: 2000, hopMs: 500 },
    status: () => request('status'),
    onStatus(fn) { status.add(fn); lastStatus = ''; if (!active) void poll(); return () => status.delete(fn); },
    onPlayback(fn) { playback.add(fn); last = undefined; if (!active) void poll(); return () => playback.delete(fn); },
    getFrames: query => request('frames', query),
    async getFeaturesAt(positionMs) {
      return (await request<{features: AcousticFeatures | null}>('features', { positionMs })).features;
    },
    async getAt(positionMs) { return (await request<{frame:AudioFrame|null}>('at', {positionMs})).frame; },
    getWaveform: query => request('wave', query),
    setOverlay: async overlay => { await request('overlay', { overlay }); },
    cancel: async () => { await request('cancel'); },
    close: async () => {
      if (closed) return;
      try { await request('close'); } finally { stop(); }
    },
  };
}

export type HostQuality = { id: string; label: string };
export type HostVideoContext = {
  getQualities(): Promise<HostQuality[]>;
  getCurrentQuality(): Promise<string | null>;
  setQuality(id: string): Promise<void>;
  openAudioAnalysis(options?: AnalysisOptions): Promise<AudioAnalysisSession>;
  play(): Promise<void>;
  pause(): Promise<void>;
  stop(): Promise<void>;
  seek(seconds: number): Promise<void>;
  requestFullscreen(): Promise<void>;
  exitFullscreen(): Promise<void>;
};

export type CaptureOptions = {
  source:'system'|'self'; signal:'energy'|'voice'|'speech'; vibrate:boolean;
  threshold:number; intensity:number; duration:number; interval:number;
};
export type CaptureSample = {
  sequence:number; elapsedMs:number; features:AcousticFeatures; frame:AudioFrame|null;
  level:number; pulses:number; peaks:number[];
};
export type CaptureStatus = {
  state:'running'|'paused'|'stopped'; error?:string; sample:Partial<CaptureSample>;
};
export type CaptureSession = {
  getStatus():Promise<CaptureStatus>;
  pause():Promise<CaptureStatus>;
  resume():Promise<CaptureStatus>;
  stop():Promise<CaptureStatus>;
  subscribe(callback:(value:CaptureStatus)=>void):Off;
};

export type SpeechStatus = 'finished' | 'interrupted' | 'stopped';
export type SpeechOptions = {
  interrupt?: boolean;
  /** Use bundled LtVox for short, time-sensitive cues. */
  fast?: boolean;
  /** Playback head in thousandths, reported only while playing. */
  onProgress?: (position: number) => void;
};

export type AvatarMotion = string; // Use getState().motions for the loaded model.
export type AvatarResult = {
  status: 'ok' | 'loading' | 'busy' | 'unsupported' | 'unavailable' | 'invalid';
  motions: AvatarMotion[];
  expressions: string[];
};

export type HostCapabilitySDK = {
  auth: HostAuth;
  avatar: {
    getState(): Promise<AvatarResult>;
    playMotion(name: AvatarMotion): Promise<AvatarResult>;
    setExpression(name: string): Promise<AvatarResult>;
  };
  tts: {
    speak(text: string, options?: SpeechOptions): Promise<SpeechStatus>;
    stop(): Promise<void>;
  };
  audioCapture: {
    getSupport():Promise<{version:1; background:boolean}>;
    start(options:CaptureOptions):Promise<CaptureSession>;
  };
  /** Async MiniService installation, RPC and scoped event subscriptions. */
  services: HostServiceSDK;
  haptics: {
    getSupport(): Promise<{available:boolean; amplitudeControl:boolean}>;
    pulse(options:{durationMs:number; amplitude:number}): Promise<boolean>;
    stop(): Promise<void>;
  };
  mcp: {registerTools: typeof registerPageTools};
  video: {
    setMediaContext(data:{title:string;episode?:string;src?:string;mimeType?:string;sessionId?:string}):Promise<void>;
    setDanmakuVisible(show:boolean):Promise<void>;
    sendDanmaku(text:string):Promise<void>;
    prepareAnalysis():Promise<void>;
    onAnalysisProgress(fn:(data:AnalysisEvent)=>void):()=>void;
    onDanmaku(fn:(data:CompanionMessage)=>void):()=>void;
    getSupport(): Promise<HostVideoSupport>; createContext(id: string): HostVideoContext };
  motion: { get(): Promise<boolean> };
  navigation: {
    setDepth(depth: 0 | 1): Promise<void>;
    setNavigationBarColor(options: { backgroundColor: string; frontColor: '#ffffff' | '#000000' }): Promise<void>;
  };
  theme: { get(): Promise<HostThemeMode> };
  network: {
    getSupport(): Promise<HostNetworkSupport>;
    /** A grouped session requires explicit native consent. Omitting options retains exact-origin behavior. */
    createSession(url: string, options?: HostNetworkSessionOptions): Promise<HostNetworkSession>;
    cancel(requestId:string):Promise<void>;
    authorizeService(url:string): Promise<{origin:string}>;
    request(url: string, options?: HostNetworkRequestOptions): Promise<HostNetworkResponse>;
  };
  images: {
    load(url: string, options?: HostImageLoadOptions): Promise<HostImageResource>;
    release(src: string): Promise<void>;
  };
  storage: {
    get(key: string): Promise<string | null>;
    set(key: string, value: string): Promise<void>;
    getJSON(key: string): Promise<JsonValue | undefined>;
    setJSON(key: string, data: JsonValue): Promise<void>;
    getInfo(): Promise<HostStorageInfo>;
    clear(): Promise<void>;
    remove(key: string): Promise<boolean>;
  };
  permissions: {
    open(): Promise<HostCapabilityConsent>;
  };
  bluetooth: {
    pick(): Promise<HostBluetoothDevice>;
    connect(): Promise<HostBluetoothStatus>;
    disconnect(): Promise<HostBluetoothStatus>;
    status(): Promise<HostBluetoothStatus>;
  };
  agent: ContextAgent & {
    openChat():Promise<void>;
    sendMessage(text:string,options?:{bullet?:boolean}):Promise<void>;
    getState():Promise<{active:boolean}>;
    onStateChange(fn:(data:{active:boolean})=>void):()=>void;
    onMessage(fn:(data:CompanionMessage)=>void):()=>void;
    /**
     * Opens the native character chooser and turn confirmation for [scenario], then resolves
     * with the current character's reply only. The host keeps account, AppID, character and
     * transcript state; repeat calls start a new native-mediated turn. The user can cancel.
     *
     * ```ts
     * const { reply } = await getHostCapabilitySDK().agent.play('雨夜，客栈门口来了一位陌生人。');
     * ```
     */
    play(scenario: string): Promise<HostAgentReply>;
    /** Native foreground session. Only the consent state is exposed, never the reply. */
    prepareLiveCoach(): Promise<boolean>;
    startLiveCoach(initial: LiveState): Promise<LiveCoach>;
    authorizeSeat(seat:string): Promise<SeatGrant>;
    getSupport(): Promise<{protocolVersion: 1}>;
    act(input: ActInput): Promise<Choice>;
    act(input: GameDecision): Promise<{actionId:string}>;
    createSession(spec: SessionSpec): Promise<Session>;
    resumeSession: AgentSDK['resumeSession'];
    sessionHistory: AgentSDK['sessionHistory'];
    publicHistory: AgentSDK['publicHistory'];
    deleteHistory: AgentSDK['deleteHistory'];
    createSession<S,O,V>(rules: GameRules<S,O,V>,seed:number): GameSession<S,O,V>;
    companion(op: 'start' | 'stop' | 'restore' | 'suspend' | 'status' | 'event' | 'invalidate', event?: string): Promise<boolean>;
  };
};

/** Raw callback bridge implemented by HostCapabilityModule. */
export type HostCapabilityNativeBridge = {
  auth?(request: string, callback: (json: string) => void): void;
  tts(action: string, json: string, callback: (json: string) => void): void;
  getTheme(callback: (json: string) => void): void;
  audioCapture(action:string, raw:string, callback:(json:string)=>void):void;
  haptic(action:string, durationMs:number, amplitude:number, callback:(json:string)=>void):void;
  getNetworkSupport(callback: (json: string) => void): void;
  createNetworkSession(url: string, optionsJson: string, callback: (json: string) => void): void;
  getVideoSupport(callback: (json: string) => void): void;
  getMotionSettings(callback: (json: string) => void): void;
  setNavigationBarColor(background: string, front: string, callback: (json: string) => void): void;
  setNavigationDepth(depth: number, callback: (json: string) => void): void;
  request(url: string, callback: (json: string) => void): void;
  authorizeService(url:string, callback:(json:string)=>void):void;
  cancelRequest(id:string,callback:(json:string)=>void):void;
  clearNetworkSession(origin:string,callback:(json:string)=>void):void;
  pageCapability(op:string,raw:string,callback:(json:string)=>void):void;
  requestWithOptions(url: string, optionsJson: string, callback: (json: string) => void): void;
  prepareImage(url: string, optionsJson: string, callback: (json: string) => void): void;
  releaseImage(src: string, callback: (json: string) => void): void;
  showPermissions(callback: (json: string) => void): void;
  storageGet(key: string, callback: (json: string) => void): void;
  storageSet(key: string, value: string, callback: (json: string) => void): void;
  storageInfo(callback: (json: string) => void): void;
  storageClear(callback: (json: string) => void): void;
  storageRemove(key: string, callback: (json: string) => void): void;
  blePickDevice(callback: (json: string) => void): void;
  bleConnect(callback: (json: string) => void): void;
  bleDisconnect(callback: (json: string) => void): void;
  bleStatus(callback: (json: string) => void): void;
  gameSound?(cue: string): void;
  avatar(method: string, name: string, callback: (json: string) => void): void;
  agentCompanion(op: string, event: string, callback: (json: string) => void): void;
  agentPlay(scenario: string, callback: (json: string) => void): void;
  recentProgress(frame: string, callback: (json: string) => void): void;
  agentContext(requestJson: string, callback: (json: string) => void): void;
  agentSession(op: string, requestJson: string, callback: (json: string) => void): void;
};

declare module '@lynx-js/types' {
  interface GlobalProps { theme?: HostThemeMode; reducedMotion?: boolean; agentContextPullV1?: boolean; authV1?: boolean }
  interface NativeModules {
    // The native Lynx proxy reports every method present to the JS "in" operator.
    MiniAppHost?: HostSDK & Partial<HostCapabilityNativeBridge> & { webPreview?: boolean };
  }
}

type NativeSuccess = { ok: true } & Record<string, unknown>;
type NativeFailure = { ok: false; error: { code: string; message: string } };
type NativeEnvelope = NativeSuccess | NativeFailure;
type NativeMethodName = keyof HostCapabilityNativeBridge;

const UNAVAILABLE_MESSAGE =
  '宿主原生能力不可用：请在 WorkBench Android 宿主中打开该小程序，并从事件处理函数或 useEffect 中调用。';

function parseEnvelope(raw: unknown): NativeEnvelope {
  if (typeof raw !== 'string') {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的响应');
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw) as unknown;
  } catch {
    throw new HostCapabilityError('invalid_response', '宿主返回了无法解析的响应');
  }
  if (typeof parsed !== 'object' || parsed === null) {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的响应');
  }
  const envelope = parsed as Record<string, unknown>;
  if (envelope.ok !== true && envelope.ok !== false) {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的响应');
  }
  if (envelope.ok === false) {
    const error = envelope.error;
    if (typeof error !== 'object' || error === null) {
      throw new HostCapabilityError('invalid_response', '宿主返回了无效的错误');
    }
    const details = error as Record<string, unknown>;
    if (typeof details.code !== 'string') {
      throw new HostCapabilityError('invalid_response', '宿主返回了无效的错误');
    }
    return {
      ok: false,
      error: {
        code: details.code,
        message: typeof details.message === 'string' ? details.message : '',
      },
    };
  }
  return envelope as NativeSuccess;
}

function call<T>(method: NativeMethodName, args: (string | number)[]): Promise<T> {
  'background only';
  return new Promise<T>((resolve, reject) => {
    if (typeof NativeModules === 'undefined') {
      reject(new HostCapabilityError('unavailable', UNAVAILABLE_MESSAGE));
      return;
    }
    const module = NativeModules.MiniAppHost as unknown as Record<string, unknown> | undefined;
    const methodValue = module?.[method];
    if (typeof methodValue !== 'function') {
      reject(new HostCapabilityError('unavailable', UNAVAILABLE_MESSAGE));
      return;
    }
    let settled = false;
    const timeout = method === 'agentContext' || method === 'recentProgress' ? setTimeout(() => {
      settled = true;
      reject(new HostCapabilityError('timeout', '未收到上下文回执'));
    }, 5000) : undefined;
    const onResult = (raw: unknown): void => {
      if (timeout !== undefined) clearTimeout(timeout);
      if (settled) return;
      settled = true;
      try {
        const envelope = parseEnvelope(raw);
        if (envelope.ok === false) {
          reject(new HostCapabilityError(envelope.error.code, envelope.error.message));
          return;
        }
        resolve(envelope as unknown as T);
      } catch (error) {
        reject(
          error instanceof HostCapabilityError
            ? error
            : new HostCapabilityError('invalid_response', '宿主返回了无效的响应'),
        );
      }
    };
    try {
      (methodValue as (...params: unknown[]) => void).apply(module, [...args, onResult]);
    } catch (error) {
      if (settled) return;
      settled = true;
      if (timeout !== undefined) clearTimeout(timeout);
      reject(
        new HostCapabilityError(
          'unavailable',
          error instanceof Error ? error.message : UNAVAILABLE_MESSAGE,
        ),
      );
    }
  });
}

type ObjectData = Record<string, unknown>
export type PageTool = {
  name: string
  description: string
  fields?: Record<string,'string'|'integer'|'number'|'boolean'>
  run: (args:ObjectData)=>ObjectData|Promise<ObjectData>
}


export type CompanionMessage={sender:string;name:string;text:string;at:number;bullet:boolean;prepared?:boolean}
export type AnalysisEvent={label?:string}
function pageCommand(op:string,data:Record<string,unknown>={}):Promise<{active:boolean}> {
  return call<{active:boolean}>('pageCapability',[op,JSON.stringify(data)])
}
function onCompanion<T>(kind:string,fn:(data:T)=>void) {
  'background only'
  const emitter=lynx.getJSModule('GlobalEventEmitter')
  const receive=(raw:unknown)=>{
    const e=JSON.parse(String(raw))
    if(e.kind===kind)fn(e)
  }
  emitter.addListener('phubCompanionV1',receive)
  return ()=>emitter.removeListener('phubCompanionV1',receive)
}

export function describePageTools(tools:PageTool[]) {
  const seen=new Set<string>()
  return tools.map(({name,description,fields={}})=>{
    if(!/^page\.[a-zA-Z][a-zA-Z0-9_]{0,39}$/.test(name) || seen.has(name)) throw new Error('页面工具名称无效或重复')
    seen.add(name)
    const properties=Object.fromEntries(Object.entries(fields).map(([key,type])=>[key,{type}]))
    return {name,description,inputSchema:{type:'object',properties,required:Object.keys(fields),additionalProperties:false}}
  })
}

// One native tool registry per Lynx page. A late cleanup from an old view
// must not clear the current registration, even if both use the same names.
let detachPageTools: (()=>void) | undefined

/** Replace the page's entire tool set. Dispose on navigation or unmount. */
export function registerPageTools(tools:PageTool[], options:{watch?:boolean}={}) {
  'background only'
  let live=true
  const emitter=lynx.getJSModule('GlobalEventEmitter')
  const handlers=new Map(tools.map(t=>[t.name,t.run]))
  const definitions=describePageTools(tools)
  const listener=async (raw:unknown)=>{
    if(!live) return
    const e=JSON.parse(String(raw))
    if(e.kind!=='tool')return
    let result:ObjectData
    try {
      const fn=handlers.get(e.name)
      if(!fn) throw Error()
      result=await fn(e.arguments)
    } catch {result={error:'page_tool_failed'}}
    if(live) await pageCommand('resolve',{id:e.id,result}).catch(()=>{})
  }
  const detach=()=>{
    if(!live) return
    live=false
    emitter.removeListener('phubPageToolV1',listener)
    if(detachPageTools===detach) detachPageTools=undefined
  }
  detachPageTools?.()
  detachPageTools=detach
  emitter.addListener('phubPageToolV1',listener)
  const ready=pageCommand('register',{tools:definitions,watch:!!options.watch})
  void ready.catch(detach)
  return {ready,dispose(){
    if(detachPageTools!==detach) return
    detach()
    void pageCommand('register',{tools:[],watch:!!options.watch}).catch(()=>{})
  }}
}

function readFeatures(value: unknown): HostFeatures {
  const features: HostFeatures = {};
  if (value && typeof value === 'object' && !Array.isArray(value)) {
    for (const key of hostFeatures) {
      if (Object.prototype.hasOwnProperty.call(value, key) && (value as Record<string,unknown>)[key] === 1) features[key] = 1;
    }
  }
  return features;
}

export function isGroupedSessionId(value: unknown): value is string {
  return typeof value === 'string' && /^ng:[A-Za-z0-9_-]{1,125}$/.test(value);
}

function requireNativeNetwork() {
  'background only';
  const module = typeof NativeModules !== 'undefined' && NativeModules.MiniAppHost;
  if (!module || module.webPreview === true || typeof module.getNetworkSupport !== 'function') {
    throw new HostCapabilityError('unavailable', '当前宿主不支持授权域组');
  }
}

function asExchangeStatus(envelope: NativeSuccess): HostNetworkResponse {
  const {status, body} = asNetworkResponse(envelope);
  try {
    const parsed = JSON.parse(body);
    const code = parsed?.code;
    const detail = parsed?.data?.code;
    if (Number.isSafeInteger(code) && (detail === undefined || Number.isSafeInteger(detail))) {
      return { status, body: JSON.stringify(detail === undefined ? {code} : {code, data:{code:detail}}) };
    }
  } catch { /* Never propagate the credential response or the JSON parser's excerpt. */ }
  throw new HostCapabilityError('invalid_response', '宿主返回了无效的登录状态');
}

function asNetworkResponse(envelope: NativeSuccess): HostNetworkResponse {
  const status = envelope.status;
  const body = envelope.body;
  if (typeof status !== 'number' || Math.floor(status) !== status || typeof body !== 'string') {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的网络响应');
  }
  const contentType = envelope.contentType;
  return {
    status,
    headers: envelope.headers && typeof envelope.headers === 'object'
      ? Object.fromEntries(Object.entries(envelope.headers).filter(([name,value]) =>
          !/^set-cookie2?$/i.test(name) && typeof value === 'string'))
      : undefined,
    body,
    contentType: typeof contentType === 'string' ? contentType : undefined,
    encoding: typeof envelope.encoding === 'string' ? envelope.encoding : undefined,
  };
}

function readGrant(value: unknown): HostCapabilityGrant {
  if (typeof value !== 'object' || value === null) {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的授权状态');
  }
  const grant = value as Record<string, unknown>;
  return {
    network: grant.network === true,
    storage: grant.storage === true,
    bluetooth: grant.bluetooth === true,
  };
}

function asConsent(envelope: NativeSuccess): HostCapabilityConsent {
  return {
    granted: readGrant(envelope.granted),
    declared: readGrant(envelope.declared),
  };
}

function readDevice(value: unknown): HostBluetoothDevice | undefined {
  if (typeof value !== 'object' || value === null) return undefined;
  const record = value as Record<string, unknown>;
  const id = record.id;
  if (typeof id !== 'string') return undefined;
  const name = record.name;
  return {
    id,
    name: typeof name === 'string' ? name : '蓝牙设备',
  };
}

function asPickedDevice(envelope: NativeSuccess): HostBluetoothDevice {
  const device = readDevice(envelope.device);
  if (device === undefined) {
    throw new HostCapabilityError('invalid_response', '宿主未返回已选择的蓝牙设备');
  }
  return device;
}

function isBluetoothState(value: unknown): value is HostBluetoothState {
  return (
    value === 'disconnected' ||
    value === 'connecting' ||
    value === 'connected' ||
    value === 'disconnecting' ||
    value === 'failed'
  );
}

function asBluetoothStatus(envelope: NativeSuccess): HostBluetoothStatus {
  const state = envelope.state;
  if (!isBluetoothState(state)) {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的蓝牙状态');
  }
  return {
    state,
    device: readDevice(envelope.device),
    bluetoothEnabled: envelope.bluetoothEnabled === true,
  };
}

// Validate before serialization so JSON.stringify cannot silently discard fields or run toJSON.
function validateJSON(value: unknown, parents = new Set<object>()): asserts value is JsonValue {
  if (value === null || typeof value === 'string' || typeof value === 'boolean' || Number.isFinite(value)) return;
  if (typeof value !== 'object' || parents.has(value)) throw new Error('Invalid JSON value');
  const array = Array.isArray(value);
  const prototype = Object.getPrototypeOf(value);
  if (array ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null) {
    throw new Error('Expected a plain object or array');
  }
  if (Object.getOwnPropertySymbols(value).length) {
    throw new Error('Unsupported JSON properties');
  }
  parents.add(value);
  const keys = Object.getOwnPropertyNames(value);
  if (array && keys.length !== value.length + 1) throw new Error('Sparse array');
  for (const key of keys) {
    if (array && key === 'length') continue;
    const property = Object.getOwnPropertyDescriptor(value, key);
    if (!property?.enumerable || !('value' in property) ||
        (array && (!Number.isInteger(+key) || +key < 0 || +key >= value.length || String(+key) !== key))) {
      throw new Error('Unsupported JSON property');
    }
    validateJSON(property.value, parents);
  }
  parents.delete(value);
}

function readStorageValue(envelope: NativeSuccess): string | null {
  const value = envelope.value;
  if (value === null || value === undefined) return null;
  if (typeof value !== 'string') {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的存储值');
  }
  return value;
}

const MAX_AGENT_SCENARIO_CHARACTERS = 2000;

/** Counts Unicode code points, matching the host's 2000-character scenario limit. */
function countCharacters(value: string): number {
  let count = 0;
  let index = 0;
  while (index < value.length) {
    const code = value.codePointAt(index) ?? 0;
    index += code > 0xffff ? 2 : 1;
    count += 1;
  }
  return count;
}

function requireAgentScenario(value: unknown): string {
  if (typeof value !== 'string') {
    throw new HostCapabilityError('invalid_scenario', '角色扮演场景必须是字符串');
  }
  if (countCharacters(value) > MAX_AGENT_SCENARIO_CHARACTERS) {
    throw new HostCapabilityError('invalid_scenario', '角色扮演场景超过 2000 个字符');
  }
  return value;
}

function asAgentReply(envelope: NativeSuccess): HostAgentReply {
  if (typeof envelope.reply !== 'string') {
    throw new HostCapabilityError('invalid_reply', '宿主未返回有效的角色回复');
  }
  return { reply: envelope.reply };
}

function asImageResource(envelope: NativeSuccess): HostImageResource {
  const { src, width, height, byteLength } = envelope;
  const uuid = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
  if (typeof src !== 'string' || !new RegExp(`^phub-image://${uuid}/${uuid}$`).test(src) ||
      typeof width !== 'number' || !Number.isInteger(width) || width <= 0 || width > 4096 ||
      typeof height !== 'number' || !Number.isInteger(height) || height <= 0 || height > 4096 ||
      width * height > 4_194_304 || typeof byteLength !== 'number' || !Number.isInteger(byteLength) ||
      byteLength <= 0 || byteLength > 209_715_200) {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的图片资源');
  }
  return { src, width, height, byteLength };
}

export function videoQualityCommand(id: string, request: Record<string, unknown>): Promise<string> {
  return invokeVideo<string>(id, 'quality', { request: JSON.stringify(request) });
}

async function qualityState(id: string): Promise<{options: HostQuality[]; current: string | null}> {
  const raw = await videoQualityCommand(id, {action:'list'});
  try {
    const state = JSON.parse(raw);
    const options = state.options.map(({id, label}: HostQuality) => {
      if (typeof id !== 'string' || typeof label !== 'string') throw Error();
      return {id, label};
    });
    if (state.current !== null && !options.some((q: HostQuality) => q.id === state.current)) throw Error();
    return {options, current:state.current};
  } catch {
    throw new HostCapabilityError('invalid_response', '宿主返回了无效的清晰度列表');
  }
}

/** Native UI methods use Lynx's {success:true} callback, not the module JSON envelope. */
function invokeVideo<T = void>(id: string, method: string, params?: { position: number } | { request: string }): Promise<T> {
  'background only';
  const ready = method === 'audioAnalysis' ? Promise.resolve() : capabilitySDK.video.getSupport().then(support => {
    if (method === 'quality' && support.qualityVersion !== 1) {
      throw new HostCapabilityError('unavailable', '宿主不支持清晰度选择');
    }
  });
  return ready.then(() => new Promise<T>((resolve, reject) => {
    if (!/^[A-Za-z_][A-Za-z0-9_-]*$/.test(id)) {
      reject(new HostCapabilityError('invalid_value', '播放器 id 必须是有效的元素标识'));
      return;
    }
    if (typeof lynx === 'undefined' || typeof lynx.createSelectorQuery !== 'function') {
      reject(new HostCapabilityError('unavailable', UNAVAILABLE_MESSAGE));
      return;
    }
    let settled = false;
    const timer = method === 'audioAnalysis' || method === 'quality' ? setTimeout(() => {
      if (!settled) {
        settled = true;
        reject(new HostCapabilityError('timeout', method === 'quality' ? '清晰度请求超时' : '音频分析请求超时'));
      }
    }, method === 'quality' ? 35000 : 5000) : undefined;
    const finish = (success: boolean, result: unknown) => {
      if (timer !== undefined) clearTimeout(timer);
      if (settled) return;
      settled = true;
      const details = typeof result === 'object' && result !== null
        ? result as Record<string, unknown> : {};
      if (success && details.success === true) { resolve(details.data as T); return; }
      const code = typeof details.errorCode === 'number' || typeof details.errorCode === 'string'
        ? String(details.errorCode) : success ? 'invalid_response' : 'video_error';
      reject(new HostCapabilityError(code,
        typeof details.errorMsg === 'string' ? details.errorMsg
          : typeof details.msg === 'string' ? details.msg : '播放器操作失败'));
    };
    try {
      lynx.createSelectorQuery().select('#' + id).invoke({
        method, ...(params === undefined ? {} : { params }),
        success: (result: unknown) => finish(true, result),
        fail: (result: unknown) => finish(false, result),
      }).exec();
    } catch (error) {
      finish(false, { msg: error instanceof Error ? error.message : '播放器不可用' });
    }
  }));
}

// A Lynx background runtime is scoped to one page. Existing GameKit instances
// must stop sending queued feedback when this page selects the new event source.
let contextPage: typeof NativeModules | undefined;
export function usesContextEvents(): boolean {
  'background only';
  return typeof NativeModules !== 'undefined' && contextPage === NativeModules;
}

const contextAgent = createContextAgent(
  () => {
    'background only';
    return typeof NativeModules !== 'undefined' && typeof NativeModules.MiniAppHost?.agentContext === 'function';
  },
  async packet => {
    'background only';
    const page = NativeModules;
    const reply = await call<AgentContextResponse>('agentContext', [JSON.stringify(packet)]);
    if (reply.id === packet.id && reply.ok && (packet.op === 'emit' || packet.op === 'updateContext')) contextPage = page;
    return reply;
  },
  (code, message) => new HostCapabilityError(code, message),
  error => {
    'background only';
    const preview = NativeModules.MiniAppHost as { webPreview?: boolean; reportAgentError?: (code: string, message: string) => void };
    if (preview?.webPreview) preview.reportAgentError?.(error.code, error.message);
  },
  receive => {
    'background only';
    if (typeof lynx === 'undefined' || !lynx.__globalProps?.agentContextPullV1) return;
    const emitter = lynx.getJSModule('GlobalEventEmitter') as {
      addListener(event: string, fn: (id: string) => void): void;
      removeListener(event: string, fn: (id: string) => void): void;
    };
    const listener = (id: string) => receive(Number(id));
    emitter.addListener('agentContextPullV1', listener);
    return () => emitter.removeListener('agentContextPullV1', listener);
  },
);

const agentV1 = createAgentSDK((op, raw) => call<NativeSuccess>('agentSession', [op, raw]));

function createGameSession(spec: SessionSpec): Promise<Session>;
function createGameSession<S,O,V>(rules: GameRules<S,O,V>, seed: number): GameSession<S,O,V>;
function createGameSession<S,O,V>(rules: GameRules<S,O,V> | SessionSpec, seed?: number) {
  'background only';
  if (seed !== undefined) return new GameSession(rules as GameRules<S,O,V>, seed);
  return agentV1.createSession(rules as SessionSpec);
}

async function actGame(input: ActInput): Promise<Choice>;
async function actGame(input: GameDecision): Promise<{actionId:string}>;
async function actGame(input: GameDecision | ActInput): Promise<Choice> {
  'background only';
  if ('scene' in input) return agentV1.act(input);
  const ids = validateActions(input.actions);
  const observation = input.observation + '\n只返回一个合法操作的 id 原文。';
  const {actionId} = await call<{actionId:string}>('agentCompanion',
    ['act',JSON.stringify({observation,actions:input.actions})]);
  if(!ids.has(actionId)) throw new Error('非法动作');
  return {actionId};
}

let speechSequence = 0;
function speechCall<T>(action: string, args: object): Promise<T> {
  if (typeof NativeModules === 'undefined' || typeof NativeModules.MiniAppHost?.tts !== 'function') {
    return Promise.reject(new HostCapabilityError('unsupported', '当前宿主不支持朗读'));
  }
  return call<T>('tts', [action, JSON.stringify(args)]);
}

async function avatarRequest(method: string, name = ''): Promise<AvatarResult> {
  'background only';
  if (typeof name !== 'string' || name.length > 40) return { status: 'invalid', motions: [], expressions: [] };
  try {
    const { status, motions, expressions } = await call<AvatarResult>('avatar', [method, name]);
    if (Array.isArray(motions) && Array.isArray(expressions)) return { status, motions, expressions };
  } catch { /* Older hosts do not provide the optional avatar bridge. */ }
  return { status: 'unavailable', motions: [], expressions: [] };
}

const hostAuth = createHostAuth(
  async request => {
    'background only';
    if (typeof lynx === 'undefined' || lynx.__globalProps?.authV1 !== true ||
        typeof NativeModules === 'undefined' || typeof NativeModules.MiniAppHost?.auth !== 'function') {
      throw new AuthError('unsupported');
    }
    const page = NativeModules;
    const response = await call<NativeSuccess>('auth', [JSON.stringify(request)]).catch(error => {
      if (error instanceof HostCapabilityError) throw new AuthError(error.code, error.message);
      throw new AuthError('unavailable');
    });
    if (page !== NativeModules) throw new AuthError('closed');
    return response;
  },
  listener => {
    'background only';
    if (typeof NativeModules === 'undefined' || typeof NativeModules.MiniAppHost?.auth !== 'function' ||
        typeof lynx === 'undefined' || lynx.__globalProps?.authV1 !== true) throw new AuthError('unsupported');
    const emitter = lynx.getJSModule('GlobalEventEmitter') as {
      addListener(event: string, fn: (change: string) => void): void;
      removeListener(event: string, fn: (change: string) => void): void;
    };
    emitter.addListener('hostAuthStateChange', listener);
    return () => emitter.removeListener('hostAuthStateChange', listener);
  },
);

const capabilitySDK: HostCapabilitySDK = {
  auth: hostAuth,
  avatar: {
    getState: () => avatarRequest('getState'),
    playMotion: (name) => avatarRequest('playMotion', name),
    setExpression: (name) => avatarRequest('setExpression', name),
  },
  tts: {
    async speak(text, options = {}) {
      if (typeof text !== 'string' || !text.trim() || text.length > 200) {
        throw new HostCapabilityError('invalid_argument', '朗读内容应为 1 到 200 个字符');
      }
      const id = String(++speechSequence);
      const { interrupt = false, fast = false, onProgress } = options;
      let pending = false, ended = false;
      const timer = onProgress && setInterval(async () => {
        if (pending || ended) return;
        pending = true;
        try {
          const { position } = await speechCall<{ position: number }>('position', { id });
          if (!ended && position > 0 && position <= 1000) onProgress(position);
        } catch { /* Progress is optional. The speak callback owns completion. */ }
        finally { pending = false; }
      }, 90);
      try {
        const { status } = await speechCall<{ status: SpeechStatus }>('speak', { id, text, interrupt, fast });
        if (status !== 'finished' && status !== 'stopped' && status !== 'interrupted') {
          throw new HostCapabilityError('invalid_response', '宿主返回了无效的朗读状态');
        }
        return status;
      } finally {
        ended = true;
        if (timer !== undefined) clearInterval(timer);
      }
    },
    async stop() { await speechCall('stop', {}); },
  },
  services: hostServices,
  audioCapture: {
    getSupport: () => call('audioCapture',['support','{}']),
    async start(options) {
      const {sessionId}=await call<{sessionId:string}>('audioCapture',['start',JSON.stringify(options)]);
      const request=(op:string)=>call<CaptureStatus>('audioCapture',[op,JSON.stringify({sessionId})]);
      return {
        getStatus:()=>request('status'), pause:()=>request('pause'),
        resume:()=>request('resume'), stop:()=>request('stop'),
        subscribe(callback) {
          let closed=false;
          let timer:ReturnType<typeof setTimeout>|undefined;
          async function poll() {
            'background only';
            let value:CaptureStatus;
            try { value=await request('status'); }
            catch { value={state:'stopped',sample:{},error:'无法读取会话状态'}; }
            if(closed)return;
            callback(value);
            if(!closed && value.state!=='stopped')timer=setTimeout(poll,200);
          }
          void poll();
          return ()=>{closed=true;if(timer!==undefined)clearTimeout(timer);};
        },
      };
    },
  },
  haptics: {
    async getSupport() {
      const value = await call<NativeSuccess>('haptic', ['support', 0, 0]);
      return { available: value.available === true, amplitudeControl: value.amplitudeControl === true };
    },
    async pulse({durationMs, amplitude}) {
      if (!Number.isInteger(durationMs) || durationMs < 10 || durationMs > 250 ||
          !Number.isInteger(amplitude) || amplitude < 1 || amplitude > 255) {
        throw new HostCapabilityError('invalid_value', '震动时长为 10–250 毫秒，强度为 1–255');
      }
      return (await call<NativeSuccess>('haptic', ['pulse', durationMs, amplitude])).played === true;
    },
    async stop() { await call('haptic', ['stop', 0, 0]); },
  },
  navigation: {
    async setNavigationBarColor(options) {
      if (typeof options?.backgroundColor !== 'string' || !/^#[0-9a-f]{6}$/i.test(options.backgroundColor)
        || !['#ffffff', '#000000'].includes(options.frontColor)) {
        throw new HostCapabilityError('invalid_value', '导航栏颜色无效');
      }
      await call<NativeSuccess>('setNavigationBarColor', [options.backgroundColor, options.frontColor]);
    },
    async setDepth(depth: 0 | 1): Promise<void> {
      if (depth !== 0 && depth !== 1) throw new HostCapabilityError('invalid_value', '页面深度必须为 0 或 1');
      await call<NativeSuccess>('setNavigationDepth', [depth]);
    },
  },
  mcp:{registerTools:registerPageTools},
  video: {
    async setMediaContext(data){await pageCommand('media',data);},
    async setDanmakuVisible(show){await pageCommand('visible',{show});},
    async sendDanmaku(text){await pageCommand('replay',{text});},
    async prepareAnalysis(){await pageCommand('prepare');},
    onAnalysisProgress:fn=>onCompanion('preparation',fn),
    onDanmaku:fn=>onCompanion<CompanionMessage>('message',m=>{if(m.bullet)fn(m);}),
    async getSupport(): Promise<HostVideoSupport> {
      'background only';
      if (typeof NativeModules === 'undefined' || typeof NativeModules.MiniAppHost?.getVideoSupport !== 'function') {
        throw new HostCapabilityError('unavailable', '当前宿主不支持统一视频控件，请升级 WorkBench APP 后重试。');
      }
      const envelope = await call<NativeSuccess>('getVideoSupport', []);
      if (typeof envelope.controlsVersion !== 'number') {
        throw new HostCapabilityError('invalid_response', '宿主返回了无效的视频能力');
      }
      if (envelope.controlsVersion !== 1) {
        throw new HostCapabilityError('unavailable', '当前宿主不支持统一视频控件，请升级 WorkBench APP 后重试。');
      }
      const support: HostVideoSupport = { controlsVersion: 1 };
      if (envelope.qualityVersion === 1 && NativeModules.MiniAppHost.webPreview !== true) support.qualityVersion = 1;
      if (envelope.audioAnalysisVersion === 1) {
        support.audioAnalysisVersion = 1;
        if (envelope.webMediaVersion === 1) support.webMediaVersion = 1;
      }
      if (envelope.capabilities !== undefined && NativeModules.MiniAppHost.webPreview !== true) {
        support.capabilities = readFeatures(envelope.capabilities);
      }
      return support;
    },
    createContext(id: string): HostVideoContext {
      return {
        getQualities: async () => (await qualityState(id)).options,
        getCurrentQuality: async () => (await qualityState(id)).current,
        async setQuality(qualityId) {
          if (typeof qualityId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(qualityId)) {
            throw new HostCapabilityError('invalid_value', '无效的清晰度标识');
          }
          await videoQualityCommand(id, {action:'select', id:qualityId});
        },
        openAudioAnalysis: options => openAnalysis(id, options),
        play: () => invokeVideo(id, 'play'), pause: () => invokeVideo(id, 'pause'),
        stop: () => invokeVideo(id, 'stop'),
        seek(seconds: number): Promise<void> {
          if (!Number.isFinite(seconds) || seconds < 0) {
            return Promise.reject(new HostCapabilityError('invalid_value', '播放位置必须是有限的非负秒数'));
          }
          return invokeVideo(id, 'seek', { position: seconds });
        },
        requestFullscreen: () => invokeVideo(id, 'requestFullscreen'),
        exitFullscreen: () => invokeVideo(id, 'exitFullscreen'),
      };
    },
  },
  motion: {
    async get(): Promise<boolean> {
      const envelope = await call<NativeSuccess>('getMotionSettings', []);
      if (typeof envelope.reduced !== 'boolean') {
        throw new HostCapabilityError('invalid_response', '宿主返回了无效的动态效果设置');
      }
      return envelope.reduced;
    },
  },
  theme: {
    async get(): Promise<HostThemeMode> {
      const envelope = await call<NativeSuccess>('getTheme', []);
      if (envelope.theme !== 'dark' && envelope.theme !== 'light') {
        throw new HostCapabilityError('invalid_response', '宿主返回了无效的主题');
      }
      return envelope.theme;
    },
  },
  network: {
    async getSupport() {
      'background only';
      requireNativeNetwork();
      const result = await call<NativeSuccess>('getNetworkSupport', []);
      return { capabilities: readFeatures(result.capabilities) };
    },
    async createSession(url: string, options?: HostNetworkSessionOptions) {
      'background only';
      if (options === undefined) {
        const {origin} = await this.authorizeService(url);
        return {
          id: origin,
          request: (target: string, request: HostNetworkRequestOptions = {}) =>
            this.request(target, {...request, sessionId: origin}),
          clear: async () => { await call('clearNetworkSession', [origin]); },
        };
      }
      const {capabilities} = await this.getSupport();
      if (capabilities.networkGroups !== 1 || (options?.persist && capabilities.securePersistence !== 1)) {
        throw new HostCapabilityError('unavailable', '当前宿主缺少请求的网络会话能力');
      }
      if (!options || typeof options.group !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/.test(options.group) ||
          (options.persist !== undefined && typeof options.persist !== 'boolean')) {
        throw new HostCapabilityError('invalid_value', '无效的授权域组配置');
      }
      if (!/^https:\/\/[a-z0-9.-]+(?::443)?(?:[/?][^#\s\\]*)?$/i.test(url)) {
        throw new HostCapabilityError('invalid_url', '授权域组仅支持默认端口 HTTPS 来源');
      }
      const {sessionId} = await call<NativeSuccess>('createNetworkSession', [
        url, JSON.stringify({group:options.group, persist:options.persist === true}),
      ]);
      if (!isGroupedSessionId(sessionId)) throw new HostCapabilityError('invalid_response', '无效的网络会话');
      let live = true;
      function requireLive() {
        if (!live) throw new HostCapabilityError('closed', '网络会话已清除');
      }
      return {
        id: sessionId,
        request: async (target: string, request: HostNetworkRequestOptions = {}) => {
          requireLive();
          const response = await this.request(target, {...request, sessionId});
          requireLive();
          return response;
        },
        clear: async () => {
          live = false;
          await call('clearNetworkSession', [sessionId]);
        },
      };
    },
    async cancel(id:string){await call('cancelRequest',[id]);},
    async authorizeService(url:string) {
      'background only';
      const result=await call<{origin:string}>('authorizeService',[url]);
      return {origin:result.origin};
    },
    async request(url: string, options?: HostNetworkRequestOptions): Promise<HostNetworkResponse> {
      'background only';
      if (options === undefined) {
        return call<NativeSuccess>('request', [url]).then(asNetworkResponse);
      }
      if (typeof NativeModules === 'undefined' ||
          typeof NativeModules.MiniAppHost?.requestWithOptions !== 'function') {
        return Promise.reject(new HostCapabilityError(
          'unavailable', '当前宿主不支持网络请求选项，请升级 WorkBench Android 宿主后重试。',
        ));
      }
      const {json,...wire}=options;
      // The existing exact-origin and preview bridges validate their own request options.
      if (wire.responseType === 'status' || wire.sessionId?.startsWith('ng:')) {
        requireNativeNetwork();
        if (wire.headers && Object.keys(wire.headers).some(name => /^(?:set-)?cookie2?$/i.test(name.trim()))) {
          throw new HostCapabilityError('invalid_value', 'Cookie 由宿主管理');
        }
        if (!isGroupedSessionId(wire.sessionId)) throw new HostCapabilityError('invalid_value', '无效的域组会话');
      }
      if(json!==undefined){
        if(wire.body!==undefined)return Promise.reject(new Error('请仅指定 json 或 body'));
        wire.body=JSON.stringify(json);
        wire.headers={'Content-Type':'application/json',...wire.headers};
      }
      return call<NativeSuccess>('requestWithOptions', [url, JSON.stringify(wire)])
        .then(wire.responseType === 'status' ? asExchangeStatus : asNetworkResponse);
    },
  },
  images: {
    load(url: string, options: HostImageLoadOptions = {}): Promise<HostImageResource> {
      'background only';
      if (typeof NativeModules === 'undefined' || typeof NativeModules.MiniAppHost?.prepareImage !== 'function') {
        return Promise.reject(new HostCapabilityError('unavailable', '当前宿主不支持原生图片加载，请升级 WorkBench APP 后重试。'));
      }
      return call<NativeSuccess>('prepareImage', [url, JSON.stringify(options)]).then(asImageResource);
    },
    async release(src: string): Promise<void> {
      'background only';
      await call<NativeSuccess>('releaseImage', [src]);
    },
  },
  storage: {
    async get(key: string): Promise<string | null> {
      return readStorageValue(await call<NativeSuccess>('storageGet', [key]));
    },
    async set(key: string, value: string): Promise<void> {
      await call<NativeSuccess>('storageSet', [key, value]);
    },
    async setJSON(key: string, data: JsonValue): Promise<void> {
      let encoded: string;
      try {
        validateJSON(data);
        encoded = JSON.stringify(data);
      } catch {
        throw new HostCapabilityError('invalid_value', '存档只支持有效的 JSON 数据');
      }
      await call<NativeSuccess>('storageSet', [key, encoded]);
    },
    async getJSON(key: string): Promise<JsonValue | undefined> {
      const result = await call<NativeSuccess>('storageGet', [key]);
      if (!('value' in result)) throw new HostCapabilityError('invalid_response', '宿主未返回存储值');
      const raw = readStorageValue(result);
      if (raw === null) return undefined;
      try {
        const data: unknown = JSON.parse(raw);
        validateJSON(data);
        return data;
      } catch {
        throw new HostCapabilityError('invalid_value', '存档中的 JSON 无效');
      }
    },
    async getInfo(): Promise<HostStorageInfo> {
      const { keys, currentSize, limitSize } = await call<NativeSuccess>('storageInfo', []);
      if (!Array.isArray(keys) || !keys.every(key => typeof key === 'string') ||
          typeof currentSize !== 'number' || !Number.isSafeInteger(currentSize) || currentSize < 0 ||
          typeof limitSize !== 'number' || !Number.isSafeInteger(limitSize) || limitSize <= 0 || currentSize > limitSize) {
        throw new HostCapabilityError('invalid_response', '宿主返回了无效的存储信息');
      }
      return { keys, currentSize, limitSize };
    },
    async clear(): Promise<void> {
      await call<NativeSuccess>('storageClear', []);
    },
    async remove(key: string): Promise<boolean> {
      const envelope = await call<NativeSuccess>('storageRemove', [key]);
      return envelope.removed === true;
    },
  },
  permissions: {
    async open(): Promise<HostCapabilityConsent> {
      return asConsent(await call<NativeSuccess>('showPermissions', []));
    },
  },
  bluetooth: {
    async pick(): Promise<HostBluetoothDevice> {
      return asPickedDevice(await call<NativeSuccess>('blePickDevice', []));
    },
    async connect(): Promise<HostBluetoothStatus> {
      return asBluetoothStatus(await call<NativeSuccess>('bleConnect', []));
    },
    async disconnect(): Promise<HostBluetoothStatus> {
      return asBluetoothStatus(await call<NativeSuccess>('bleDisconnect', []));
    },
    async status(): Promise<HostBluetoothStatus> {
      return asBluetoothStatus(await call<NativeSuccess>('bleStatus', []));
    },
  },
  agent: {
    ...contextAgent,
    async setRecentProgress(progress) {
      'background only';
      if (contextAgent.supportsContext() || typeof NativeModules === 'undefined' ||
          typeof NativeModules.MiniAppHost?.recentProgress !== 'function') {
        return contextAgent.setRecentProgress(progress);
      }
      const data = recentProgress(progress);
      const frame = recentProgressFrame(data);
      await call('recentProgress', [frame]);
    },
    async openChat(){await pageCommand('chat');},
    async sendMessage(text,options={}){await pageCommand('send',{text,bullet:!!options.bullet});},
    getState:()=>pageCommand('state'),
    onStateChange:fn=>onCompanion('state',fn),
    onMessage:fn=>onCompanion('message',fn),
    createSession: createGameSession,
    async prepareLiveCoach() {
      const result = await call<{granted:boolean}>('agentSession',['prepareLiveCoach',JSON.stringify({protocolVersion:1})]);
      return result.granted === true;
    },
    startLiveCoach: agentV1.startLiveCoach,
    resumeSession: agentV1.resumeSession,
    sessionHistory: agentV1.sessionHistory,
    publicHistory: agentV1.publicHistory,
    deleteHistory: agentV1.deleteHistory,
    getSupport: agentV1.getSupport,
    act: actGame,
    async authorizeSeat(seat:string) {
      if(!/^[a-zA-Z0-9_-]{1,40}$/.test(seat))throw new Error('无效席位')
      const {handle,limit}=await call<{handle:string;limit:number}>('agentCompanion',['authorizeSeat',seat])
      if(!handle||!Number.isInteger(limit)||limit<1||limit>5)throw new Error('无效操作授权')
      let remaining=limit,closed=false,busy=false
      return {
        seat,
        get remaining(){return closed?0:remaining},
        async choose(input){
          if(closed||busy||!remaining||input.seat!==seat)throw new Error('操作授权不可用')
          const ids=validateActions(input.actions)
          const decision={observation:input.observation+'\n只返回一个合法操作的 id 原文。',actions:input.actions}
          busy=true
          remaining--
          try{
            const {actionId}=await call<{actionId:string}>('agentCompanion',
              ['seatAction',JSON.stringify({handle,decision})])
            if(closed||!ids.has(actionId))throw new Error('过期或非法动作')
            return actionId
          }finally{busy=false}
        },
        async release(){
          if(closed)return
          closed=true
          await call('agentCompanion',['releaseSeat',handle])
        }
      }
    },
    async companion(op: 'start' | 'stop' | 'restore' | 'suspend' | 'status' | 'event' | 'invalidate', event = '') {
      const result = await call<{active:boolean}>('agentCompanion', [op, event]);
      return result.active === true;
    },
    async play(scenario: string): Promise<HostAgentReply> {
      const text = requireAgentScenario(scenario);
      return asAgentReply(await call<NativeSuccess>('agentPlay', [text]));
    },
  },
};

/**
 * Promise-based native capability SDK. Browser preview and any context without the Android
 * module return promises that reject with HostCapabilityError code "unavailable"; they never
 * pretend a native capability succeeded. Call from an event handler or useEffect only.
 */
export function getHostCapabilitySDK(): HostCapabilitySDK {
  'background only';
  return capabilitySDK;
}

/**
 * Legacy capability boundary retained for existing projects. The Android host no longer
 * provides media/device/vr methods, so this returns undefined unless a module implementing
 * that old shape is actually registered. Prefer getHostCapabilitySDK().
 */
export function getHostSDK(): HostSDK | undefined {
  'background only';
  if (typeof NativeModules === 'undefined') return undefined;
  const module = NativeModules.MiniAppHost;
  if (module === undefined) return undefined;
  return module.media !== undefined || module.device !== undefined || module.vr !== undefined
    ? module
    : undefined;
}

// Game Agent SDK v1. Only explicitly projected views can enter the replay.
export type GameAction = {id:string;label:string}
export type SeatGrant = {
  readonly seat:string
  readonly remaining:number
  choose(input:GameDecision & {seat:string}):Promise<string>
  release():Promise<void>
}
export type GameDecision = {observation:string;actions:GameAction[]}
export type GameDescriptor<O> = {
  name:string; version:string; rules:string; fields:Record<keyof O,string>; strategy:string
}
export function describeGame<O>(d:GameDescriptor<O>,state:O) {
  return [d.name+' '+d.version,d.rules,d.strategy,'字段 '+JSON.stringify(d.fields),
    '当前观察 '+JSON.stringify(state)].join('\n')
}
function validateActions(actions:GameAction[]){
  const ids=new Set(actions.map(a=>a.id))
  if(!actions.length||actions.length>12||actions.length!==ids.size||
    actions.some(a=>!/^[a-zA-Z0-9_-]{1,40}$/.test(a.id)||!a.label.trim()||a.label.length>50))
    throw new Error('非法候选集')
  return ids
}
export type GameRules<S,O,V>={
  descriptor: GameDescriptor<O>
  reset(seed:number):S
  observe(state:S,seat:string):O
  publicView(state:S):V
  status(state:S):{actors:string[];finished:boolean}
  legalActions(state:S,seat:string):GameAction[]
  step(state:S,choices:Readonly<Record<string,string>>):{state:S;events:string[]}
}
type Proposal={revision:number;choices:Readonly<Record<string,string>>}
export class GameSession<S,O,V>{
  private state:S
  private pending?:Proposal
  private revision=0
  private frames:{revision:number;view:V;events:string[]}[]=[]
  constructor(readonly rules:GameRules<S,O,V>,readonly seed:number){
    this.state=rules.reset(seed)
    this.record([])
  }
  get version(){return this.revision}
  status(){return this.rules.status(this.state)}
  observe(seat:string){
    if(!this.status().actors.includes(seat))throw new Error('非行动席')
    return this.rules.observe(this.state,seat)
  }
  publicView(){return this.rules.publicView(this.state)}
  legalActions(seat:string){
    if(!this.status().actors.includes(seat))return []
    const actions=this.rules.legalActions(this.state,seat)
    validateActions(actions)
    return actions
  }
  collect(expectedRevision:number,choices:Record<string,string>){
    const {actors,finished}=this.status()
    if(this.pending||finished||!actors.length||expectedRevision!==this.revision||
       actors.length!==new Set(actors).size||actors.length!==Object.keys(choices).length||
       actors.some(seat=>!Object.prototype.hasOwnProperty.call(choices,seat)||
         !this.legalActions(seat).some(a=>a.id===choices[seat])))throw new Error('动作过期或不合法')
    this.pending=Object.freeze({revision:this.revision,choices:Object.freeze({...choices})})
    return this.pending
  }
  commit(proposal:Proposal){
    if(!this.pending||proposal!==this.pending||proposal.revision!==this.revision)throw new Error('无效提案')
    this.pending=undefined
    const result=this.rules.step(this.state,proposal.choices)
    this.state=result.state
    this.revision++
    this.record(result.events)
    return result.events
  }
  private record(events:string[]){
    this.frames.push({revision:this.revision,view:this.publicView(),events:[...events]})
    if(this.frames.length>240)this.frames.shift()
  }
  replay(){return this.frames.slice()}
}

// Keep just one fresh event while the native role is busy. Higher priority wins.
/** Android synthesizes fixed game scores and cues locally, without external media. */
export function gameSound(cue:string){
  'background only';
  if(typeof NativeModules!=='undefined')NativeModules.MiniAppHost?.gameSound?.(cue)
}
export type Feedback={name:string;prompt:string;priority:number;ttl:number}
export class FeedbackQueue{
  private pending?:Feedback & {expires:number}
  private next=0
  private lastPriority=0
  private validUntil=0
  reset(){this.pending=undefined;this.validUntil=0}
  offer(event:Feedback,now:number){
    if(usesContextEvents()){this.reset();return false}
    const supersedes=this.validUntil>now&&event.priority>this.lastPriority
    if(supersedes)this.validUntil=0
    if(!this.pending||this.pending.expires<=now||event.priority>=this.pending.priority)
      this.pending={...event,expires:now+event.ttl}
    return supersedes
  }
  take(now:number){
    if(usesContextEvents()){this.reset();return}
    const event=this.pending
    if(!event||now<this.next)return
    this.pending=undefined
    const ttlMs=event.expires-now
    if(ttlMs<4000)return
    const packet=JSON.stringify({protocol:'game.feedback.v1',ttlMs,prompt:event.prompt})
    if(packet.length>1800)throw new Error('陪玩事件过长')
    this.next=now+8200
    this.lastPriority=event.priority
    this.validUntil=event.expires
    return packet
  }
}

// One roster per local match. Remote games must enforce ownership on their server.
export type AgentTurn<O> = {
  seat: string
  revision: number
  observation: O
  actions: readonly GameAction[]
  cancelled: () => boolean
}
export type SeatPolicy<O> = (input:AgentTurn<O>) => string | Promise<string>
type SeatBinding<O> =
  | {kind:'human'}
  | {kind:'bot'|'delegated'; decide:SeatPolicy<O>}

export class GameRoster<S,O,V> {
  private readonly seats = new Map<string,SeatBinding<O>>()
  private readonly ids:Set<string>
  private active?:{cancel:()=>void}
  constructor(private readonly session:GameSession<S,O,V>, ids:readonly string[]){
    this.ids=new Set(ids)
    if(!ids.length||this.ids.size!==ids.length||ids.some(id=>!id.trim()))
      throw new Error('席位配置无效')
  }
  controller(id:string){
    if(!this.ids.has(id))throw new Error('未知席位')
    return this.seats.get(id)?.kind??'empty'
  }
  private change(id:string,from:ReturnType<GameRoster<S,O,V>['controller']>,next?:SeatBinding<O>){
    if(this.controller(id)!==from)throw new Error('席位控制权已变化')
    this.cancel()
    if(next)this.seats.set(id,next)
    else this.seats.delete(id)
  }
  join(id:string){this.change(id,'empty',{kind:'human'})}
  fill(id:string,decide:SeatPolicy<O>){this.change(id,'empty',{kind:'bot',decide})}
  delegate(id:string,decide:SeatPolicy<O>){this.change(id,'human',{kind:'delegated',decide})}
  reclaim(id:string){this.change(id,'delegated',{kind:'human'})}
  replaceBot(id:string){this.change(id,'bot',{kind:'human'})}
  leave(id:string){
    const from=this.controller(id)
    if(from==='empty')throw new Error('席位为空')
    this.change(id,from)
  }
  cancel(){
    const round=this.active
    this.active=undefined
    round?.cancel()
  }

  // Human inputs are fixed before inference. A policy sees only its own observation.
  async turn(revision:number,human:Readonly<Record<string,string>>={}){
    const {actors,finished}=this.session.status()
    if(this.active||finished||revision!==this.session.version||!actors.length||
       new Set(actors).size!==actors.length)throw new Error('回合已变化或正在结算')
    const choices:Record<string,string>=Object.create(null)
    const agents:{seat:string;decide:SeatPolicy<O>}[]=[]
    for(const seat of actors){
      const binding=this.seats.get(seat)
      if(!binding)throw new Error('缺少控制者')
      if(binding.kind==='human'){
        if(!Object.prototype.hasOwnProperty.call(human,seat)||
           !this.session.legalActions(seat).some(a=>a.id===human[seat]))throw new Error('缺少合法的真人选择')
        choices[seat]=human[seat]
      }else agents.push({seat,decide:binding.decide})
    }
    if(Object.keys(choices).length!==Object.keys(human).length)throw new Error('越权选择')
    let interrupt!:()=>void
    const interrupted=new Promise<never>((_,reject)=>{
      interrupt=()=>reject(new Error('回合已取消'))
    })
    const round={cancel:interrupt}
    this.active=round
    const cancelled=()=>this.active!==round||this.session.version!==revision
    try{
      // Sequential calls also support a native chooser that permits one prompt at a time.
      for(const {seat,decide} of agents){
        if(cancelled())throw new Error('回合已取消')
        const actions=this.session.legalActions(seat).map(a=>({...a}))
        const input={seat,revision,actions,observation:this.session.observe(seat),cancelled}
        const decision=Promise.resolve().then(()=>{
          if(cancelled())throw new Error('回合已取消')
          return decide(input)
        })
        const id=await Promise.race([decision,interrupted])
        if(cancelled()||!this.session.legalActions(seat).some(a=>a.id===id))
          throw new Error('动作过期或不合法')
        choices[seat]=id
      }
      if(cancelled())throw new Error('回合已取消')
      return this.session.commit(this.session.collect(revision,choices))
    }finally{
      if(this.active===round)this.active=undefined
    }
  }
}
