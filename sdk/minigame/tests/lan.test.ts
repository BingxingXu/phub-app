import { test, expect } from 'bun:test';
import { startTT, type MiniGameGlobals } from '../src/tt';
import type { GameMessage, HostMessage } from '../src/runtime';

test('local rooms use the session port, support old hosts and stop on hide', () => {
  for (const enabled of [false, true]) {
    const page = Object.assign(new EventTarget(), { innerWidth: 360, innerHeight: 640 });
    Object.assign(globalThis, { window: page });
    const sent: GameMessage[] = [];
    let receive!: (msg: HostMessage) => void;
    const {session} = startTT({
      resourceBase:'https://game.invalid/', initialStorage:{}, lanV1:enabled,
      post: m => sent.push(m), onMessage(fn) { receive = fn; return () => {}; },
    });
    try {
      const lan = (window as unknown as MiniGameGlobals).phub.lan;
      expect(lan.available).toBe(enabled);
      expect(lan.host()).toBe(enabled);
      if (!enabled) { expect(sent).toEqual([]); continue; }
      const events: string[] = [];
      const off = lan.onEvent(m => events.push(m.event + '/' + m.value));
      for (const ip of ['127.0.0.1','8.8.8.8','100.63.0.1','10.00.1.1','172.32.1.1','10.0.0.1:8'])
        expect(lan.join(ip)).toBe(false);
      expect(lan.join('100.72.0.1')).toBe(true);
      for (const data of ['','字'.repeat(321),'x\0y','\ud800']) expect(lan.send(data)).toBe(false);
      expect(lan.send('海')).toBe(true);
      expect(sent).toEqual([{type:'lan',op:'host',value:''},{type:'lan',op:'join',value:'100.72.0.1'},
        {type:'lan',op:'data',value:'海'}]);
      receive({type:'lan',event:'data',value:'船'});
      session.hide();
      expect(lan.browse()).toBe(false);
      receive({type:'lan',event:'data',value:'old'});
      session.show();
      off();
      receive({type:'lan',event:'data',value:'old'});
      lan.host();
      lan.close();
      lan.host();
      receive({type:'lan',event:'closed',value:'self'});
      receive({type:'lan',event:'connected',value:'host'});
      expect(lan.send('restart')).toBe(true);
      session.destroy();
      expect(lan.host()).toBe(false);
      expect(events).toEqual(['data/船','closed/hidden']);
    } finally {
      session.destroy();
      Reflect.deleteProperty(globalThis,'window');
    }
  }
});
