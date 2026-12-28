import { HostCapabilityError } from './host';
import type { JsonValue, HostCapabilityErrorCode } from './host';

export type Expression = 'action' | 'free' | 'lines';
export type Action = { id: string; label: string; lineIds?: string[] };
export type Choice =
  | { actionId: string; reply?: never; lineId?: never }
  | { actionId: string; reply: string; lineId?: never }
  | { actionId: string; lineId: string; reply?: never };
export type SeatInput = { observation: JsonValue; actions: Action[]; expression?: Expression };
/** Compact replacement snapshot of public game information only. */
export type LiveState = { state: Record<string, JsonValue>; event?: string; announce?: boolean };
export interface LiveCoach {
  readonly stream: string;
  update(snapshot: LiveState): Promise<void>;
  stop(): Promise<void>;
}
function checkedLiveState(value: LiveState): LiveState {
  if (!keys(value, ['state'], ['event','announce']) || !record(value.state) || !jsonValue(value.state) ||
      (own(value,'event') && (!nonempty(value.event) || value.event.length > 80)) ||
      (own(value,'announce') && typeof value.announce !== 'boolean') || (value.announce && !value.event) ||
      utf8Length(JSON.stringify(value)) > 1024) fail('invalid_value', '无效的公开游戏状态');
  return JSON.parse(JSON.stringify(value));
}
export type ActInput = SeatInput & { scene: string };
export type Seat = { seatId: string; controller: 'agent' | 'human' };
export type SessionSpec = {
  protocolVersion: 1;
  rulesVersion: string;
  seed: number;
  seats: Seat[];
  expressions: Expression[];
  budget: { maxRequests: number; ttlMs: number };
};
export type TurnInput = {
  turnId: string;
  expectedRevision: number;
  actors: string[];
  inputs: Record<string, SeatInput>;
  humanChoice?: Choice;
};
export type Progress = { received: number; total: number };
export type Proposal = { proposalId: string; choices: Record<string, Choice> };
export type CommitInput = { proposalId: string; expectedRevision: number; publicEvents: JsonValue[] };
export type Receipt = { revision: number; publicEvents: JsonValue[] };
export type CommittedRecord = Receipt & Proposal & { turnId: string };
export interface Session {
  readonly handle: string;
  readonly spec: SessionSpec;
  readonly revision: number;
  readonly records: readonly CommittedRecord[];
  readonly pending?: Progress;
  readonly sealedHumanChoice?: Choice;
  startLiveCoach?(initial: LiveState): Promise<LiveCoach>;
  live?(input: SeatInput): Promise<Choice | null>;
  collect(input: TurnInput, onProgress?: (progress: Progress) => void): Promise<Proposal>;
  commit(input: CommitInput): Promise<Receipt>;
  pause(): Promise<void>;
  finish(result: JsonValue): Promise<Receipt>;
  abort(): Promise<void>;
}

export type SessionEntry = {id: string; time: number; steps: number; finished: boolean};
export type PublicHistory = {steps: JsonValue[][]; result?: JsonValue};
export type AgentSDK = {
  startLiveCoach(initial: LiveState): Promise<LiveCoach>;
  getSupport(): Promise<{ protocolVersion: 1 }>;
  act(input: ActInput): Promise<Choice>;
  createSession(spec: SessionSpec): Promise<Session>;
  resumeSession(historyId?: string): Promise<Session>;
  sessionHistory(): Promise<SessionEntry[]>;
  publicHistory(id: string): Promise<PublicHistory>;
  deleteHistory(item: SessionEntry): Promise<void>;
};

export const AGENT_PROTOCOL_VERSION = 1;
export const MAX_AGENT_ACTIONS = 12;
export const MAX_AGENT_INPUT_BYTES = 16_384;
export const MAX_AGENT_REPLY_CODE_POINTS = 200;

type RecordValue = Record<string, unknown>;
type Bridge = (operation: string, request: string) => Promise<RecordValue>;
const EVENT = 'hostAgentProgress';
const expressions: readonly Expression[] = ['action', 'free', 'lines'];

function fail(code: HostCapabilityErrorCode, message: string): never {
  throw new HostCapabilityError(code, message);
}
function record(value: unknown): value is RecordValue {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}
function own(value: RecordValue, key: string) {
  return Object.prototype.hasOwnProperty.call(value, key);
}
function keys(value: unknown, required: string[], optional: string[] = []): value is RecordValue {
  return record(value) && required.every(key => own(value, key)) &&
    Object.keys(value).every(key => required.includes(key) || optional.includes(key));
}
function nonempty(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}
function integer(value: unknown, minimum = 0): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
}
function expression(value: unknown): value is Expression {
  return expressions.includes(value as Expression);
}
function uniqueStrings(value: unknown): value is string[] {
  return Array.isArray(value) && value.length > 0 && value.every(nonempty) && new Set(value).size === value.length;
}

// The Lynx background runtime has no guaranteed DOM TextEncoder. JSON.stringify escapes
// lone UTF-16 surrogates; iterate its serialized code points to count UTF-8 bytes.
function utf8Length(value: string) {
  let bytes = 0;
  for (const char of value) {
    const code = char.codePointAt(0)!;
    bytes += code <= 0x7f ? 1 : code <= 0x7ff ? 2 : code <= 0xffff ? 3 : 4;
  }
  return bytes;
}
function jsonValue(value: unknown, seen = new Set<object>()): boolean {
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return true;
  if (typeof value === 'number') return Number.isFinite(value);
  if (typeof value !== 'object' || seen.has(value)) return false;
  seen.add(value);
  let valid: boolean;
  if (Array.isArray(value)) {
    valid = Array.from(value).every(item => jsonValue(item, seen));
  } else {
    const prototype = Object.getPrototypeOf(value);
    valid = (prototype === Object.prototype || prototype === null) &&
      Object.values(value).every(item => jsonValue(item, seen));
  }
  seen.delete(value);
  return valid;
}

function validateSeatInput(value: unknown, act = false): asserts value is SeatInput {
  if (!keys(value, act ? ['scene', 'observation', 'actions'] : ['observation', 'actions'], ['expression']) ||
      (act && (!nonempty(value.scene) || [...value.scene].length > 2000)) || !jsonValue(value.observation) ||
      (own(value, 'expression') && !expression(value.expression)) ||
      !Array.isArray(value.actions) || value.actions.length < 1 || value.actions.length > MAX_AGENT_ACTIONS) {
    fail('invalid_value', '无效的 Agent 输入或候选数量');
  }
  for (const action of value.actions) {
    if (!keys(action, ['id', 'label'], ['lineIds']) || !nonempty(action.id) || !nonempty(action.label) ||
        (value.expression === 'lines' ? !uniqueStrings(action.lineIds) : own(action, 'lineIds'))) {
      fail('invalid_value', '无效的候选动作或台词');
    }
  }
  if (new Set(value.actions.map(action => action.id)).size !== value.actions.length) {
    fail('invalid_value', '候选动作 ID 重复');
  }
  if (utf8Length(JSON.stringify({ observation: value.observation, actions: value.actions })) > MAX_AGENT_INPUT_BYTES) {
    fail('invalid_value', '观察与候选超过 16 KiB');
  }
}

function choiceShape(value: unknown): value is Choice {
  return keys(value, ['actionId'], ['reply', 'lineId']) && nonempty(value.actionId) &&
    !(own(value, 'reply') && own(value, 'lineId')) &&
    (!own(value, 'reply') || (nonempty(value.reply) && [...value.reply].length <= MAX_AGENT_REPLY_CODE_POINTS)) &&
    (!own(value, 'lineId') || nonempty(value.lineId));
}
export function validateChoice(input: SeatInput, value: unknown): Choice {
  if (!choiceShape(value)) fail('invalid_action', '宿主返回了无效动作或额外字段');
  const action = input.actions.find(candidate => candidate.id === value.actionId);
  if (!action || (value.reply !== undefined && input.expression !== 'free') ||
      (value.lineId !== undefined && (input.expression !== 'lines' || !action.lineIds?.includes(value.lineId))) ||
      (input.expression === 'free' && value.reply === undefined) ||
      (input.expression === 'lines' && value.lineId === undefined)) {
    fail('invalid_action', '动作或台词不属于当前候选');
  }
  return value;
}

function validSpec(value: unknown): value is SessionSpec {
  if (!keys(value, ['protocolVersion', 'rulesVersion', 'seed', 'seats', 'expressions', 'budget']) ||
      value.protocolVersion !== AGENT_PROTOCOL_VERSION || !nonempty(value.rulesVersion) ||
      !Number.isSafeInteger(value.seed) || !Array.isArray(value.seats) ||
      !Array.isArray(value.expressions) || value.expressions.length < 1 ||
      !value.expressions.every(expression) || new Set(value.expressions).size !== value.expressions.length ||
      !keys(value.budget, ['maxRequests', 'ttlMs']) || !integer(value.budget.maxRequests, 1) ||
      !integer(value.budget.ttlMs, 1)) return false;
  const seats = value.seats;
  if (!seats.every(seat => keys(seat, ['seatId', 'controller']) && nonempty(seat.seatId) &&
      (seat.controller === 'agent' || seat.controller === 'human'))) return false;
  const agents = seats.filter(seat => seat.controller === 'agent').length;
  return agents >= 1 && agents <= 4 && seats.length - agents <= 1 &&
    new Set(seats.map(seat => seat.seatId)).size === seats.length;
}
function validateTurn(input: TurnInput, spec: SessionSpec) {
  if (!keys(input, ['turnId', 'expectedRevision', 'actors', 'inputs'], ['humanChoice']) ||
      !nonempty(input.turnId) || !integer(input.expectedRevision) || !uniqueStrings(input.actors) ||
      !keys(input.inputs, input.actors)) fail('invalid_value', '回合席位与输入不匹配');
  for (const actor of input.actors) {
    if (!spec.seats.some(seat => seat.seatId === actor)) fail('invalid_value', '未知行动席');
    const seatInput = input.inputs[actor];
    validateSeatInput(seatInput);
    if (!spec.expressions.includes(seatInput.expression ?? 'action')) fail('invalid_value', '表达方式未授权');
  }
  const singleHuman = input.actors.length === 1 && spec.seats.some(seat =>
    seat.seatId === input.actors[0] && seat.controller === 'human');
  if (singleHuman) {
    validateChoice(input.inputs[input.actors[0]], input.humanChoice);
  } else if (own(input, 'humanChoice')) {
    fail('invalid_action', '该回合不允许外部代选');
  }
}

function readProposal(value: unknown, input: TurnInput): Proposal {
  if (!keys(value, ['proposalId', 'choices']) || !nonempty(value.proposalId) ||
      !keys(value.choices, input.actors)) fail('invalid_response', '提案与本轮行动席不匹配');
  const choices = Object.create(null) as Record<string, Choice>;
  for (const seatId of input.actors) {
    const choice = validateChoice(input.inputs[seatId], value.choices[seatId]);
    if (input.humanChoice && (choice.actionId !== input.humanChoice.actionId ||
        choice.reply !== input.humanChoice.reply || choice.lineId !== input.humanChoice.lineId)) {
      fail('invalid_action', '宿主提案与真人选择不一致');
    }
    choices[seatId] = choice;
  }
  return { proposalId: value.proposalId, choices };
}
function readReceipt(value: unknown): Receipt {
  if (!keys(value, ['revision', 'publicEvents']) || !integer(value.revision) ||
      !Array.isArray(value.publicEvents) || !jsonValue(value.publicEvents)) {
    fail('invalid_response', '宿主返回了无效回执');
  }
  return { revision: value.revision, publicEvents: value.publicEvents as JsonValue[] };
}
function readProgress(value: unknown): Progress | undefined {
  if (!keys(value, ['received', 'total']) || !integer(value.received) || !integer(value.total, 1) ||
      value.received > value.total) return undefined;
  return { received: value.received, total: value.total };
}
function readCommitted(value: unknown, spec: SessionSpec): CommittedRecord {
  if (!keys(value, ['turnId', 'proposalId', 'choices', 'revision', 'publicEvents']) ||
      !nonempty(value.turnId) || !nonempty(value.proposalId) || !record(value.choices) ||
      Object.keys(value.choices).length === 0 || !Object.entries(value.choices).every(([seat, choice]) =>
        spec.seats.some(binding => binding.seatId === seat) && choiceShape(choice))) {
    fail('invalid_response', '宿主返回了无效的已提交记录');
  }
  const receipt = readReceipt({ revision: value.revision, publicEvents: value.publicEvents });
  return {...receipt, turnId: value.turnId, proposalId: value.proposalId, choices: value.choices as Record<string, Choice>};
}

/** Android and Web both deliver a single JSON string through Lynx GlobalEventEmitter. */
function watchProgress(handle: string, turnId: string, total: number, notify: (progress: Progress) => void): () => void {
  type Listener = (...args: unknown[]) => void;
  type Emitter = { addListener(event: string, listener: Listener): void; removeListener(event: string, listener: Listener): void };
  let emitter: Emitter;
  try {
    if (typeof lynx === 'undefined') fail('unavailable', '宿主未提供 Agent 进度通道');
    emitter = lynx.getJSModule('GlobalEventEmitter') as Emitter;
    if (typeof emitter.addListener !== 'function' || typeof emitter.removeListener !== 'function') {
      fail('unavailable', '宿主未提供 Agent 进度通道');
    }
  } catch {
    fail('unavailable', '宿主未提供 Agent 进度通道');
  }
  let last = -1;
  let active = true;
  const listener: Listener = (...args: unknown[]) => {
    if (!active) return;
    let value = args.length === 1 ? args[0] : undefined;
    if (Array.isArray(value) && value.length === 1) value = value[0];
    if (typeof value !== 'string') return;
    try { value = JSON.parse(value); } catch { return; }
    if (!keys(value, ['handle', 'turnId', 'received', 'total']) || value.handle !== handle || value.turnId !== turnId) return;
    const progress = readProgress({ received: value.received, total: value.total });
    if (!progress || progress.total !== total || progress.received <= last) return;
    last = progress.received;
    try { notify(progress); } catch { /* A display listener cannot interrupt collection. */ }
  };
  try { emitter.addListener(EVENT, listener); } catch { fail('unavailable', '宿主未提供 Agent 进度通道'); }
  return () => {
    if (!active) return;
    active = false;
    try { emitter.removeListener(EVENT, listener); } catch { /* The page may have been destroyed. */ }
  };
}

export function createAgentSDK(bridge: Bridge): AgentSDK {
  let current: { retire(): void } | undefined;
  const request = (operation: string, payload: object = {}) => bridge(operation,
    JSON.stringify({ protocolVersion: AGENT_PROTOCOL_VERSION, ...payload }));
  async function getSupport(): Promise<{protocolVersion: 1}> {
    const response = await request('support');
    if (response.protocolVersion !== AGENT_PROTOCOL_VERSION) fail('unavailable', '请升级到支持 Agent 协议 v1 的宿主');
    return {protocolVersion: 1};
  }
  function bindCoach(stream: unknown, call: typeof request, closed: () => boolean): LiveCoach {
    if (!nonempty(stream)) fail('invalid_response', '无效的语音连接');
    let seq = 0;
    let stopped = false;
    return {
      stream,
      async update(value) {
        if (stopped || closed()) fail('closed', '语音已结束');
        const snapshot = checkedLiveState(value);
        await call('updateLiveCoach', {stream, seq: ++seq, snapshot});
      },
      async stop() {
        if (stopped || closed()) return;
        await call('stopLiveCoach', {stream});
        stopped = true;
      },
    };
  }
  function open(value: unknown, declared?: SessionSpec): Session {
    if (!keys(value, ['handle', 'spec', 'revision', 'records'], ['pending', 'sealedHumanChoice']) || !nonempty(value.handle) ||
        !validSpec(value.spec) || !integer(value.revision) || !Array.isArray(value.records)) {
      fail('invalid_response', '宿主返回了无效 Agent 会话');
    }
    const {handle, spec} = value;
    if (declared && (value.revision !== 0 || own(value,'pending') || !sameJSON(spec, declared))) {
      fail('invalid_response', '新会话必须匹配开局声明');
    }
    let revision = value.revision;
    let records = value.records.map(item => readCommitted(item, spec));
    if (records.length !== revision || records.some((item, index) => item.revision !== index + 1)) {
      fail('invalid_response', '宿主会话记录与修订号不一致');
    }
    let pending = own(value, 'pending') ? readProgress(value.pending) : undefined;
    if (own(value, 'pending') && !pending) fail('invalid_response', '宿主返回了无效的收集进度');
    const sealed = value.sealedHumanChoice;
    if (own(value,'sealedHumanChoice') && (!choiceShape(sealed) || pending?.total !== 1 ||
        pending.received !== 1 || !spec.seats.some(s => s.controller === 'human'))) {
      fail('invalid_response', '恢复选择必须属于单人已封存回合');
    }
    const sealedAt = revision;
    let retired = false;
    let finished = false;
    let collection: {cancel(): void} | undefined;
    let proposal: {turnId: string; input: TurnInput; proposal: Proposal} | undefined;
    current?.retire();
    current = {retire() {
      retired = true;
      collection?.cancel();
    }};
    const thisSession = current;
    function requireOpen(inference = false) {
      if (retired || (inference && finished)) fail('closed', 'Agent 会话已结束');
    }
    const call = (op: string, payload: object = {}) => request(op, {handle, ...payload});
    return {
      handle,
      // Do not allow callers to mutate the bindings used by subsequent checks.
      get spec() { return JSON.parse(JSON.stringify(spec)); },
      get revision() { return revision; },
      get records() { return JSON.parse(JSON.stringify(records)); },
      get sealedHumanChoice() { return revision === sealedAt && sealed ? JSON.parse(JSON.stringify(sealed)) as Choice : undefined; },
      get pending() { return pending && {...pending}; },
      async startLiveCoach(initial) {
        requireOpen(true);
        const result = await call('startLiveCoach', {expectedRevision: revision, snapshot: checkedLiveState(initial)});
        requireOpen(true);
        return bindCoach(result.stream, call, () => retired || finished);
      },
      async live(input) {
        requireOpen(true);
        validateSeatInput(input);
        if (collection || pending || proposal) fail('busy', '回合正在提交');
        const expectedRevision = revision;
        const frozen = JSON.parse(JSON.stringify(input)) as SeatInput;
        const result = await call('live', {expectedRevision, input:frozen});
        requireOpen(true);
        if (revision !== expectedRevision || collection || proposal) fail('stale_turn', '已交还操作权');
        return result.choice === null ? null : validateChoice(frozen, result.choice);
      },
      async collect(input, onProgress) {
        requireOpen(true);
        if (collection) fail('busy', '已有进行中的 Agent 回合');
        validateTurn(input, spec);
        if (input.expectedRevision !== revision || records.some(r => r.turnId === input.turnId))
          fail('stale_turn', '回合修订号已失效');
        if (proposal) {
          if (!sameJSON(input, proposal.input)) fail('busy', '请先提交当前提案');
          return JSON.parse(JSON.stringify(proposal.proposal)) as Proposal;
        }
        // Snapshot the validated inputs before sending or accepting callbacks.
        const frozen = JSON.parse(JSON.stringify(input)) as TurnInput;
        const off = onProgress ? watchProgress(handle, frozen.turnId, frozen.actors.length, progress => {
          pending = {...progress};
          onProgress(progress);
        }) : () => {};
        let cancel!: () => void;
        const cancelled = new Promise<never>((_, reject) => {
          cancel = () => { off(); reject(new HostCapabilityError('closed', 'Agent 会话已结束')); };
        });
        collection = {cancel};
        try {
          const response = await Promise.race([call('collect', frozen), cancelled]);
          requireOpen(true);
          const result = readProposal(response.proposal, frozen);
          pending = {received: frozen.actors.length, total: frozen.actors.length};
          proposal = {turnId: frozen.turnId, input: frozen, proposal: JSON.parse(JSON.stringify(result))};
          return result;
        } finally {
          collection = undefined;
          off();
        }
      },
      async commit(input) {
        requireOpen(true);
        if (!keys(input, ['proposalId', 'expectedRevision', 'publicEvents']) || !nonempty(input.proposalId) ||
            !integer(input.expectedRevision) || !Array.isArray(input.publicEvents) || !jsonValue(input.publicEvents)) {
          fail('invalid_value', '无效的 Agent 提交');
        }
        const frozen = JSON.parse(JSON.stringify(input)) as CommitInput;
        const previous = records[frozen.expectedRevision];
        if (previous && previous.proposalId === frozen.proposalId && sameJSON(previous.publicEvents, frozen.publicEvents))
          return { revision: previous.revision, publicEvents: frozen.publicEvents };
        if (frozen.expectedRevision !== revision || proposal?.proposal.proposalId !== frozen.proposalId)
          fail('stale_turn', '提交与本轮提案不匹配');
        const response = await call('commit', frozen);
        requireOpen(true);
        const receipt = readReceipt(response.receipt);
        if (receipt.revision !== frozen.expectedRevision + 1 || !sameJSON(receipt.publicEvents, frozen.publicEvents)) fail('invalid_response', '提交回执的修订号不一致');
        if (receipt.revision > revision) {
          if (!proposal || proposal.proposal.proposalId !== frozen.proposalId || receipt.revision !== revision + 1) {
            fail('invalid_response', '提交回执缺少已收集提案，请恢复会话');
          }
          revision = receipt.revision;
          records = [...records, {...proposal.proposal, turnId: proposal.turnId, ...JSON.parse(JSON.stringify(receipt))}];
          proposal = undefined;
          pending = undefined;
        }
        return receipt;
      },
      async pause() {
        requireOpen();
        collection?.cancel();
        await call('pause');
        thisSession.retire();
      },
      async finish(result) {
        requireOpen();
        if (!jsonValue(result)) fail('invalid_value', '无效的 Agent 结算结果');
        const response = await call('finish', {result});
        requireOpen();
        const receipt = readReceipt(response.receipt);
        if (receipt.revision !== revision) fail('invalid_response', '结算回执修订号不一致');
        finished = true;
        collection?.cancel();
        return receipt;
      },
      async abort() {
        requireOpen();
        collection?.cancel();
        await call('abort');
        thisSession.retire();
      },
    };
  }
  return {
    getSupport,
    async startLiveCoach(initial) {
      const result = await request('startLiveCoach', {snapshot: checkedLiveState(initial)});
      return bindCoach(result.stream, request, () => false);
    },
    async act(input) {
      validateSeatInput(input, true);
      const frozen = JSON.parse(JSON.stringify(input)) as ActInput;
      await getSupport();
      const response = await request('act', frozen);
      return validateChoice(frozen, response.choice);
    },
    async createSession(spec) {
      if (!validSpec(spec)) fail('invalid_value', '无效的 Agent 会话声明');
      const frozen = JSON.parse(JSON.stringify(spec));
      await getSupport();
      const response = await request('createSession', frozen);
      return open(response.session, frozen);
    },
    async sessionHistory() {
      const {items} = await request('sessionHistory');
      if (!Array.isArray(items) || !items.every(item =>
        keys(item, ['id','time','steps','finished']) && nonempty(item.id) && Number.isSafeInteger(item.time) &&
        Number.isSafeInteger(item.steps) && typeof item.finished === 'boolean'))
        fail('invalid_response', '无效的会话列表');
      return items;
    },
    async publicHistory(id) {
      if (!nonempty(id)) fail('invalid_value', '缺少会话编号');
      const {steps, result} = await request('publicHistory', {id});
      if (!Array.isArray(steps) || !steps.every(Array.isArray) || !jsonValue(steps) ||
          (result !== undefined && !jsonValue(result))) fail('invalid_response', '无效的公开记录');
      return {steps, result: result as JsonValue | undefined};
    },
    async deleteHistory({id, time, finished}) {
      if (!nonempty(id) || !Number.isSafeInteger(time) || typeof finished !== 'boolean')
        fail('invalid_value', '无效的会话记录');
      await request('deleteHistory', {id, time, finished});
    },
    async resumeSession(historyId) {
      if (historyId !== undefined && !nonempty(historyId)) fail('invalid_value', '缺少会话编号');
      await getSupport();
      const response = await request('resumeSession', {historyId});
      return open(response.session);
    },
  };
}

// Object member order can change crossing the native JSON bridge.
export function sameJSON(a: unknown, b: unknown): boolean {
  if (a === b) return true;
  if (!a || !b || typeof a !== 'object' || typeof b !== 'object') return false;
  if (Array.isArray(a)) return Array.isArray(b) && a.length === b.length && a.every((v,i) => sameJSON(v,b[i]));
  if (!record(a) || !record(b)) return false;
  const keys = Object.keys(a);
  return keys.length === Object.keys(b).length && keys.every(k =>
    Object.prototype.hasOwnProperty.call(b,k) && sameJSON(a[k], b[k]));
}
