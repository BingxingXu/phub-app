// Application-owned business facts, independent of the Agent session protocol.
export const AGENT_CONTEXT_VERSION = 1;
export const MAX_AGENT_CONFIG_CODE_POINTS = 1000;
export const MAX_AGENT_CONTEXT_KEYS = 20;
export const MAX_AGENT_CONTEXT_KEY_CODE_POINTS = 32;
export const MAX_AGENT_CONTEXT_VALUE_CODE_POINTS = 128;
export const MAX_AGENT_CONTEXT_JSON_CODE_POINTS = 1024;
export const MAX_AGENT_EVENT_CODE_POINTS = 256;

export type AgentConfig = {
  version: 1;
  description?: string;
  rules?: string;
  instructions?: string;
};

export type AgentContext = Record<string, string | number | boolean>;
export type EventOptions = { silent?: boolean; context?: AgentContext };
export type AgentEvent = { event: string } & EventOptions;
export type EventReceipt = {
  status: 'stored' | 'accepted' | 'inactive' | 'busy' | 'rate_limited' | 'preview';
};

export interface AppAgent {
  onGetContext(provider: () => AgentContext): () => void;
  init(config: AgentConfig): Promise<void>;
  updateContext(snapshot: AgentContext): Promise<void>;
  emit(event: string, options?: EventOptions): Promise<EventReceipt>;
}

export type AgentContextRequest = { v: 1; id: number } & (
  | { op: 'registerPull'; data: { enabled: boolean } }
  | { op: 'pullResult'; data: { requestId: number; context: AgentContext | null } }
  | { op: 'init'; data: AgentConfig }
  | { op: 'updateContext'; data: AgentContext }
  | { op: 'setRecentProgress'; data: RecentProgress }
  | { op: 'emit'; data: AgentEvent }
);

export type AgentContextErrorCode = 'invalid_argument' | 'too_large';

export class AgentContextError extends Error {
  constructor(readonly code: AgentContextErrorCode, message: string) {
    super(message);
    this.name = 'AgentContextError';
  }
}

function invalid(message: string): never {
  throw new AgentContextError('invalid_argument', message);
}

function tooLarge(message: string): never {
  throw new AgentContextError('too_large', message);
}

function fields(raw: unknown): Record<string, unknown> {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    invalid('必须是对象');
  }
  const prototype = Object.getPrototypeOf(raw);
  if (prototype !== Object.prototype && prototype !== null) invalid('必须是普通对象');
  const data: Record<string, unknown> = Object.create(null);
  for (const key of Reflect.ownKeys(raw)) {
    const descriptor = Object.getOwnPropertyDescriptor(raw, key);
    if (typeof key !== 'string' || !descriptor?.enumerable || !('value' in descriptor)) {
      invalid('必须使用自有的可枚举字符串字段');
    }
    data[key] = descriptor.value;
  }
  return data;
}

function codePoints(value: string): number {
  let count = 0;
  for (const _ of value) count++;
  return count;
}

const configFields = ['description', 'rules', 'instructions'] as const;
const reservedKeys = new Set(['__proto__', 'constructor', 'prototype']);

export function parseAgentConfig(raw: unknown): AgentConfig {
  const data = fields(raw);
  for (const key of Object.keys(data)) {
    if (key !== 'version' && !(configFields as readonly string[]).includes(key)) {
      invalid('配置包含未知字段 ' + key);
    }
  }
  if (data.version !== AGENT_CONTEXT_VERSION) invalid('配置 version 必须为 1');

  const config: AgentConfig = { version: AGENT_CONTEXT_VERSION };
  let length = 0;
  for (const key of configFields) {
    if (!Object.prototype.hasOwnProperty.call(data, key)) continue;
    const value = data[key];
    if (typeof value !== 'string') invalid('配置 ' + key + ' 必须为字符串');
    length += codePoints(value);
    config[key] = value;
  }
  if (length > MAX_AGENT_CONFIG_CODE_POINTS) tooLarge('配置文本合计最多 1000 个码点');
  return config;
}

export function parseAgentContext(raw: unknown): AgentContext {
  const entries = Object.entries(fields(raw));
  if (entries.length > MAX_AGENT_CONTEXT_KEYS) tooLarge('快照最多包含 20 个键');

  const context: AgentContext = {};
  for (const [key, value] of entries) {
    if (!key || reservedKeys.has(key)) invalid('快照包含空键或保留键');
    if (codePoints(key) > MAX_AGENT_CONTEXT_KEY_CODE_POINTS) tooLarge('快照键最多 32 个码点');
    if (typeof value === 'string') {
      if (codePoints(value) > MAX_AGENT_CONTEXT_VALUE_CODE_POINTS) tooLarge('快照字符串值最多 128 个码点');
    } else if (typeof value !== 'boolean' && !(typeof value === 'number' && Number.isFinite(value))) {
      invalid('快照字段必须为字符串、布尔值或有限数');
    }
    context[key] = value;
  }
  if (codePoints(JSON.stringify(context)) > MAX_AGENT_CONTEXT_JSON_CODE_POINTS) {
    tooLarge('快照紧凑 JSON 最多 1024 个码点');
  }
  return context;
}

export function parseAgentEvent(raw: unknown): AgentEvent {
  const data = fields(raw);
  for (const key of Object.keys(data)) {
    if (!['event', 'silent', 'context'].includes(key)) invalid('事件包含未知字段 ' + key);
  }
  // Match Go strings.TrimSpace, including U+0085 and excluding U+FEFF.
  if (typeof data.event !== 'string' || !/[^\u0009-\u000d\u0020\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]/.test(data.event)) {
    invalid('event 必须为非空字符串');
  }
  if (codePoints(data.event) > MAX_AGENT_EVENT_CODE_POINTS) tooLarge('事件最多 256 个码点');

  const result: AgentEvent = { event: data.event };
  if (Object.prototype.hasOwnProperty.call(data, 'silent')) {
    if (typeof data.silent !== 'boolean') invalid('silent 必须为布尔值');
    result.silent = data.silent;
  }
  if (Object.prototype.hasOwnProperty.call(data, 'context')) result.context = parseAgentContext(data.context);
  return result;
}

export type AgentContextResponse =
  | { id: number; ok: true; status?: EventReceipt['status'] }
  | { id: number; ok: false; error: { code: string; message: string } };

export type RecentProgress = { current: number; total: number } | { percent: number } | { clear: true };

export function recentProgressFrame(data: RecentProgress): string {
  return 'current' in data ? 'r' + data.current + '/' + data.total :
    'percent' in data ? 'p' + data.percent : 'c';
}

export function recentProgress(raw: RecentProgress): RecentProgress {
  const data = fields(raw);
  const count = Object.keys(data).length;
  const { current, total, percent } = data;
  if (count === 1 && data.clear === true) return { clear: true };
  if (count === 1 && typeof percent === 'number' && Number.isInteger(percent) && percent >= 0 && percent <= 100) {
    return { percent };
  }
  if (count === 2 && typeof current === 'number' && typeof total === 'number' &&
      Number.isInteger(current) && Number.isInteger(total) && total > 0 && total <= 2147483647 &&
      current >= 0 && current <= total) return { current, total };
  return invalid('最近使用只接受当前值和总量、百分比或清空指令');
}

export type ContextAgent = AppAgent & {
  supportsContext(): boolean;
  setRecentProgress(progress: RecentProgress): Promise<void>;
};

/** The same SDK front end runs in Lynx and the disposable game document. */
export function createContextAgent(
  supported: () => boolean,
  send: (packet: AgentContextRequest) => Promise<AgentContextResponse>,
  failure: (code: string, message: string) => Error,
  rejected?: (error: AgentContextError) => void,
  listen?: (receive: (id: number) => void) => (() => void) | undefined,
  progressOnly = false,
): ContextAgent {
  let sequence = 0;
  let unsubscribe: (() => void) | undefined;

  function register(enabled: boolean) {
    void request(() => ({ v: 1, id: ++sequence, op: 'registerPull', data: { enabled } })).catch(() => {});
  }

  async function request(input: () => AgentContextRequest, available = supported()) {
    if (!available) throw failure('unsupported', '宿主不支持应用上下文');
    let packet: AgentContextRequest;
    try {
      packet = input();
    } catch (error) {
      if (!(error instanceof AgentContextError)) throw error;
      rejected?.(error);
      throw failure(error.code, error.message);
    }
    const response = await send(packet);
    if (response?.id === packet.id) {
      if (response.ok === false && typeof response.error?.code === 'string') {
        throw failure(response.error.code, response.error.message);
      }
      if (response.ok === true) {
        if (packet.op !== 'emit') return;
        const status = response.status;
        if (status && ['stored', 'accepted', 'inactive', 'busy', 'rate_limited', 'preview'].includes(status)) {
          return { status };
        }
      }
    }
    throw failure('invalid_response', '上下文回执无效');
  }

  return {
    supportsContext: supported,
    onGetContext(provider) {
      if (!supported() || !listen) return () => {};
      unsubscribe?.();
      const stop = listen(requestId => {
        if (!Number.isSafeInteger(requestId) || requestId <= 0 || unsubscribe !== stop) return;
        let context: AgentContext | null = null;
        try { context = parseAgentContext(provider()); } catch { /* Host falls back to cache. */ }
        if (unsubscribe !== stop) return;
        void request(() => ({ v: 1, id: ++sequence, op: 'pullResult', data: { requestId, context } }))
          .catch(() => {});
      });
      unsubscribe = stop;
      if (!stop) return () => {};
      register(true);
      return () => {
        if (unsubscribe !== stop) return;
        unsubscribe = undefined;
        stop();
        register(false);
      };
    },
    async init(config) {
      await request(() => ({ v: 1, id: ++sequence, op: 'init', data: parseAgentConfig(config) }));
    },
    async setRecentProgress(progress) {
      await request(() => ({ v: 1, id: ++sequence, op: 'setRecentProgress', data: recentProgress(progress) }), supported() || progressOnly);
    },
    async updateContext(snapshot) {
      await request(() => ({ v: 1, id: ++sequence, op: 'updateContext', data: parseAgentContext(snapshot) }));
    },
    async emit(event, options = {}) {
      const receipt = await request(() => {
        const data = fields(options);
        if (Object.prototype.hasOwnProperty.call(data, 'event')) invalid('选项不能包含 event');
        data.event = event;
        return { v: 1, id: ++sequence, op: 'emit', data: parseAgentEvent(data) };
      });
      return receipt!;
    },
  };
}
