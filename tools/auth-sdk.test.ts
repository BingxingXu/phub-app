import { expect, test } from 'bun:test';
import { getHostCapabilitySDK } from '../sdk/miniapp/src/host';

test('Lynx auth checks support, binds scopes and projects only the documented fields', async () => {
  const before = Reflect.get(globalThis, 'NativeModules');
  const beforeLynx = Reflect.get(globalThis, 'lynx');
  const sdk = getHostCapabilitySDK().auth;
  const calls: unknown[] = [];
  try {
    Reflect.set(globalThis, 'NativeModules', {});
    await expect(sdk.login()).rejects.toMatchObject({ code: 'unsupported' });
    // Some older native module proxies return a no-op function for unknown method names.
    Reflect.set(globalThis, 'lynx', {__globalProps:{}});
    Reflect.set(globalThis, 'NativeModules', {MiniAppHost: new Proxy({}, {get: () => () => {}})});
    await expect(sdk.login()).rejects.toMatchObject({code:'unsupported'});
    Reflect.set(globalThis, 'lynx', {__globalProps:{authV1:true}});
    Reflect.set(globalThis, 'NativeModules', { MiniAppHost: {
      auth(request: string, reply: (result: string) => void) {
        const input = JSON.parse(request);
        calls.push(input);
        reply(JSON.stringify({
          ok: true, access_token: 'private', userId: 'global', appId: 'foo', installation: 'secret',
          openId: 'open_abc', authCode: 'one-time', expiresIn: 300, authSuccessScopes: input.scopes ?? ['auth_phone'],
          authErrorScopes: [], nickname: 'N', avatarUrl: '', anonymousId: 'app-guest',
          granted: ['auth_base'], valid: true,
        }));
      },
    } });
    expect(await sdk.signIn()).toEqual({openId:'open_abc', authSuccessScopes:['auth_base'], authErrorScopes:[]});
    expect(await sdk.login()).toEqual({
      authCode: 'one-time', expiresIn: 300, authSuccessScopes: ['auth_base'], authErrorScopes: [],
    });
    const args = { scopes: ['auth_user'] as const, appId: 'foreign', releaseId: 'stolen' };
    await sdk.getAuthCode(args);
    expect(await sdk.getPhoneNumber()).toEqual({
      authCode: 'one-time', expiresIn: 300, authSuccessScopes: ['auth_phone'], authErrorScopes: [],
    });
    expect(await sdk.getUserInfo()).toEqual({ nickname: 'N', avatarUrl: '' });
    expect(await sdk.getAnonymousId()).toEqual({ anonymousId: 'app-guest' });
    expect(await sdk.checkSession()).toEqual({ valid: true });
    expect(await sdk.getSetting()).toEqual({ granted: ['auth_base'] });
    expect(await sdk.openSetting()).toEqual({ granted: ['auth_base'] });
    expect(await sdk.revoke('auth_user')).toEqual({ granted: ['auth_base'] });
    expect(await sdk.logout()).toBeUndefined();
    expect(calls).toEqual([
      { op: 'signIn', scopes: ['auth_base'] },
      { op: 'authorize', scopes: ['auth_base'] },
      { op: 'authorize', scopes: ['auth_base', 'auth_user'] },
      { op: 'getPhoneNumber' }, { op: 'getUserInfo' }, { op: 'getAnonymousId' },
      { op: 'checkSession' }, { op: 'getSetting' }, { op: 'openSetting' },
      { op: 'revoke', scope: 'auth_user' }, { op: 'logout' },
    ]);
    await expect(sdk.getAuthCode({scopes: []})).rejects.toMatchObject({code: 'invalid_scope'});
    await expect(sdk.getAuthCode({scopes: ['auth_phone','auth_base']})).rejects.toMatchObject({code: 'invalid_scope'});
    await expect(sdk.revoke('unknown' as never)).rejects.toMatchObject({code: 'invalid_scope'});
    expect(calls).toHaveLength(11);
  } finally {
    if (beforeLynx === undefined) Reflect.deleteProperty(globalThis,'lynx');
    else Reflect.set(globalThis,'lynx',beforeLynx);
    if (before === undefined) Reflect.deleteProperty(globalThis, 'NativeModules');
    else Reflect.set(globalThis, 'NativeModules', before);
  }
});

test('hosted login needs no credentials and never returns unapproved fields', async () => {
  const {createHostAuth} = await import('../shared/contracts/auth');
  const calls: unknown[] = [];
  const data = {
    openId: 'open_abc', access_token: 'hidden', userId:'hidden', authCode:'hidden',
    nickname:'N', avatarUrl:'', authSuccessScopes:['auth_base'], authErrorScopes: [] as string[],
  };
  const auth = createHostAuth(async request => { calls.push(request); return data; }, () => () => {});
  expect(await auth.signIn()).toEqual({
    openId:'open_abc', authSuccessScopes:['auth_base'], authErrorScopes:[],
  });
  const args = {scopes:['auth_user'] as const, appId:'injected', releaseId:'injected'};
  data.authErrorScopes.push('auth_user');
  expect(await auth.signIn(args)).not.toHaveProperty('nickname');
  data.authErrorScopes = [];
  data.authSuccessScopes.push('auth_user');
  expect(await auth.signIn(args)).toEqual({
    openId:'open_abc', nickname:'N', avatarUrl:'', authSuccessScopes:['auth_base','auth_user'], authErrorScopes:[],
  });
  expect(calls).toEqual([{op:'signIn',scopes:['auth_base']}, ...Array(2).fill({op:'signIn',scopes:['auth_base','auth_user']})]);
  await expect(auth.signIn()).rejects.toMatchObject({code:'invalid_response'});
  data.openId='';
  await expect(auth.signIn(args)).rejects.toMatchObject({code:'invalid_response'});
  await expect(auth.signIn({scopes:['auth_phone'] as never})).rejects.toMatchObject({code:'invalid_scope'});
});
