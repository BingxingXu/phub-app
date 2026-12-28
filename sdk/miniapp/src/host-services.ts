// Async MiniService SDK for the miniapp background thread.
//
// The source uses TypeScript class fields and numeric separators; the bundler
// (SWC) downlevels them for Lynx's background runtime. The runtime surface still
// avoids DOM/Node globals, runtime imports of the shared validators,
// AbortController, and top-level await. Types come from the local type-only
// mirror so validators never enter the app bundle.
//
// The native side is a JSON-string callback bridge. Requests are built field by
// field; an AbortSignal is never serialized. A late native callback after a
// timeout/cancel is ignored because each Promise settles at most once.

import type {
  HostServiceSDK,
  ServiceAbortSignal,
  ServiceError,
  ServiceErrorCode,
  ServiceEvent,
  ServiceHandle,
  SessionOpenOptions,
  SessionServiceHandle,
  ServiceInstallation,
  ServiceInstallationStatus,
  ServiceInstallationStatusValue,
  ServiceOutcome,
  ServiceSubscription,
} from './miniservice-contract';

type NativeCallback = (json: string) => void;

/** Raw callback bridge. Methods are optional so an older host fails as `unavailable`. */
export type HostServiceNativeBridge = {
  servicesGetInstallation?(requestJson: string, callback: NativeCallback): void;
  servicesRequestInstall?(requestJson: string, callback: NativeCallback): void;
  servicesOpenSession?(requestJson: string, callback: NativeCallback): void;
  servicesOpen?(requestJson: string, callback: NativeCallback): void;
  servicesInvoke?(requestJson: string, callback: NativeCallback): void;
  servicesSubscribe?(requestJson: string, callback: NativeCallback): void;
  servicesUnsubscribe?(requestJson: string, callback: NativeCallback): void;
  servicesCancel?(requestJson: string, callback: NativeCallback): void;
  servicesAcquireControl?(requestJson: string, callback: NativeCallback): void;
  servicesReleaseControl?(requestJson: string, callback: NativeCallback): void;
  servicesClose?(requestJson: string, callback: NativeCallback): void;
};

type NativeModuleMap = {
  MiniAppService?: HostServiceNativeBridge;
  MiniAppHost?: HostServiceNativeBridge;
};

type NativeMethodName = keyof HostServiceNativeBridge;

type BridgeMethod = {
  owner: object;
  fn: (...args: unknown[]) => void;
};

const MAX_MESSAGE_BYTES = 64 * 1024;
const DEFAULT_TIMEOUT_MS = 10_000;
const MAX_TIMEOUT_MS = 30_000;
const OPEN_TIMEOUT_MS = 30_000;
const CONTROL_TIMEOUT_MS = 15_000;
const CLOSE_TIMEOUT_MS = 10_000;
// The install panel is user-driven; do not treat the normal 30 s RPC budget as
// failure. After this budget, call getInstallation instead of assuming failure.
const INSTALL_TIMEOUT_MS = 10 * 60 * 1000;

const UNAVAILABLE_MESSAGE =
  '宿主服务能力不可用：请在 Workbench Android 宿主中打开该小程序，并确认已升级到支持 MiniService 的版本。';

const INSTALLATION_STATUSES: readonly ServiceInstallationStatusValue[] = [
  'absent',
  'downloading',
  'verifying',
  'installed',
  'failed',
];

export class HostServiceError extends Error implements ServiceError {
  readonly code: ServiceErrorCode;
  readonly retryable: boolean;
  readonly requestId?: string;
  readonly outcome?: ServiceOutcome;

  constructor(
    code: ServiceErrorCode,
    message: string,
    details?: { retryable?: boolean; requestId?: string; outcome?: ServiceOutcome },
  ) {
    super(message);
    this.name = 'HostServiceError';
    this.code = code;
    this.retryable = details !== undefined && details.retryable === true;
    if (details !== undefined && typeof details.requestId === 'string') {
      this.requestId = details.requestId;
    }
    if (details !== undefined && details.outcome !== undefined) {
      this.outcome = details.outcome;
    }
    Object.setPrototypeOf(this, HostServiceError.prototype);
  }
}

function unavailable(message?: string): HostServiceError {
  return new HostServiceError(
    'unavailable',
    message === undefined ? UNAVAILABLE_MESSAGE : message,
    { outcome: 'not_sent' },
  );
}

function invalidResponse(message: string): HostServiceError {
  return new HostServiceError('invalid_response', message);
}

function invalidParams(message: string): HostServiceError {
  return new HostServiceError('invalid_params', message);
}

function sessionClosed(): HostServiceError {
  return new HostServiceError('session_closed', '服务会话已关闭', { retryable: false });
}

function asHostServiceError(error: unknown): HostServiceError {
  if (error instanceof HostServiceError) return error;
  if (error instanceof Error) {
    return new HostServiceError('unavailable', error.message, { outcome: 'not_sent' });
  }
  return new HostServiceError('unavailable', UNAVAILABLE_MESSAGE, { outcome: 'not_sent' });
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function nativeModules(): NativeModuleMap | undefined {
  if (typeof NativeModules === 'undefined') return undefined;
  return NativeModules as unknown as NativeModuleMap;
}

function resolveBridge(method: NativeMethodName): BridgeMethod | null {
  const modules = nativeModules();
  if (modules === undefined) return null;
  const candidates: Array<object | undefined> = [modules.MiniAppService, modules.MiniAppHost];
  for (let i = 0; i < candidates.length; i += 1) {
    const owner = candidates[i];
    if (owner === undefined || owner === null) continue;
    const fn = (owner as Record<string, unknown>)[method];
    if (typeof fn === 'function') {
      return { owner, fn: fn as (...args: unknown[]) => void };
    }
  }
  return null;
}

// ---------------------------------------------------------------------------
// JSON request validation. Deliberately local and small: importing the shared
// validators would put the schema engine in every miniapp bundle.
// ---------------------------------------------------------------------------

function utf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4;
        i += 1;
      } else {
        bytes += 3;
      }
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      bytes += 3;
    } else if (code <= 0x7f) {
      bytes += 1;
    } else if (code <= 0x7ff) {
      bytes += 2;
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

function assertJsonValue(value: unknown, path: string, seen: WeakSet<object>): void {
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return;
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) throw invalidParams(path + ' contains a non-finite number');
    return;
  }
  if (typeof value === 'undefined') throw invalidParams(path + ' is undefined');
  if (typeof value === 'function') throw invalidParams(path + ' is a function');
  if (typeof value === 'symbol') throw invalidParams(path + ' is a symbol');
  if (typeof value === 'bigint') throw invalidParams(path + ' is a bigint');

  const object = value as object;
  if (seen.has(object)) throw invalidParams(path + ' contains a circular reference');
  seen.add(object);

  if (Array.isArray(value)) {
    for (let i = 0; i < value.length; i += 1) {
      assertJsonValue(value[i], path + '[' + i + ']', seen);
    }
  } else {
    const prototype = Object.getPrototypeOf(object);
    if (prototype !== Object.prototype && prototype !== null) {
      throw invalidParams(path + ' is a class instance');
    }
    const record = object as Record<string, unknown>;
    const keys = Object.keys(record);
    for (let i = 0; i < keys.length; i += 1) {
      assertJsonValue(record[keys[i]], path + '.' + keys[i], seen);
    }
  }
  seen.delete(object);
}

function serializeRequest(request: Record<string, unknown>): string {
  assertJsonValue(request, 'request', new WeakSet<object>());
  const json = JSON.stringify(request);
  if (typeof json !== 'string') throw invalidParams('request is not JSON serializable');
  const bytes = utf8Length(json);
  if (bytes > MAX_MESSAGE_BYTES) {
    throw invalidParams('request is ' + bytes + ' bytes, exceeds ' + MAX_MESSAGE_BYTES);
  }
  return json;
}

// ---------------------------------------------------------------------------
// IDs. Math.random is available on both Lynx runtimes; request ids are only
// correlation tokens, never authorization.
// ---------------------------------------------------------------------------

let requestSequence = 0;

function randomHex(length: number): string {
  let text = '';
  while (text.length < length) {
    text += Math.floor(Math.random() * 0x100000000)
      .toString(16)
      .slice(0, length - text.length);
    while (text.length < length) text += '0';
  }
  return text;
}

function nextRequestId(): string {
  requestSequence += 1;
  const tail = ('00000000' + requestSequence.toString(16)).slice(-8);
  return (
    randomHex(8) +
    '-' +
    randomHex(4) +
    '-4' +
    randomHex(3) +
    '-8' +
    randomHex(3) +
    '-' +
    randomHex(4) +
    tail
  );
}

// ---------------------------------------------------------------------------
// Envelope parsing.
// ---------------------------------------------------------------------------

function readOutcome(value: unknown): ServiceOutcome | undefined {
  return value === 'not_sent' || value === 'confirmed' || value === 'unknown' ? value : undefined;
}

function parseEnvelope(
  raw: unknown,
  expectedRequestId?: string,
  expectedSessionId?: string,
): Record<string, unknown> {
  if (typeof raw === 'string' && utf8Length(raw) > MAX_MESSAGE_BYTES) {
    throw invalidResponse('宿主响应超过 64 KiB');
  }
  let parsed: unknown = raw;
  if (typeof raw === 'string') {
    try {
      parsed = JSON.parse(raw) as unknown;
    } catch (_error) {
      throw invalidResponse('宿主返回了无法解析的服务响应');
    }
  }
  if (!isRecord(parsed)) throw invalidResponse('宿主返回了无效的服务响应');
  if (parsed.ok !== true && parsed.ok !== false) {
    throw invalidResponse('宿主返回了无效的服务响应');
  }
  if (
    typeof parsed.requestId === 'string' &&
    expectedRequestId !== undefined &&
    parsed.requestId !== expectedRequestId
  ) {
    throw invalidResponse('宿主响应 requestId 不匹配');
  }
  if (
    expectedSessionId !== undefined &&
    typeof parsed.sessionId === 'string' &&
    parsed.sessionId !== expectedSessionId
  ) {
    throw invalidResponse('宿主响应 sessionId 不匹配');
  }
  if (parsed.ok === true) return parsed;

  const error = parsed.error;
  if (!isRecord(error) || typeof error.code !== 'string') {
    throw invalidResponse('宿主返回了无效的服务错误');
  }
  if (
    typeof error.requestId === 'string' &&
    expectedRequestId !== undefined &&
    error.requestId !== expectedRequestId
  ) {
    throw invalidResponse('宿主错误 requestId 不匹配');
  }
  throw new HostServiceError(
    error.code as ServiceErrorCode,
    typeof error.message === 'string' ? error.message : '服务调用失败',
    {
      retryable: error.retryable === true,
      requestId: typeof error.requestId === 'string' ? error.requestId : undefined,
      outcome: readOutcome(error.outcome),
    },
  );
}


// The host sends one canonical envelope: `{requestId, sessionId, ok, result}`. Older
// fixtures put the payload at the top level; accept both without changing validation.
function resultBody(envelope: Record<string, unknown>): Record<string, unknown> {
  const result = envelope.result;
  return isRecord(result) ? result : envelope;
}

// ---------------------------------------------------------------------------
// Abort support. A native AbortSignal is accepted structurally; when the
// runtime has none, `createServiceAbortController` supplies the same shape.
// ---------------------------------------------------------------------------

export type ServiceAbortController = {
  readonly signal: ServiceAbortSignal;
  abort(): void;
};

export function createServiceAbortController(): ServiceAbortController {
  let aborted = false;
  let listeners: Array<() => void> = [];
  const signal: ServiceAbortSignal = {
    get aborted(): boolean {
      return aborted;
    },
    addEventListener(type: 'abort', listener: () => void): void {
      if (type !== 'abort' || typeof listener !== 'function') return;
      if (listeners.indexOf(listener) < 0) listeners.push(listener);
    },
    removeEventListener(type: 'abort', listener: () => void): void {
      if (type !== 'abort') return;
      const index = listeners.indexOf(listener);
      if (index >= 0) listeners.splice(index, 1);
    },
  };
  return {
    signal,
    abort(): void {
      if (aborted) return;
      aborted = true;
      const pending = listeners;
      listeners = [];
      for (let i = 0; i < pending.length; i += 1) {
        try {
          pending[i]();
        } catch (_error) {
          // A listener cannot prevent the remaining abort notifications.
        }
      }
    },
  };
}

type PendingCall = {
  cancel(error: HostServiceError): void;
};

type CallOptions = {
  requestId: string;
  sessionId: string;
  timeoutMs: number;
  signal?: ServiceAbortSignal;
  pending?: PendingCall[];
  lateOpen?: (reply: Record<string, unknown>) => void;
};

function cancelNative(requestId: string, sessionId: string): void {
  const bridge = resolveBridge('servicesCancel');
  if (bridge === null) return;
  try {
    const request = serializeRequest({
      protocolVersion: 1,
      requestId: nextRequestId(),
      sessionId,
      operation: 'cancel',
      targetRequestId: requestId,
    });
    bridge.fn.call(bridge.owner, request, function noop(): void {
      // Cancellation is best effort; the original call is already settled.
    });
  } catch (_error) {
    // The original call still settles locally.
  }
}

function bridgeCall(
  method: NativeMethodName,
  request: Record<string, unknown>,
  options: CallOptions,
): Promise<Record<string, unknown>> {
  'background only';
  return new Promise<Record<string, unknown>>((resolve, reject) => {
    const bridge = resolveBridge(method);
    if (bridge === null) {
      reject(unavailable());
      return;
    }

    let settled = false;
    let timedOut = false;
    let sent = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let abortListener: (() => void) | undefined;
    const signal = options.signal;

    const pendingEntry: PendingCall = {
      cancel(error: HostServiceError): void {
        settleError(error);
      },
    };
    if (options.pending !== undefined) options.pending.push(pendingEntry);

    function removePending(): void {
      if (options.pending === undefined) return;
      const index = options.pending.indexOf(pendingEntry);
      if (index >= 0) options.pending.splice(index, 1);
    }

    function cleanup(): void {
      if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
      }
      if (
        signal !== undefined &&
        abortListener !== undefined &&
        typeof signal.removeEventListener === 'function'
      ) {
        signal.removeEventListener('abort', abortListener);
      }
      removePending();
    }

    function settleError(error: HostServiceError): void {
      if (settled) return;
      settled = true;
      cleanup();
      reject(error);
    }

    function settleValue(value: Record<string, unknown>): void {
      if (settled) return;
      settled = true;
      cleanup();
      resolve(value);
    }

    function onResult(raw: unknown): void {
      if (settled) {
        // A success may already be crossing the bridge when native cancellation arrives.
        if (timedOut && options.lateOpen) {
          try {
            const reply = parseEnvelope(raw, options.requestId);
            if (reply.requestId !== options.requestId) return;
            options.lateOpen(reply);
            timedOut = false;
          } catch (_error) {
            // Never close an unverified session.
          }
        }
        return;
      }
      try {
        settleValue(
          parseEnvelope(
            raw,
            options.requestId,
            options.sessionId.length > 0 ? options.sessionId : undefined,
          ),
        );
      } catch (error) {
        settleError(asHostServiceError(error));
      }
    }

    if (signal !== undefined) {
      if (signal.aborted) {
        settleError(
          new HostServiceError('cancelled', '服务调用已取消', {
            requestId: options.requestId,
            outcome: 'not_sent',
          }),
        );
        return;
      }
      if (typeof signal.addEventListener === 'function') {
        abortListener = function onAbort(): void {
          if (settled) return;
          const wasSent = sent;
          settleError(
            new HostServiceError('cancelled', '服务调用已取消', {
              requestId: options.requestId,
              outcome: wasSent ? 'unknown' : 'not_sent',
            }),
          );
          if (wasSent) cancelNative(options.requestId, options.sessionId);
        };
        signal.addEventListener('abort', abortListener);
      }
    }

    let json: string;
    try {
      json = serializeRequest(request);
    } catch (error) {
      settleError(asHostServiceError(error));
      return;
    }

    timer = setTimeout(function onTimeout(): void {
      if (settled) return;
      timedOut = sent;
      const wasSent = sent;
      settleError(
        new HostServiceError('timeout', '服务调用超时', {
          requestId: options.requestId,
          retryable: true,
          outcome: wasSent ? 'unknown' : 'not_sent',
        }),
      );
      if (wasSent) cancelNative(options.requestId, options.sessionId);
    }, options.timeoutMs);

    try {
      sent = true;
      bridge.fn.call(bridge.owner, json, onResult);
    } catch (error) {
      sent = false;
      settleError(
        new HostServiceError('unavailable', '无法调用宿主服务桥', {
          requestId: options.requestId,
          outcome: 'not_sent',
        }),
      );
    }
  });
}

function normalizeTimeout(value: unknown, fallback: number): number {
  if (value === undefined) return fallback;
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) {
    throw invalidParams('timeoutMs must be a positive finite number');
  }
  const timeout = Math.floor(value);
  return timeout > MAX_TIMEOUT_MS ? MAX_TIMEOUT_MS : timeout;
}

function readString(record: Record<string, unknown>, key: string, label: string): string {
  const value = record[key];
  if (typeof value !== 'string' || value.length === 0) {
    throw invalidResponse(label + ' 缺少 ' + key);
  }
  return value;
}

function readApiVersion(record: Record<string, unknown>, label: string): number {
  const value = record.apiVersion;
  if (typeof value !== 'number' || !Number.isInteger(value) || value < 1) {
    throw invalidResponse(label + ' 的 apiVersion 无效');
  }
  return value;
}

function dependencyOptions(options: unknown): {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
} {
  if (!isRecord(options)) throw invalidParams('服务依赖参数必须是对象');
  const serviceId = options.serviceId;
  const versionRange = options.versionRange;
  const apiVersion = options.apiVersion;
  if (typeof serviceId !== 'string' || serviceId.length === 0) {
    throw invalidParams('serviceId 必须是非空字符串');
  }
  if (typeof versionRange !== 'string' || versionRange.length === 0) {
    throw invalidParams('versionRange 必须是非空字符串');
  }
  if (typeof apiVersion !== 'number' || !Number.isInteger(apiVersion) || apiVersion < 1) {
    throw invalidParams('apiVersion 必须是正整数');
  }
  return { serviceId, versionRange, apiVersion };
}

function asInstallationStatus(
  envelope: Record<string, unknown>,
  serviceId: string,
): ServiceInstallationStatus {
  const status = envelope.status;
  if (
    typeof status !== 'string' ||
    INSTALLATION_STATUSES.indexOf(status as ServiceInstallationStatusValue) < 0
  ) {
    throw invalidResponse('宿主返回了无效的安装状态');
  }
  const versions = envelope.installedVersions;
  if (!Array.isArray(versions) || versions.some((item) => typeof item !== 'string')) {
    throw invalidResponse('宿主返回了无效的已安装版本');
  }
  const compatible = envelope.compatibleVersion;
  if (compatible !== null && typeof compatible !== 'string') {
    throw invalidResponse('宿主返回了无效的兼容版本');
  }
  const result: ServiceInstallationStatus = {
    serviceId: typeof envelope.serviceId === 'string' ? envelope.serviceId : serviceId,
    status: status as ServiceInstallationStatusValue,
    installedVersions: versions as string[],
    compatibleVersion: compatible as string | null,
  };
  if (typeof envelope.reason === 'string' && envelope.reason.length > 0) {
    result.reason = envelope.reason;
  }
  return result;
}

function asInstallation(
  envelope: Record<string, unknown>,
  serviceId: string,
): ServiceInstallation {
  return {
    installationId: readString(envelope, 'installationId', '安装结果'),
    serviceId: typeof envelope.serviceId === 'string' ? envelope.serviceId : serviceId,
    releaseId: readString(envelope, 'releaseId', '安装结果'),
    version: readString(envelope, 'version', '安装结果'),
    apiVersion: readApiVersion(envelope, '安装结果'),
  };
}

// ---------------------------------------------------------------------------
// Event channel.
// ---------------------------------------------------------------------------

type EventEmitterLike = {
  addListener(eventName: string, listener: (...args: unknown[]) => void): void;
  removeListener?(eventName: string, listener: (...args: unknown[]) => void): void;
};

type ActiveSubscription = {
  subscriptionId: string;
  sessionId: string;
  instanceId: string;
  event: string;
  listener: (event: ServiceEvent<unknown>) => void;
  lastSeq: number;
  active: boolean;
  record: SubscriptionRecord;
};

const activeSubscriptions: Record<string, ActiveSubscription> = Object.create(null);
// Listeners registered before the native subscribe ACK. An event may race the ACK;
// matching pending listeners receive it instead of losing the event.
const pendingSubscriptions: SubscriptionRecord[] = [];
// Removed ids are remembered briefly so a late event for an off'd subscription is
// dropped instead of being routed to a new pending listener with the same scope.
const retiredSubscriptions: Record<string, true> = Object.create(null);
const retiredOrder: string[] = [];
let channelEmitter: EventEmitterLike | null = null;
let channelListener: ((...args: unknown[]) => void) | null = null;

function retireSubscriptionId(subscriptionId: string): void {
  if (subscriptionId.length === 0 || retiredSubscriptions[subscriptionId] === true) return;
  retiredSubscriptions[subscriptionId] = true;
  retiredOrder.push(subscriptionId);
  if (retiredOrder.length > 256) {
    const oldest = retiredOrder.shift();
    if (oldest !== undefined) delete retiredSubscriptions[oldest];
  }
}

function currentEmitter(): EventEmitterLike | null {
  if (typeof lynx === 'undefined' || typeof lynx.getJSModule !== 'function') return null;
  try {
    const emitter = lynx.getJSModule('GlobalEventEmitter') as EventEmitterLike | undefined;
    if (emitter === undefined || emitter === null || typeof emitter.addListener !== 'function') {
      return null;
    }
    return emitter;
  } catch (_error) {
    return null;
  }
}

function unwrapEventArg(args: unknown[]): unknown {
  let value: unknown = args.length === 1 ? args[0] : args;
  if (Array.isArray(value) && value.length === 1) value = value[0];
  if (typeof value === 'string') {
    try {
      return JSON.parse(value) as unknown;
    } catch (_error) {
      return null;
    }
  }
  return value;
}

function reportListenerError(error: unknown): void {
  try {
    if (typeof console !== 'undefined' && typeof console.error === 'function') {
      console.error('hostServiceEvent listener failed', error);
    }
  } catch (_ignored) {
    // Logging must never break event delivery.
  }
}

function deliverNormalEvent(
  listener: (event: ServiceEvent<unknown>) => void,
  instanceId: string,
  subscriptionId: string,
  name: string,
  seq: number,
  raw: Record<string, unknown>,
): void {
  const event: ServiceEvent<unknown> = {
    instanceId,
    subscriptionId,
    seq,
    name,
    emittedAt: typeof raw.emittedAt === 'string' ? raw.emittedAt : '',
    data: raw.data,
  };
  try {
    listener(event);
  } catch (error) {
    reportListenerError(error);
  }
}

function deliverControlEvent(
  target: ActiveSubscription | SubscriptionRecord,
  name: 'resyncRequired' | 'sessionTerminated',
  reason: string,
  snapshot: unknown,
  retire: boolean,
  eventSubscriptionId?: string,
): void {
  const subscriptionId =
    eventSubscriptionId !== undefined ? eventSubscriptionId : target.subscriptionId;
  const event: ServiceEvent<unknown> = {
    instanceId: target.instanceId,
    subscriptionId,
    seq: target.lastSeq >= 0 ? target.lastSeq : 0,
    name,
    emittedAt: '',
    data: snapshot === undefined ? { reason } : { reason, snapshot },
  };
  target.active = false;
  if ('record' in target) target.record.active = false;
  if (retire && subscriptionId.length > 0) {
    delete activeSubscriptions[subscriptionId];
    retireSubscriptionId(subscriptionId);
  }
  try {
    target.listener(event);
  } catch (error) {
    reportListenerError(error);
  }
}

function isTerminationEvent(raw: Record<string, unknown>): boolean {
  return (
    raw.terminal === true ||
    raw.terminated === true ||
    raw.kind === 'terminated' ||
    raw.name === 'sessionTerminated'
  );
}

function isResyncEvent(raw: Record<string, unknown>): boolean {
  return (
    raw.resync === true ||
    raw.resyncRequired === true ||
    raw.overflow === true ||
    raw.kind === 'resync'
  );
}

function controlReason(raw: Record<string, unknown>, fallback: string): string {
  return typeof raw.reason === 'string' && raw.reason.length > 0 ? raw.reason : fallback;
}

function controlSnapshot(raw: Record<string, unknown>): unknown {
  return raw.snapshot !== undefined ? raw.snapshot : raw.latest;
}

function dispatchEvent(raw: unknown): void {
  if (!isRecord(raw)) return;
  const subscriptionId = raw.subscriptionId;
  const sessionId = raw.sessionId;
  const instanceId = raw.instanceId;
  const name = raw.name;
  const seq = raw.seq;
  if (
    typeof subscriptionId !== 'string' ||
    typeof sessionId !== 'string' ||
    typeof instanceId !== 'string' ||
    typeof name !== 'string' ||
    typeof seq !== 'number' ||
    !Number.isInteger(seq) ||
    seq < 0
  ) {
    return;
  }

  const active = activeSubscriptions[subscriptionId];
  if (active !== undefined) {
    if (!active.active) return;
    if (active.sessionId !== sessionId) {
      deliverControlEvent(active, 'sessionTerminated', 'session_mismatch', undefined, true);
      return;
    }
    if (active.instanceId !== instanceId) {
      deliverControlEvent(active, 'sessionTerminated', 'instance_changed', undefined, true);
      return;
    }
    if (isTerminationEvent(raw)) {
      deliverControlEvent(
        active,
        'sessionTerminated',
        controlReason(raw, 'terminated'),
        undefined,
        true,
      );
      return;
    }
    if (isResyncEvent(raw)) {
      deliverControlEvent(
        active,
        'resyncRequired',
        controlReason(raw, 'resync'),
        controlSnapshot(raw),
        true,
      );
      return;
    }
    if (active.event !== name) return;
    if (seq < active.lastSeq) {
      deliverControlEvent(active, 'resyncRequired', 'out_of_order', controlSnapshot(raw), true);
      return;
    }
    if (seq === active.lastSeq) return;
    active.lastSeq = seq;
    deliverNormalEvent(active.listener, active.instanceId, active.subscriptionId, name, seq, raw);
    return;
  }

  // Never route a late event for an already removed subscription into a new pending one.
  if (retiredSubscriptions[subscriptionId] === true) return;

  // The ACK may not have run yet. Deliver the gap event to every locally pending
  // subscription whose session/instance/event scope matches; never to another id.
  for (let i = 0; i < pendingSubscriptions.length; i += 1) {
    const pending = pendingSubscriptions[i];
    if (!pending.active) continue;
    if (pending.sessionId !== sessionId || pending.instanceId !== instanceId) continue;
    if (pending.event !== name) continue;
    if (isTerminationEvent(raw)) {
      deliverControlEvent(
        pending,
        'sessionTerminated',
        controlReason(raw, 'terminated'),
        undefined,
        false,
        subscriptionId,
      );
      continue;
    }
    if (isResyncEvent(raw)) {
      deliverControlEvent(
        pending,
        'resyncRequired',
        controlReason(raw, 'resync'),
        controlSnapshot(raw),
        false,
        subscriptionId,
      );
      continue;
    }
    if (seq < pending.lastSeq) {
      deliverControlEvent(
        pending,
        'resyncRequired',
        'out_of_order',
        controlSnapshot(raw),
        false,
        subscriptionId,
      );
      continue;
    }
    if (seq === pending.lastSeq) continue;
    pending.lastSeq = seq;
    deliverNormalEvent(pending.listener, pending.instanceId, subscriptionId, name, seq, raw);
  }
}

function ensureEventChannel(): boolean {
  const emitter = currentEmitter();
  if (emitter === null) return false;
  if (channelEmitter === emitter && channelListener !== null) return true;
  if (channelEmitter !== null && channelListener !== null && typeof channelEmitter.removeListener === 'function') {
    try {
      channelEmitter.removeListener('hostServiceEvent', channelListener);
    } catch (_error) {
      // Replacing the emitter is still safe.
    }
  }
  channelEmitter = emitter;
  channelListener = function onHostServiceEvent(...args: unknown[]): void {
    dispatchEvent(unwrapEventArg(args));
  };
  emitter.addListener('hostServiceEvent', channelListener);
  return true;
}

function readSnapshotEvent(
  raw: unknown,
  fallback: { subscriptionId: string; sessionId: string; instanceId: string; event: string },
): { event: ServiceEvent<unknown>; cursor: number } | null {
  if (!isRecord(raw)) return null;
  const seq = raw.seq;
  if (typeof seq !== 'number' || !Number.isInteger(seq) || seq < 0) return null;
  const event: ServiceEvent<unknown> = {
    instanceId: typeof raw.instanceId === 'string' ? raw.instanceId : fallback.instanceId,
    subscriptionId:
      typeof raw.subscriptionId === 'string' ? raw.subscriptionId : fallback.subscriptionId,
    seq,
    name: typeof raw.name === 'string' ? raw.name : fallback.event,
    emittedAt: typeof raw.emittedAt === 'string' ? raw.emittedAt : '',
    data: raw.data,
  };
  if (event.instanceId !== fallback.instanceId) return null;
  if (event.name !== fallback.event) return null;
  const cursorRaw = raw.cursor;
  const cursor =
    typeof cursorRaw === 'number' && Number.isInteger(cursorRaw) && cursorRaw >= seq ? cursorRaw : seq;
  return { event, cursor };
}

// ---------------------------------------------------------------------------
// Handle implementation.
// ---------------------------------------------------------------------------

type SubscriptionRecord = {
  subscriptionId: string;
  sessionId: string;
  instanceId: string;
  event: string;
  listener: (event: ServiceEvent<unknown>) => void;
  lastSeq: number;
  active: boolean;
  promise: Promise<ServiceSubscription>;
};

function removePendingSubscription(record: SubscriptionRecord): void {
  const index = pendingSubscriptions.indexOf(record);
  if (index >= 0) pendingSubscriptions.splice(index, 1);
}

type SessionMetadata = Pick<SessionServiceHandle,
  'serviceId' | 'instanceId' | 'sessionId' | 'version' | 'apiVersion'>;

class SessionHandleImpl implements SessionServiceHandle {
  readonly serviceId: string;
  readonly instanceId: string;
  readonly sessionId: string;
  readonly version: string;
  readonly apiVersion: number;

  protected closed = false;
  private readonly subscriptions: SubscriptionRecord[] = [];
  protected readonly pending: PendingCall[] = [];

  constructor(metadata: SessionMetadata) {
    this.serviceId = metadata.serviceId;
    this.instanceId = metadata.instanceId;
    this.sessionId = metadata.sessionId;
    this.version = metadata.version;
    this.apiVersion = metadata.apiVersion;
  }

  invoke<T = unknown>(options: {
    method: string;
    params?: unknown;
    timeoutMs?: number;
    signal?: ServiceAbortSignal;
  }): Promise<T> {
    'background only';
    if (this.closed) return Promise.reject(sessionClosed());
    if (!isRecord(options) || typeof options.method !== 'string' || options.method.length === 0) {
      return Promise.reject(invalidParams('method 必须是非空字符串'));
    }
    let timeout: number;
    try {
      timeout = normalizeTimeout(options.timeoutMs, DEFAULT_TIMEOUT_MS);
    } catch (error) {
      return Promise.reject(asHostServiceError(error));
    }
    const requestId = nextRequestId();
    const request: Record<string, unknown> = {
      protocolVersion: 1,
      requestId,
      sessionId: this.sessionId,
      instanceId: this.instanceId,
      operation: 'invoke',
      method: options.method,
      params: options.params === undefined ? null : options.params,
      deadlineMs: timeout,
    };
    return bridgeCall('servicesInvoke', request, {
      requestId,
      sessionId: this.sessionId,
      timeoutMs: timeout,
      signal: options.signal,
      pending: this.pending,
    }).then(function unwrap(envelope): T {
      return envelope.result as T;
    });
  }

  on<T = unknown>(
    event: string,
    listener: (event: ServiceEvent<T>) => void,
    options?: { replayLatest?: boolean },
  ): Promise<ServiceSubscription> {
    'background only';
    if (this.closed) return Promise.reject(sessionClosed());
    if (typeof event !== 'string' || event.length === 0) {
      return Promise.reject(invalidParams('event 必须是非空字符串'));
    }
    if (typeof listener !== 'function') {
      return Promise.reject(invalidParams('listener 必须是函数'));
    }
    const existing = this.findSubscription(
      event,
      listener as (event: ServiceEvent<unknown>) => void,
    );
    if (existing !== undefined) return existing.promise;
    if (!ensureEventChannel()) {
      return Promise.reject(unavailable('宿主未提供 hostServiceEvent 事件通道'));
    }

    const replayLatest = isRecord(options) && options.replayLatest === true;
    const requestId = nextRequestId();
    const request: Record<string, unknown> = {
      protocolVersion: 1,
      requestId,
      sessionId: this.sessionId,
      instanceId: this.instanceId,
      operation: 'subscribe',
      event,
      replayLatest,
    };
    const record: SubscriptionRecord = {
      subscriptionId: '',
      sessionId: this.sessionId,
      instanceId: this.instanceId,
      event,
      listener: listener as (event: ServiceEvent<unknown>) => void,
      lastSeq: -1,
      active: true,
      promise: Promise.resolve({ subscriptionId: '' }),
    };
    this.subscriptions.push(record);
    pendingSubscriptions.push(record);

    const self = this;
    const promise = bridgeCall('servicesSubscribe', request, {
      requestId,
      sessionId: this.sessionId,
      timeoutMs: DEFAULT_TIMEOUT_MS,
      pending: this.pending,
    }).then(function activate(envelope): ServiceSubscription {
      const body = resultBody(envelope);
      const subscriptionId = readString(body, 'subscriptionId', '订阅结果');
      if (!record.active) {
        // A termination/resync control event retired the pending listener; do not
        // leave the native subscription open.
        self.unsubscribeBestEffort(subscriptionId);
        throw sessionClosed();
      }
      if (activeSubscriptions[subscriptionId] !== undefined) {
        // The id belongs to an existing healthy subscription. Never unsubscribe it
        // from the duplicate attempt; reject this local registration instead.
        throw invalidResponse('宿主返回了重复的订阅标识');
      }
      removePendingSubscription(record);
      record.subscriptionId = subscriptionId;
      const active: ActiveSubscription = {
        subscriptionId,
        sessionId: self.sessionId,
        instanceId: self.instanceId,
        event,
        listener: record.listener,
        lastSeq: record.lastSeq,
        active: true,
        record,
      };
      activeSubscriptions[subscriptionId] = active;

      const priorSeq = active.lastSeq;
      const cursor = body.cursor;
      if (typeof cursor === 'number' && Number.isInteger(cursor) && cursor >= 0) {
        if (cursor > active.lastSeq) active.lastSeq = cursor;
      }
      const snapshotRaw = body.snapshot !== undefined ? body.snapshot : body.latest;
      const snapshot = readSnapshotEvent(snapshotRaw, {
        subscriptionId,
        sessionId: self.sessionId,
        instanceId: self.instanceId,
        event,
      });
      if (snapshot !== null) {
        if (snapshot.cursor > active.lastSeq) active.lastSeq = snapshot.cursor;
        // A live event may already have overtaken the replay snapshot.
        if (snapshot.event.seq > priorSeq) {
          try {
            record.listener(snapshot.event);
          } catch (error) {
            reportListenerError(error);
          }
        }
      }
      return { subscriptionId };
    });

    record.promise = promise;
    promise.catch(function forget(): void {
      record.active = false;
      removePendingSubscription(record);
      const index = self.subscriptions.indexOf(record);
      if (index >= 0) self.subscriptions.splice(index, 1);
    });
    return promise;
  }

  off(subscription: ServiceSubscription): Promise<void> {
    'background only';
    if (!isRecord(subscription) || typeof subscription.subscriptionId !== 'string') {
      return Promise.resolve();
    }
    const subscriptionId = subscription.subscriptionId;
    // Pending records have an empty id until ACK; an empty off must never remove one.
    if (subscriptionId.length === 0) return Promise.resolve();
    let record: SubscriptionRecord | undefined;
    for (let i = 0; i < this.subscriptions.length; i += 1) {
      if (this.subscriptions[i].subscriptionId === subscriptionId) {
        record = this.subscriptions[i];
        this.subscriptions.splice(i, 1);
        break;
      }
    }
    // Unknown or foreign subscriptions are a no-op: never remove another app's listener.
    if (record === undefined) return Promise.resolve();
    record.active = false;
    removePendingSubscription(record);
    delete activeSubscriptions[subscriptionId];
    retireSubscriptionId(subscriptionId);

    const requestId = nextRequestId();
    const request: Record<string, unknown> = {
      protocolVersion: 1,
      requestId,
      sessionId: this.sessionId,
      instanceId: this.instanceId,
      operation: 'unsubscribe',
      subscriptionId,
    };
    return new Promise<void>((resolve) => {
      const bridge = resolveBridge('servicesUnsubscribe');
      if (bridge === null) {
        resolve();
        return;
      }
      let settled = false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const finish = (): void => {
        if (settled) return;
        settled = true;
        if (timer !== undefined) clearTimeout(timer);
        resolve();
      };
      timer = setTimeout(finish, DEFAULT_TIMEOUT_MS);
      try {
        bridge.fn.call(bridge.owner, serializeRequest(request), finish);
      } catch (_error) {
        finish();
      }
    });
  }

  close(): Promise<void> {
    'background only';
    if (this.closed) return Promise.resolve();
    this.closed = true;

    const records = this.subscriptions.slice();
    this.subscriptions.length = 0;
    for (let i = 0; i < records.length; i += 1) {
      const record = records[i];
      record.active = false;
      removePendingSubscription(record);
      if (record.subscriptionId.length > 0) {
        delete activeSubscriptions[record.subscriptionId];
        retireSubscriptionId(record.subscriptionId);
      }
      this.unsubscribeBestEffort(record.subscriptionId);
    }

    const pending = this.pending.slice();
    this.pending.length = 0;
    for (let i = 0; i < pending.length; i += 1) {
      pending[i].cancel(
        new HostServiceError('session_closed', '服务会话已关闭', { outcome: 'unknown' }),
      );
    }

    const requestId = nextRequestId();
    const request = this.sessionRequest('close', requestId);
    return new Promise<void>((resolve) => {
      const bridge = resolveBridge('servicesClose');
      if (bridge === null) {
        resolve();
        return;
      }
      let settled = false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const finish = (): void => {
        if (settled) return;
        settled = true;
        if (timer !== undefined) clearTimeout(timer);
        resolve();
      };
      timer = setTimeout(finish, CLOSE_TIMEOUT_MS);
      try {
        bridge.fn.call(bridge.owner, serializeRequest(request), finish);
      } catch (_error) {
        finish();
      }
    });
  }

  protected sessionRequest(operation: string, requestId: string): Record<string, unknown> {
    return {
      protocolVersion: 1,
      requestId,
      sessionId: this.sessionId,
      instanceId: this.instanceId,
      serviceId: this.serviceId,
      operation,
    };
  }

  private findSubscription(
    event: string,
    listener: (event: ServiceEvent<unknown>) => void,
  ): SubscriptionRecord | undefined {
    for (let i = 0; i < this.subscriptions.length; i += 1) {
      const record = this.subscriptions[i];
      if (record.active && record.event === event && record.listener === listener) return record;
    }
    return undefined;
  }

  private unsubscribeBestEffort(subscriptionId: string): void {
    if (subscriptionId.length === 0) return;
    const bridge = resolveBridge('servicesUnsubscribe');
    if (bridge === null) return;
    try {
      const requestId = nextRequestId();
      bridge.fn.call(
        bridge.owner,
        serializeRequest({
          protocolVersion: 1,
          requestId,
          sessionId: this.sessionId,
          instanceId: this.instanceId,
          operation: 'unsubscribe',
          subscriptionId,
        }),
        function noop(): void {
          // Cleanup is fire and forget.
        },
      );
    } catch (_error) {
      // Local listener removal already happened.
    }
  }
}

class HostServiceHandleImpl extends SessionHandleImpl implements ServiceHandle {
  readonly deviceId: string;

  constructor(metadata: SessionMetadata, deviceId: string) {
    super(metadata);
    this.deviceId = deviceId;
  }

  acquireControl(): Promise<{ leaseId: string }> {
    'background only';
    if (this.closed) return Promise.reject(sessionClosed());
    const requestId = nextRequestId();
    const request = this.sessionRequest('acquireControl', requestId);
    return bridgeCall('servicesAcquireControl', request, {
      requestId,
      sessionId: this.sessionId,
      timeoutMs: CONTROL_TIMEOUT_MS,
      pending: this.pending,
    }).then(function readLease(envelope): { leaseId: string } {
      return { leaseId: readString(resultBody(envelope), 'leaseId', '控制租约') };
    });
  }

  releaseControl(): Promise<void> {
    'background only';
    if (this.closed) return Promise.reject(sessionClosed());
    const requestId = nextRequestId();
    const request = this.sessionRequest('releaseControl', requestId);
    return bridgeCall('servicesReleaseControl', request, {
      requestId,
      sessionId: this.sessionId,
      timeoutMs: CONTROL_TIMEOUT_MS,
      pending: this.pending,
    }).then(function done(): void {
      return undefined;
    });
  }
}

// ---------------------------------------------------------------------------
// Public SDK.
// ---------------------------------------------------------------------------

function sessionMetadata(body: Record<string, unknown>): SessionMetadata {
  return {
    serviceId: readString(body, 'serviceId', '服务会话'),
    instanceId: readString(body, 'instanceId', '服务会话'),
    sessionId: readString(body, 'sessionId', '服务会话'),
    version: readString(body, 'version', '服务会话'),
    apiVersion: readApiVersion(body, '服务会话'),
  };
}

function openHandle(envelope: Record<string, unknown>): ServiceHandle {
  const body = resultBody(envelope);
  return new HostServiceHandleImpl(sessionMetadata(body), readString(body, 'deviceId', '服务会话'));
}

function getInstallation(options: {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
}): Promise<ServiceInstallationStatus> {
  'background only';
  let dependency: { serviceId: string; versionRange: string; apiVersion: number };
  try {
    dependency = dependencyOptions(options);
  } catch (error) {
    return Promise.reject(asHostServiceError(error));
  }
  const requestId = nextRequestId();
  const request: Record<string, unknown> = {
    protocolVersion: 1,
    requestId,
    operation: 'getInstallation',
    serviceId: dependency.serviceId,
    versionRange: dependency.versionRange,
    apiVersion: dependency.apiVersion,
  };
  return bridgeCall('servicesGetInstallation', request, {
    requestId,
    sessionId: '',
    timeoutMs: DEFAULT_TIMEOUT_MS,
  }).then(function read(envelope): ServiceInstallationStatus {
    return asInstallationStatus(resultBody(envelope), dependency.serviceId);
  });
}

function requestInstall(options: {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
}): Promise<ServiceInstallation> {
  'background only';
  let dependency: { serviceId: string; versionRange: string; apiVersion: number };
  try {
    dependency = dependencyOptions(options);
  } catch (error) {
    return Promise.reject(asHostServiceError(error));
  }
  const requestId = nextRequestId();
  const request: Record<string, unknown> = {
    protocolVersion: 1,
    requestId,
    operation: 'requestInstall',
    serviceId: dependency.serviceId,
    versionRange: dependency.versionRange,
    apiVersion: dependency.apiVersion,
    deadlineMs: INSTALL_TIMEOUT_MS,
  };
  // The user may stay in the native install panel for minutes. A timeout here
  // means "unknown", so callers must follow with getInstallation rather than
  // retrying the install blindly.
  return bridgeCall('servicesRequestInstall', request, {
    requestId,
    sessionId: '',
    timeoutMs: INSTALL_TIMEOUT_MS,
  }).then(function read(envelope): ServiceInstallation {
    return asInstallation(resultBody(envelope), dependency.serviceId);
  });
}

function open(options: {
  serviceId: string;
  versionRange: string;
  apiVersion: number;
  deviceId?: string;
}): Promise<ServiceHandle> {
  'background only';
  let dependency: { serviceId: string; versionRange: string; apiVersion: number };
  try {
    dependency = dependencyOptions(options);
  } catch (error) {
    return Promise.reject(asHostServiceError(error));
  }
  if (options.deviceId !== undefined && typeof options.deviceId !== 'string') {
    return Promise.reject(invalidParams('deviceId 必须是字符串'));
  }
  const requestId = nextRequestId();
  const request: Record<string, unknown> = {
    protocolVersion: 1,
    requestId,
    operation: 'open',
    serviceId: dependency.serviceId,
    versionRange: dependency.versionRange,
    apiVersion: dependency.apiVersion,
  };
  if (options.deviceId !== undefined) request.deviceId = options.deviceId;
  return bridgeCall('servicesOpen', request, {
    requestId,
    sessionId: '',
    timeoutMs: OPEN_TIMEOUT_MS,
  }).then(openHandle);
}

function openSession(options: SessionOpenOptions): Promise<SessionServiceHandle> {
  'background only';
  let dependency: SessionOpenOptions;
  try {
    dependency = dependencyOptions(options);
    for (const key of Object.getOwnPropertyNames(options)) {
      if (key !== 'serviceId' && key !== 'versionRange' && key !== 'apiVersion') {
        throw invalidParams('openSession 不支持参数 ' + key);
      }
    }
  } catch (error) {
    return Promise.reject(asHostServiceError(error));
  }

  // Only the dedicated bridge may open a session. bridgeCall rejects unavailable
  // on older hosts before sending anything to the device-selection path.
  const requestId = nextRequestId();
  function handleFromReply(envelope: Record<string, unknown>): SessionServiceHandle {
    const body = envelope.result;
    if (!isRecord(body)) throw invalidResponse('宿主未返回服务会话结果');
    const metadata = sessionMetadata(body);
    if ('deviceId' in body || 'deviceId' in envelope ||
        metadata.serviceId !== dependency.serviceId || metadata.apiVersion !== dependency.apiVersion ||
        envelope.sessionId !== metadata.sessionId) {
      throw invalidResponse('宿主返回了不匹配的服务会话');
    }
    return new SessionHandleImpl(metadata);
  }
  return bridgeCall('servicesOpenSession', {
    protocolVersion: 1,
    requestId,
    operation: 'openSession',
    ...dependency,
  }, {
    requestId, sessionId: '', timeoutMs: OPEN_TIMEOUT_MS,
    lateOpen: (reply) => { void handleFromReply(reply).close(); },
  }).then(handleFromReply);
}

export const hostServices: HostServiceSDK = {
  openSession,
  getInstallation,
  requestInstall,
  open,
};

/** True only when the host actually registered the async service bridge. */
export function isHostServiceBridgeAvailable(): boolean {
  return (
    resolveBridge('servicesGetInstallation') !== null ||
    resolveBridge('servicesOpen') !== null ||
    resolveBridge('servicesInvoke') !== null
  );
}

const HOST_SERVICE_TEST_FLAG = '__PHUB_HOST_SERVICE_TEST__';

function hostServiceTestMode(): boolean {
  if (typeof globalThis === 'undefined') return false;
  return (globalThis as unknown as Record<string, unknown>)[HOST_SERVICE_TEST_FLAG] === true;
}

/**
 * Explicit test-only reset. No-op unless the test flag is set, so a production
 * bundle cannot accidentally clear live subscriptions.
 */
export function __resetHostServiceStateForTesting(): void {
  if (!hostServiceTestMode()) return;
  const ids = Object.keys(activeSubscriptions);
  for (let i = 0; i < ids.length; i += 1) delete activeSubscriptions[ids[i]];
  pendingSubscriptions.length = 0;
  const retired = Object.keys(retiredSubscriptions);
  for (let i = 0; i < retired.length; i += 1) delete retiredSubscriptions[retired[i]];
  retiredOrder.length = 0;
  if (channelEmitter !== null && channelListener !== null && typeof channelEmitter.removeListener === 'function') {
    try {
      channelEmitter.removeListener('hostServiceEvent', channelListener);
    } catch (_error) {
      // The mock emitter may already be gone.
    }
  }
  channelEmitter = null;
  channelListener = null;
}
