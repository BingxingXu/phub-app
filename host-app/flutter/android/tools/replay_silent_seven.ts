// Replay only committed action IDs. Never read private seat observations or credentials.
import {deepStrictEqual, equal} from 'node:assert/strict';
import {radioRules} from '../../../../../miniapps/silent-seven/src/game/rules';
import {sessionSpec} from '../../../../../miniapps/silent-seven/src/game/session';

const path = process.argv[2];
if (!path) throw Error('Expected a full-game.log file');
const log = await Bun.file(path).text();
const turns = log.split(/\r?\n/).filter(line => line.includes('SILENT_SEVEN '));
equal(turns.length, 9, 'expected one record for each committed turn');
let state = radioRules.reset(sessionSpec('watch').seed);
let decisions = 0;
for (const line of turns) {
  const record = JSON.parse(line.slice(line.indexOf('SILENT_SEVEN ') + 'SILENT_SEVEN '.length));
  deepStrictEqual(Object.keys(record).sort(), ['choices', 'revision']);
  equal(record.revision, state.revision + 1, 'missing, reordered or duplicate turn');
  const {actors} = radioRules.status(state);
  deepStrictEqual(Object.keys(record.choices).sort(), [...actors].sort());
  state = radioRules.step(state, record.choices).state;
  decisions += actors.length;
  deepStrictEqual(radioRules.restore(radioRules.snapshot(state)), state);
}
equal(decisions, 12);
equal(radioRules.status(state).finished, true);
equal(Object.keys(state.result!.votes).length, 4);
console.log('PASS silent-seven replay', JSON.stringify({
  version: radioRules.rulesVersion, seed: state.seed, turns: state.revision,
  decisions, votes: Object.keys(state.result!.votes).length, outcome: state.result!.outcome,
}));
