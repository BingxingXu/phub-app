import { sameJSON, validateChoice } from './host-agent';
import type { JsonValue } from './host';
import type { Action, Choice, Expression, Session, Progress, SeatInput, SessionSpec } from './host-agent';

export interface AgentGameRules<S> {
  rulesVersion: string;
  reset(seed: number): S;
  observe(state: S, seat: string): JsonValue;
  publicView(state: S): JsonValue;
  status(state: S): { actors: string[]; finished: boolean; result?: JsonValue };
  legalActions(state: S, seat: string): Action[];
  expression?(state: S, seat: string): Expression;
  step(state: S, choices: Readonly<Record<string, Choice>>): { state: S; publicEvents: JsonValue[] };
  snapshot(state: S): JsonValue;
  restore(raw: JsonValue): S;
}

export type GamePort = {
  spec: Pick<SessionSpec, 'rulesVersion' | 'seed'>;
  revision: number;
  records: Session['records'];
  collect: Session['collect'];
  commit: Session['commit'];
};

function prepare<S>(rules: AgentGameRules<S>, current: S) {
  // Isolate even an in-place reducer from the UI until the durable receipt arrives.
  const state = rules.restore(JSON.parse(JSON.stringify(rules.snapshot(current))));
  const { actors, finished } = rules.status(state);
  if (finished || !actors.length || new Set(actors).size !== actors.length) throw Error('invalid_turn');
  const inputs: Record<string, SeatInput> = Object.create(null);
  for (const seat of actors) {
    const actions = rules.legalActions(state, seat);
    if (!seat || !actions.length || actions.length > 12 || new Set(actions.map(a => a.id)).size !== actions.length)
      throw Error('invalid_actions');
    inputs[seat] = { observation: rules.observe(state, seat), actions,
      expression: rules.expression?.(state, seat) ?? 'action' };
  }
  function apply(choices: Record<string, Choice>) {
    if (Object.keys(choices).length !== actors.length) throw Error('invalid_action');
    for (const seat of actors) {
      if (!Object.prototype.hasOwnProperty.call(choices, seat)) throw Error('missing_choice');
      validateChoice(inputs[seat], choices[seat]);
    }
    return rules.step(state, choices);
  }
  return { actors, inputs, apply };
}

export async function advance<S>(rules: AgentGameRules<S>, state: S, session: GamePort,
  humanChoice?: Choice, onProgress?: (progress: Progress) => void): Promise<S> {
  if (session.spec.rulesVersion !== rules.rulesVersion) throw Error('version_mismatch');
  const expectedRevision = session.revision;
  const { actors, inputs, apply } = prepare(rules, state);
  const turnId = 'turn-' + (expectedRevision + 1);
  const proposal = await session.collect({ turnId, expectedRevision, actors, inputs,
    ...(humanChoice ? { humanChoice } : {}) }, onProgress);
  const next = apply(proposal.choices);
  const receipt = await session.commit({ proposalId: proposal.proposalId, expectedRevision, publicEvents: next.publicEvents });
  if (receipt.revision !== expectedRevision + 1 || !sameJSON(next.publicEvents, receipt.publicEvents)) throw Error('stale_turn');
  return next.state;
}

export function recoverGame<S>(rules: AgentGameRules<S>, session: GamePort): S {
  if (rules.rulesVersion !== session.spec.rulesVersion || session.records.length !== session.revision)
    throw Error('version_mismatch');
  let state = rules.reset(session.spec.seed);
  for (let i = 0; i < session.records.length; i++) {
    const record = session.records[i];
    if (record.revision !== i + 1 || record.turnId !== 'turn-' + record.revision) throw Error('stale_turn');
    const next = prepare(rules, state).apply(record.choices);
    if (!sameJSON(next.publicEvents, record.publicEvents)) throw Error('version_mismatch');
    state = next.state;
  }
  return state;
}
