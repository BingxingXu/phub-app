import { expect, test } from 'bun:test';
import { gameEvents } from '../src/game-events';

const play = {
  phase: 'play' as const,
  turn: 1,
  round: 1,
  summary: '玩家完成一回合',
};

test('late snapshot after close is ignored and only public facts leave the game', () => {
  const sent: any[] = [];
  const events = gameEvents('none', (message) => sent.push(message));
  events.api.emit('exec', play);
  for (const summary of [null, {}, 'a'.repeat(97), '玩家\n结束', '隐藏\u202e', '手牌:6,5']) {
    events.api.emit('move', { ...play, summary });
  }
  events.api.emit('move', { ...play, phase: 'end', summary: '' });
  events.api.snapshot({ ...play, hand: [1, 2], draw: 4 } as any);
  events.api.emit('move', play);
  events.api.snapshot({ ...play, turn: 0 });
  events.close();
  events.api.snapshot({ ...play, turn: 2 });
  expect(sent).toEqual([{ type: 'snapshot', state: play }]);
});

test('silent turns advance once, and settlement seals the round', () => {
  const sent: unknown[] = [];
  const events = gameEvents('none', (event) => sent.push(event.state));
  const silent = { ...play, summary: '' };
  const end = { ...play, phase: 'end' as const, turn: 2, summary: '本局计分 南家3分，北家4分' };
  events.api.snapshot(silent);
  events.api.emit('move', play);
  events.api.emit('move', { ...end, private: 'ignored' });
  events.api.snapshot({ ...play, turn: 3 });
  events.api.snapshot({ ...play, round: 2, turn: 0 });
  expect(sent).toEqual([silent, end, { ...play, round: 2, turn: 0 }]);
});

test('one action after three hide/show cycles, score profile exposes no arbitrary fields', () => {
  const sent: any[] = [];
  const events = gameEvents('phaser', (message) => sent.push(message));
  for (let i = 0; i < 3; i++) {
    events.visibility(false);
    events.api.emit('score', { round: 1, score: 1 });
    events.visibility(true);
  }
  events.api.snapshot(play);
  events.api.emit('score', { round: 1, score: 2, players: 2, hand: [1] });
  events.api.emit('score', { round: 1, score: 2 });
  events.api.emit('score', { round: 1, score: 1 });
  events.api.emit('settlement', { round: 1, score: 3, result: 'secret' });
  expect(sent).toEqual([
    { type: 'event', name: 'score', state: { phase: 'play', round: 1, score: 2 } },
    { type: 'event', name: 'settlement', state: { phase: 'end', round: 1, score: 3 } },
  ]);
});
