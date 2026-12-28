// Test-only QuickJS service. The worker receives no account, handle or grant.
// Rebuild from committed rows each call, including across a native resume.
import { recoverGame, type GamePort } from '../../../../../../miniapps/silent-seven/src/agent-game';
import { sessionSpec } from '../../../../../../miniapps/silent-seven/src/game/session';
import { radioRules } from '../../../../../../miniapps/silent-seven/src/game/rules';
import type { Choice } from '../../../../../../miniapps/silent-seven/src/host-agent';

type History = Pick<GamePort, 'spec' | 'records' | 'revision'>;
const recover = (history: History) => recoverGame(radioRules, history as GamePort);

export function createService() {
  return { methods: {
    spec() {
      return sessionSpec('watch');
    },
    collect(history: History) {
      const state = recover(history);
      const { finished, actors } = radioRules.status(state);
      if (finished) throw Error('already_finished');
      const inputs = Object.fromEntries(actors.map(seat => [seat, {
        observation: radioRules.observe(state, seat),
        actions: radioRules.legalActions(state, seat),
        expression: radioRules.expression(state, seat),
      }]));
      return { turnId: 'turn-' + (history.revision + 1), expectedRevision: history.revision, actors, inputs };
    },
    step(history: History & { choices: Record<string, Choice> }) {
      return { publicEvents: radioRules.step(recover(history), history.choices).publicEvents };
    },
    status(history: History) {
      return radioRules.status(recover(history));
    },
  } };
}
