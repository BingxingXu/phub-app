import { expect, test } from 'bun:test';
import { gameAuth } from '../src/game-auth';
import type { GameMessage } from '../src/runtime';

test('WebView auth is an opt-in capability with correlated replies, change events and cancellation', async () => {
  const sent: GameMessage[] = [];
  const port = {
    resourceBase: '/', initialStorage: {}, post: (m: GameMessage) => sent.push(m),
    onMessage: () => () => {},
  };
  const legacy = gameAuth(port, () => true);
  await expect(legacy.api.login()).rejects.toMatchObject({ code: 'unsupported' });
  expect(sent).toEqual([]);
  const client = gameAuth({...port, authV1: true}, () => true);
  const events: unknown[] = [];
  const off = client.api.onAuthStateChange(change => events.push(change));
  client.change('grants_changed');
  off();
  client.change('account_changed');
  expect(events).toEqual([{type: 'grants_changed'}]);
  const guest = client.api.getAnonymousId();
  const pending = client.api.getUserInfo();
  const denied = client.api.getPhoneNumber();
  expect(sent[0]).toEqual({type: 'auth', id: 1, request: {op: 'getAnonymousId'}});
  client.receive(3, {ok:false, error:{code:'permission_denied', message:'No'}});
  await expect(denied).rejects.toMatchObject({code:'permission_denied'});
  client.receive(1, {ok:true, anonymousId:'guest', accessToken:'private'});
  expect(await guest).toEqual({anonymousId:'guest'});
  client.destroy();
  client.receive(2, {ok:true, nickname:'late', avatarUrl:''});
  await expect(pending).rejects.toMatchObject({code:'closed'});
  await expect(client.api.login()).rejects.toMatchObject({code:'closed'});
});

test('game exchange sends only a code and accepts only a developer JSON object', async () => {
  const messages: GameMessage[] = [];
  const client = gameAuth({
    resourceBase: '/', initialStorage: {}, post: m => messages.push(m), onMessage: () => () => {}, authV1: true,
  }, () => true);
  const input = {authCode:'valid-code', url:'https://foreign.invalid', body:'private'};
  const result = client.api.exchangeCode(input);
  expect(messages).toEqual([{type:'auth', id:1, request:{op:'exchangeCode', authCode:'valid-code'}}]);
  client.receive(1, {ok:true, json:'{"player":"demo"}'});
  expect(await result).toEqual({player:'demo'});
  const bad = client.api.exchangeCode(input);
  client.receive(2, {ok:true, json:'[1,2]'});
  await expect(bad).rejects.toMatchObject({code:'invalid_response'});
  await expect(client.api.exchangeCode({authCode:'bad#'})).rejects.toMatchObject({code:'invalid_code'});
  expect(messages).toHaveLength(2);
});

test('hosted sign-in uses the game bridge without a developer exchange', async () => {
  const sent: GameMessage[] = [];
  const client = gameAuth({
    resourceBase: '/', initialStorage: {}, post: m => sent.push(m), onMessage: () => () => {}, authV1: true,
  }, () => true);
  const pending = client.api.signIn();
  expect(sent).toEqual([{type:'auth', id:1, request:{op:'signIn', scopes:['auth_base']}}]);
  client.receive(1, {ok:true, openId:'open_game', authSuccessScopes:['auth_base'], authErrorScopes:[], refreshToken:'private'});
  expect(await pending).toEqual({openId:'open_game', authSuccessScopes:['auth_base'], authErrorScopes:[]});
});
