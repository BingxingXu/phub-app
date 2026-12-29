import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';

const source = readFileSync(new URL('../js/host.js', import.meta.url), 'utf8');

function boot(config = {}) {
  const sent = [];
  const root = {
    innerWidth: 800,
    innerHeight: 400,
    setTimeout,
    clearTimeout,
    __phBoot: JSON.stringify(config),
    __phEmit(type, json) { sent.push({ type, ...JSON.parse(json) }); },
  };
  runInNewContext(source, root);
  assert.equal(root.GameGlobal.tt, root.tt);
  return { ...root, sent, receive: (type, data = {}) => root.__phPost(type, JSON.stringify(data)) };
}

{
  const { phub: { game, agent }, tt, sent, receive } = boot({ storage: { key: 'secret' } });
  assert.equal(agent.supportsContext(), false);
  await assert.rejects(agent.emit('hello'), { code: 'unsupported' });
  assert.equal(tt.canIUse('setStorageSync'), false);
  assert.equal(tt.getStorageSync('key'), '');
  assert.throws(() => tt.setStorageSync('key', 1), /storage/);
  game.snapshot({ phase: 'play', score: 0, round: 1, hand: 'private' });
  game.emit('score', { score: -1, round: 1 });
  game.emit('move', { score: 1, round: 1 });
  game.emit('score', { score: 1, round: 1 });
  game.emit('score', { score: 0, round: 1 });
  game.emit('settlement', { score: 3, round: 1 });
  game.snapshot({ phase: 'end', score: 3, round: 1 });
  game.emit('settlement', { score: 3, round: 1 });
  receive('hide');
  game.snapshot({ phase: 'play', round: 2, score: 0 });
  receive('show');
  game.snapshot({ phase: 'play', round: 2, score: 0 });
  receive('destroy');
  game.emit('settlement', { score: 3, round: 2 });
  assert.deepEqual(sent, [
    { type: 'snapshot', state: { phase: 'play', round: 1, score: 0 } },
    { type: 'event', name: 'score', state: { phase: 'play', round: 1, score: 1 } },
    { type: 'event', name: 'settlement', state: { phase: 'end', round: 1, score: 3 } },
    { type: 'snapshot', state: { phase: 'play', round: 2, score: 0 } },
  ]);
}

{
  const { tt, receive, sent } = boot({ safeTop: 20, storageGranted: true, storage: { save: { best: 2 } } });
  assert.equal(tt.getSystemInfoSync().safeArea.height, 380);
  const saved = tt.getStorageSync('save');
  saved.best++;
  assert.equal(tt.getStorageSync('save').best, 2);
  assert.throws(() => tt.setStorageSync('save', '星'.repeat(22000)), /quota/);
  const autosave = () => tt.setStorageSync('save', saved);
  let resumes = 0;
  tt.onHide(autosave);
  tt.onShow(() => resumes++);
  receive('hide');
  receive('hide');
  receive('show');
  receive('show');
  tt.offHide(autosave);
  tt.offShow();
  receive('hide');
  receive('show');
  assert.equal(resumes, 1);
  saved.best++;
  assert.equal(tt.getStorageSync('save').best, 3);
  tt.removeStorageSync('save');
  tt.removeStorageSync('save');
  receive('destroy');
  tt.setStorageSync('save', 7);
  assert.deepEqual(sent, [
    { type: 'storage', revision: 1, json: '{"save":{"best":3}}' },
    { type: 'storage', revision: 2, json: '{}' },
  ]);
}

{
  const { tt, sent } = boot({ storageGranted: true });
  const exact = '🌟'.repeat((65536 - 8) / 4);
  tt.setStorageSync('x', exact);
  assert.equal(Buffer.byteLength(sent[0].json), 65536);
  assert.throws(() => tt.setStorageSync('x', exact + 'a'), /quota/);
  assert.equal(tt.getStorageSync('x'), exact);
  assert.equal(sent.length, 1);
}

{
  const { phub: { agent }, sent, receive } = boot({ agentContext: true });
  assert.equal(agent.supportsContext(), true);
  const update = agent.updateContext({ round: 1 });
  const result = agent.emit('win', { context: { score: 3 }, silent: false });
  assert.deepEqual(sent, [
    { type: 'agentContext', v: 1, id: 1, op: 'updateContext', data: { round: 1 } },
    { type: 'agentContext', v: 1, id: 2, op: 'emit', data: { event: 'win', context: { score: 3 }, silent: false } },
  ]);
  receive('agentResult', { id: 2, ok: true, status: 'accepted' });
  receive('agentResult', { id: 1, ok: false, error: { code: 'closed', message: 'expired' } });
  assert.equal((await result).status, 'accepted');
  await assert.rejects(update, { code: 'closed' });
  const pending = agent.emit('next');
  receive('hide');
  await assert.rejects(pending, { code: 'closed' });
  await assert.rejects(agent.updateContext({}), { code: 'closed' });
  receive('agentResult', { id: 3, ok: true, status: 'accepted' });
  assert.equal(sent.length, 3);
}
{
  const { phub: { game, agent }, sent, receive } = boot({recentProgressV1: true});
  receive('hide');
  game.ready();
  receive('show');
  game.ready();
  game.ready();
  assert.deepEqual(sent, [{type: 'ready'}]);
  assert.equal(agent.supportsContext(), false);
  for (const value of [{current:2,total:1}, {percent:1.5}, {percent:1,private:'x'},
                       {clear:1}, {total:2147483648,current:0}, {percent:true}, null]) {
    await assert.rejects(agent.setRecentProgress(value), {code:'invalid_argument'});
  }
  const update = agent.setRecentProgress({current:0,total:9});
  assert.deepEqual(sent[1], {type:'recentProgress', frame:'r0/9', id:1});
  receive('agentResult',{id:1,ok:true});
  await update;
  const clear = agent.setRecentProgress({clear:true});
  assert.deepEqual(sent[2], {type:'recentProgress', frame:'c', id:2});
  receive('hide');
  await assert.rejects(clear, {code:'closed'});
}
{
  const { phub: { agent }, sent, receive } = boot({agentContext:true});
  const receipt = agent.setRecentProgress({percent:0});
  assert.deepEqual(sent, [{type:'agentContext',v:1,id:1,op:'setRecentProgress',data:{percent:0}}]);
  receive('agentResult',{id:1,ok:true});
  await receipt;
  await assert.rejects(boot().phub.agent.setRecentProgress({percent:1}), {code:'unsupported'});
}
console.log('Phaser host event, storage, lifecycle and AgentContext tests passed');

{
  const {tt,receive}=boot({responsive:true,windowWidth:900,windowHeight:1500});
  const events=[];
  assert.equal(tt.getSystemInfoSync().windowHeight,1500);
  tt.onWindowResize(({windowWidth,windowHeight})=>events.push([windowWidth,windowHeight]));
  receive('viewport',{width:1500,height:900});
  receive('viewport',{width:1500,height:900});
  receive('viewport',{width:-1,height:1});
  assert.equal(tt.getSystemInfoSync().safeArea.width,1500);
  assert.equal(tt.getSystemInfoSync().screenHeight,900);
  tt.offWindowResize();
  receive('viewport',{width:900,height:1500});
  assert.deepEqual(events,[[1500,900]]);
  const legacy=boot();
  legacy.receive('viewport',{width:330,height:666});
  assert.equal(legacy.tt.getSystemInfoSync().windowWidth,800);
}

{
  assert.equal(boot().phub.lan.available, false);
  assert.equal(boot().phub.lan.host(), false);
  const { phub: {lan}, sent, receive } = boot({lanV1:true});
  const events = [];
  const off = lan.onEvent(({ event, value }) => events.push([event, value]));
  assert.equal(lan.available, true);
  for (const ip of ['8.8.8.8','localhost','100.128.1.1','10.0.0.1:80','10.0.0.01','127.0.0.1'])
    assert.equal(lan.join(ip), false);
  assert.equal(lan.browse(), true);
  receive('lan', {event:'room',value:'100.72.0.1'});
  assert.equal(lan.join('100.72.0.1'), true);
  for (const body of ['','字'.repeat(321),'x\0y','\ud800',null])
    assert.equal(lan.send(body), false);
  assert.equal(lan.send('🍎'.repeat(240)), true);
  assert.deepEqual(sent.map(m=>[m.type,m.op]), [['lan','scan'],['lan','join'],['lan','data']]);
  receive('hide');
  assert.equal(lan.host(), false);
  receive('lan', {event:'data', value:'old'});
  receive('show');
  receive('lan', {event:'error', value:'denied'});
  off();
  receive('lan', {event:'data', value:'old'});
  receive('destroy');
  assert.equal(lan.host(), false);
  assert.deepEqual(events, [['room','100.72.0.1'],['closed','hidden'],['error','denied']]);
}

{
  const { phub: {lan}, receive } = boot({lanV1:true});
  lan.host();
  lan.close();
  lan.browse();
  receive('lan', {event:'closed',value:'self'});
  lan.join('192.168.1.2');
  receive('lan', {event:'connected',value:'guest'});
  assert.equal(lan.send('start'), true);
  lan.close();
  lan.host();
  receive('lan', {event:'closed',value:'self'});
  receive('lan', {event:'connected',value:'host'});
  assert.equal(lan.send('restart'), true);
}
