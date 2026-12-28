// Only used by the signed integration target. The production scene is never replaced.
import {useEffect} from '@lynx-js/react';
import {getHostCapabilitySDK} from './host';
import {advance, recoverGame} from './agent-game';
import {sameJSON} from './host-agent';
import {radioRules} from './game/rules';
import {sessionSpec} from './game/session';

export function App() {
  useEffect(() => {
    'background only';
    const test = NativeModules.MiniAppHost as unknown as {sevenResult(value: string): void};
    let phase = 'open';
    async function run() {
      const {agent} = getHostCapabilitySDK();
      const spec = sessionSpec('watch');
      const play = spec.seats.some(seat => seat.controller === 'human');
      let session = await agent.createSession(spec);
      let state = radioRules.reset(spec.seed);
      let ballotProgress = false;
      for (let revision = 0; revision < 9; ++revision) {
        if (revision === 4) {
          phase = 'pause';
          const saved = radioRules.snapshot(state);
          const records = session.records;
          await session.pause();
          phase = 'resume';
          session = await agent.resumeSession();
          state = recoverGame(radioRules, session);
          if (!sameJSON(session.spec, spec) || !sameJSON(records, session.records) ||
              !sameJSON(saved, radioRules.snapshot(state))) throw Error('resume');
        }
        phase = 'turn-' + (revision + 1);
        const {actors, finished} = radioRules.status(state);
        if (session.revision !== revision || finished ||
            actors.length !== (revision === 8 ? 4 : 1)) throw Error('turn');
        const option = play && actors.length === 1 && actors[0] === 'D'
          ? radioRules.legalActions(state, 'D')[0] : undefined;
        const detective = option ? {actionId: option.id, lineId: option.lineIds![0]} : undefined;
        state = await advance(radioRules, state, session, detective, progress => {
          if (revision === 8 && progress.total === 4 && progress.received > 0 && progress.received < 4) {
            ballotProgress = true;
          }
        });
        if (session.revision !== revision + 1 || state.revision !== revision + 1) throw Error('commit');
      }
      phase = 'ballot';
      const vote = session.records[8];
      if (!state.result || !ballotProgress || Object.keys(vote.choices).length !== 4 ||
          !Object.entries(state.result.votes).every(([seat, target]) =>
            vote.choices[seat]?.actionId === 'vote:' + target)) throw Error('sealed');
      if (play && vote.choices.D.actionId !== 'vote:B') throw Error('ballot');
      phase = 'replay';
      const replay = recoverGame(radioRules, session);
      if (!sameJSON(replay.result, state.result)) throw Error('replay');
      phase = 'finish';
      const receipt = await session.finish(state.result);
      if (receipt.revision !== 9) throw Error('finish');
      test.sevenResult('complete');
    }
    void run().catch(() => test.sevenResult(phase));
  }, []);
  return <view><text>Silent Seven SDK test</text></view>;
}
