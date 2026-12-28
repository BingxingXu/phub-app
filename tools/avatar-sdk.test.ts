import { expect, test } from 'bun:test';
import { getHostCapabilitySDK } from '../sdk/miniapp/src/host';

test('Lynx avatar uses MiniAppHost without exposing sessions or arbitrary commands', async () => {
  const previous = Reflect.get(globalThis, 'NativeModules');
  const sdk = getHostCapabilitySDK().avatar;
  try {
    Reflect.set(globalThis, 'NativeModules', {});
    expect((await sdk.getState()).status).toBe('unavailable');
    const sent: string[][] = [];
    Reflect.set(globalThis, 'NativeModules', { MiniAppHost: {
      avatar(method: string, name: string, reply: (json: string) => void) {
        sent.push([method,name]);
        reply(JSON.stringify({ok:true, status:'ok', motions:['tilt'], expressions:['neutral'], sessionId:'private'}));
      },
    } });
    expect(await sdk.getState()).toEqual({status:'ok', motions:['tilt'], expressions:['neutral']});
    await sdk.playMotion('tilt');
    await sdk.setExpression('neutral');
    expect(sent).toEqual([['getState',''],['playMotion','tilt'],['setExpression','neutral']]);
  } finally {
    if (previous === undefined) Reflect.deleteProperty(globalThis,'NativeModules');
    else Reflect.set(globalThis,'NativeModules',previous);
  }
});
