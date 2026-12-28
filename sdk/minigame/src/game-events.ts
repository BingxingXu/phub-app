import type { GameSpec } from './runtime';

type TurnState = {
  phase: 'play' | 'end';
  round: number;
  turn: number;
  summary: string;
};
type ScoreState = { phase: 'play' | 'end'; round: number; score: number };
export type PublicState = { phase: 'menu' } | TurnState | ScoreState;
export type GameEvent =
  | { type: 'snapshot'; state: PublicState }
  | { type: 'event'; name: string; state: PublicState };

const int = (n: unknown, max = 10000): n is number =>
  typeof n === 'number' && Number.isInteger(n) && n >= 0 && n <= max;

// Project into new records. Do not forward extra fields, arrays, or toJSON.
function turnState(raw: TurnState): TurnState | undefined {
  const { phase, round, turn, summary } = raw;
  if ((phase !== 'play' && phase !== 'end') || !int(round) || !int(turn)) return;
  if (typeof summary !== 'string' || !/^[A-Za-z0-9一-鿿 ，。、！？：·-]{0,96}$/.test(summary)) return;
  if (phase === 'end' && (!turn || !summary.trim())) return;
  return { phase, round, turn, summary };
}

type Engine = GameSpec['miniGame']['engine'];
function project(engine: Engine, data: object, name?: string): PublicState | undefined {
  if (!data || typeof data !== 'object') return;
  const { phase, round, score } = data as ScoreState;
  if (name === 'score' || name === 'settlement' || (name === undefined && score !== undefined)) {
    const stage = name === undefined ? phase : name === 'score' ? 'play' : 'end';
    if ((stage === 'play' || stage === 'end') && int(round) && int(score, 1_000_000)) {
      return { phase: stage, round, score };
    }
    return;
  }
  if (engine === 'phaser' || (name !== undefined && name !== 'move')) return;
  if (name === undefined && (data as PublicState).phase === 'menu') return { phase: 'menu' };
  return turnState(data as TurnState);
}

export function gameEvents(engine: Engine, post: (event: GameEvent) => void) {
  let last: PublicState | undefined;
  let visible = true,
    closed = false;
  let menu = false;
  function send(data: object, name?: string) {
    if (closed || !visible) return;
    const state = project(engine, data, name);
    if (!state) return;
    if (state.phase === 'menu') {
      if (menu) return;
      menu = true;
    } else {
      if (last && last.phase !== 'menu') {
        if (state.round < last.round || 'score' in state !== 'score' in last) return;
        if (last.round === state.round) {
          if (last.phase === 'end') return;
          if ('score' in state && 'score' in last) {
            if (state.score < last.score || (state.score === last.score && state.phase !== 'end')) return;
          } else if ('turn' in state && 'turn' in last && state.turn <= last.turn) return;
        }
      }
      last = state;
      menu = false;
    }
    post(name === undefined ? { type: 'snapshot', state } : { type: 'event', name, state });
  }
  return {
    api: {
      snapshot(state: PublicState) {
        send(state);
      },
      emit(name: string, data: object) {
        if (typeof name === 'string') send(data, name);
      },
    },
    visibility(show: boolean) {
      visible = show;
    },
    close() {
      closed = true;
    },
  };
}
