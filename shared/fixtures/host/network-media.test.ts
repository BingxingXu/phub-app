import { afterEach, expect, test } from 'bun:test';
import { getHostCapabilitySDK } from '../../../sdk/miniapp/src/host';
import { encodeHostMediaSources, encodeNativeMedia, encodeDanmaku, authorizeVideo } from '../../../sdk/miniapp/src/host-video-web';
import example from './network-media.json';

const scope = globalThis as unknown as { NativeModules?: { MiniAppHost: Record<string, unknown> } };
afterEach(() => { delete scope.NativeModules; });
const sdk = getHostCapabilitySDK();
test('native comments carry only ordered bounded cues and never reset the source', () => {
  const row = {atMs: 122, text: '小映🙂', url:'not exposed'};
  expect(encodeDanmaku([row])).toBe('[{"atMs":122,"text":"小映🙂"}]');
  expect(encodeDanmaku(undefined)).toBeUndefined();
  expect(encodeDanmaku([])).toBe('[]');
  for (const invalid of [[row, {...row, atMs:1}], [{...row, atMs:0.1}], [{...row,atMs:-1}],
    [{...row, text:'a\nb'}], [{...row,text:'🙂'.repeat(51)}], Array(65).fill(row)]) {
    expect(encodeDanmaku(invalid)).toBe('[]');
  }
  expect(new TextEncoder().encode(encodeDanmaku(Array(64).fill({atMs:86400000,text:'字'.repeat(100)}))).length).toBeLessThan(32768);
});
type Callback = (raw: string) => void;
const reply = (payload: unknown) => (cb: Callback) => cb(JSON.stringify(payload));
const host = (methods: Record<string, unknown>) => { scope.NativeModules = { MiniAppHost: methods }; };

test('protected video support requires numeric version 1 on a native host', async () => {
  for (const version of [1, 2, true, '1', null, 0]) {
    const capabilities = {mediaDecrypt:version, clearKey:version};
    host({getVideoSupport:reply({ok:true, controlsVersion:1, capabilities})});
    expect((await sdk.video.getSupport()).capabilities).toEqual(
      version === 1 ? {mediaDecrypt:1, clearKey:1} : {},
    );
  }
  host({webPreview:true, getVideoSupport:reply({ok:true, controlsVersion:1, capabilities:{mediaDecrypt:1, clearKey:1}})});
  expect((await sdk.video.getSupport()).capabilities).toBeUndefined();
});

test('protected video requires a single authorized native MP4 and never falls back', () => {
  const clearKey = {kid:'A'.repeat(32), key:'b'.repeat(32)};
  const props = {type:'mp4' as const, clearKey};
  const support = {clearKey:1, mediaDecrypt:1} as const;
  expect(authorizeVideo(props, true, {clearKey:1})).toBe('clearKey');
  expect(authorizeVideo({type:'mp4', cencKey:clearKey.key}, true, {mediaDecrypt:1})).toBe('mediaDecrypt');
  expect(authorizeVideo({type:'hls'}, false)).toBeUndefined();
  for (const invalid of [
    {...props, cencKey:clearKey.key}, {...props, type:'hls'}, {...props, sources:[]},
    {...props, splitTracks:{}}, {...props, qualities:[]}, {...props, defaultQuality:'HD'},
    {...props, resolveQuality:()=>{}}, {...props, audioAnalysis:true},
    {...props, clearKey:null}, {...props, clearKey:{key:clearKey.key}},
    ...['', ' '.repeat(32), '0'.repeat(31), 'A'.repeat(33), 'g'.repeat(32), clearKey.key+'\n', 1, null].flatMap(value => [
      {type:'mp4', cencKey:value}, {...props, clearKey:{...clearKey, key:value}},
      {...props, clearKey:{...clearKey, kid:value}},
    ]),
  ]) {
    expect(() => authorizeVideo(invalid as typeof props, true, support)).toThrow(/无效的授权视频参数/);
  }
  expect(() => authorizeVideo(props, false, support)).toThrow(/不支持/);
  expect(() => authorizeVideo(props, true)).toThrow(/不支持/);
  expect(() => authorizeVideo(props, true, {mediaDecrypt:1})).toThrow(/不支持/);
  expect(() => authorizeVideo({type:'mp4', cencKey:clearKey.key}, true, {clearKey:1})).toThrow(/不支持/);
});

test('capability versions are explicit, old single-origin sessions and video remain unchanged', async () => {
  host({
    authorizeService: (_:string, cb:Callback) => reply({ok:true,origin:example.open.url})(cb),
    getVideoSupport: reply({ok:true,controlsVersion:1}),
  });
  expect((await sdk.network.createSession(example.open.url)).id).toBe(example.open.url);
  expect(await sdk.video.getSupport()).toEqual({controlsVersion:1});
  await expect(sdk.network.createSession(example.open.url, example.open.options)).rejects.toMatchObject({code:'unavailable'});
  host({getNetworkSupport:reply({ok:true,capabilities:{networkGroups:true,mediaHeaders:2,other:1}})});
  expect(await sdk.network.getSupport()).toEqual({capabilities:{}});
  host({getVideoSupport:reply({...example.support,controlsVersion:1})});
  expect((await sdk.video.getSupport()).capabilities).toMatchObject(example.support.capabilities);
});

test('unavailable in web preview and on hosts lacking secure persistence', async () => {
  let opened = false;
  const methods = {createNetworkSession: () => { opened = true; throw Error('unexpected'); }};
  for (const bridge of [
    {...methods,webPreview:true,getNetworkSupport:reply(example.support)},
    {...methods,getNetworkSupport:reply({ok:true, capabilities:{networkGroups:1}})},
  ]) {
    host(bridge);
    await expect(sdk.network.createSession(example.open.url, example.open.options)).rejects.toMatchObject({code:'unavailable'});
  }
  expect(opened).toBe(false);
  expect(() => encodeHostMediaSources(example.sources,example.sources[0].src,'mp4',undefined)).toThrow();
});

test('grouped session binds an opaque handle, reduces status-only replies and rejects a late response after clear', async () => {
  let complete!: Callback;
  const calls: unknown[] = [];
  host({
    getNetworkSupport:reply(example.support),
    createNetworkSession:(url:string, raw:string, cb:Callback) => {
      calls.push({url,options:JSON.parse(raw)}); reply(example.session)(cb);
    },
    requestWithOptions:(_:string, raw:string, cb:Callback) => {
      const options = JSON.parse(raw);
      calls.push(options.sessionId);
      if (options.responseType !== 'status') { complete = cb; return; }
      reply({...example.status.response,headers:{'Set-Cookie':'private'},body:'{"code":0,"refresh_token":"secret","data":{"code":1,"url":"private"}}'})(cb);
    },
    clearNetworkSession:(id:string,cb:Callback) => {calls.push(id);reply(example.revoke.response)(cb);},
  });
  const session = await sdk.network.createSession(example.open.url, example.open.options);
  expect(session.id).toBe(example.session.sessionId);
  const response = await session.request(example.open.url,{responseType:'status',sessionId:'other'});
  expect(response).toEqual({status:200,body:example.status.response.body});
  const pending = session.request('https://api.example.com/');
  await session.clear();
  complete(JSON.stringify(example.status.response));
  await expect(pending).rejects.toMatchObject({code:'closed'});
  await expect(session.request(example.open.url)).rejects.toMatchObject({code:'closed'});
  expect(calls).toEqual([example.open,session.id,session.id,session.id]);
});

test('reject invalid session handles, non-HTTPS, raw Cookie headers and malformed status', async () => {
  host({
    getNetworkSupport:reply(example.support),
    createNetworkSession:(_:string, _raw:string, cb:Callback) => reply({ok:true,sessionId:'task-handle'})(cb),
    requestWithOptions:(_:string, _raw:string, cb:Callback) => reply({ok:true,status:200,body:'{"code":"secret"}'})(cb),
  });
  await expect(sdk.network.createSession(example.open.url,example.open.options)).rejects.toMatchObject({code:'invalid_response'});
  await expect(sdk.network.createSession('http://login.example.com/',example.open.options)).rejects.toMatchObject({code:'invalid_url'});
  await expect(sdk.network.request(example.open.url,{headers:{cOoKie:'bad'},sessionId:example.session.sessionId})).rejects.toMatchObject({code:'invalid_value'});
  await expect(sdk.network.request(example.open.url,{responseType:'status',sessionId:example.session.sessionId}))
    .rejects.toMatchObject({code:'invalid_response'});
});

test('media requires MP4, matching primary and capabilities for every selected feature', () => {
  const primary = example.sources[0].src;
  const caps = {mediaHeaders:1,backupSources:1,networkGroups:1} as const;
  expect(JSON.parse(encodeHostMediaSources(example.sources,primary,'mp4',caps))).toEqual(example.sources);
  expect(() => encodeHostMediaSources(example.sources,primary,'hls',caps)).toThrow();
  expect(() => encodeHostMediaSources(example.sources,'https://other.example.org/','mp4',caps)).toThrow();
  expect(() => encodeHostMediaSources(example.sources,primary,'mp4',{mediaHeaders:1})).toThrow();
  for (const invalid of [
    {src:'http://cdn.example.org/a.mp4'}, {src:'https://user@cdn.example.org/a.mp4'},
    {src:'https://cdn.example.org:8443/a.mp4'}, {src:primary,sessionId:'task-handle'},
    {src:primary,headers:{Referer:'https://app.example.com/?token=bad'}},
    {src:primary,headers:{'User-Agent':'ua\nCookie: secret'}},
    {src:primary,headers:{Cookie:'forbidden'}}, {src:primary,extra:'bad'},
  ]) {
    expect(() => encodeHostMediaSources([invalid] as any,invalid.src,'mp4',caps)).toThrow();
  }
});

test('a revoked native grant stops requests and cannot silently fall back to a plain session', async () => {
  let legacy = false;
  host({
    getNetworkSupport: reply(example.support),
    createNetworkSession: (_: string, raw: string, cb: Callback) => {
      expect(JSON.parse(raw)).toEqual({group:'account',persist:false});
      reply(example.session)(cb);
    },
    authorizeService: () => {legacy = true; throw Error('unexpected');},
    requestWithOptions: (_: string, _raw: string, cb: Callback) => reply(example.failure)(cb),
  });
  const session = await sdk.network.createSession(example.open.url,{group:'account'});
  await expect(session.request(example.open.url)).rejects.toMatchObject({code:example.failure.error.code});
  expect(legacy).toBe(false);
});

test('never forward Set-Cookie or Set-Cookie2 headers from an old host to SDK consumers', async () => {
  host({request: (_:string, cb:Callback) => reply({
    ok:true, status:200, body:'ok', headers:{'Set-Cookie':'private','SET-cookie2':'private',etag:'public'},
  })(cb)});
  expect((await sdk.network.request(example.open.url)).headers).toEqual({etag:'public'});
});

test('Lynx native proxy accepts any key for the in operator', async () => {
  host(new Proxy({
    getNetworkSupport: reply(example.support),
    getVideoSupport: reply({...example.support, controlsVersion:1}),
  }, { has: () => true, get: (obj, key) => Reflect.get(obj, key) ?? (() => {}) }));
  expect((await sdk.video.getSupport()).capabilities).toMatchObject(example.support.capabilities);
  expect((await sdk.network.getSupport()).capabilities).toMatchObject(example.support.capabilities);
});

test('progressive tracks are atomic, version gated and independent of backup selection', async () => {
  const {splitTracks} = example;
  const src = splitTracks.videoSrc.src;
  const capabilities = {splitTracks:1, mediaHeaders:1} as const;
  host({getVideoSupport:reply({ok:true, controlsVersion:1, capabilities})});
  const support = await sdk.video.getSupport();
  const payload = encodeNativeMedia({src, type:'mp4', splitTracks}, support.capabilities);
  expect(payload.mediaSources).toBeUndefined();
  expect(JSON.parse(payload.mediaTracks!)).toEqual(splitTracks);
  for (const options of [undefined, {mediaHeaders:1 as const}, {splitTracks:1 as const}]) {
    expect(() => encodeNativeMedia({src, type:'mp4', splitTracks}, options)).toThrow();
  }
  expect(() => encodeNativeMedia({src, type:'mp4', sources:[{src}], splitTracks}, capabilities)).toThrow();
  expect(() => encodeNativeMedia({src, type:'hls', splitTracks}, capabilities)).toThrow();
  expect(() => encodeNativeMedia({src:src+'?other', type:'mp4', splitTracks}, capabilities)).toThrow();
  expect(encodeNativeMedia({src, type:'mp4'}, undefined)).toEqual({});
  expect(encodeNativeMedia({src:'https://cdn.example.org/playlist.m3u8', type:'hls'}, undefined)).toEqual({});
});

test('rejects invalid tracks, manifests, credentials and missing authorization on either leg', () => {
  const {videoSrc, audioSrc} = example.splitTracks;
  const caps = {splitTracks:1,mediaHeaders:1} as const;
  for (const bad of [
    {}, {src:'http://cdn.example.org/clip.m4s'}, {src:'https://cdn.example.org/clip.mpd?x=1'},
    {src:'https://cdn.example.org/a.M3U8'}, {src:'https://account@cdn.example.org/sound.m4a'},
    {...audioSrc,headers:{Cookie:'bad'}}, {...audioSrc, sessionId:example.session.sessionId},
  ]) {
    for (const tracks of [{videoSrc, audioSrc:bad}, {videoSrc:bad, audioSrc}]) {
      expect(() => encodeNativeMedia({src:videoSrc.src,type:'mp4',splitTracks:tracks as any},caps)).toThrow();
    }
  }
  expect(() => encodeNativeMedia({src:videoSrc.src,type:'mp4',splitTracks:{videoSrc,audioSrc:videoSrc}},caps)).toThrow();
});

test('playbackId is validated and carried with both combined and split sources', () => {
  const {splitTracks, sources} = example;
  const caps = {splitTracks:1, mediaHeaders:1, backupSources:1} as const;
  const input = {src:splitTracks.videoSrc.src, type:'mp4', splitTracks} as const;
  const playbackId = 'clip-23/episode-5';
  expect(encodeNativeMedia({...input,playbackId},caps).playbackId).toBe(playbackId);
  expect(encodeNativeMedia({src:sources[0].src,type:'mp4',sources,playbackId},caps).playbackId).toBe(playbackId);
  expect(encodeNativeMedia({...input,playbackId:'a'.repeat(128)},caps).playbackId?.length).toBe(128);
  for (const invalid of ['', '  ', 'before\nafter', '\u0000', 'a'.repeat(129), '🍎'.repeat(65)]) {
    expect(() => encodeNativeMedia({...input,playbackId:invalid},caps)).toThrow();
  }
});

test('ClearKey quality requires capability and resolves one independent authorization per choice', async () => {
  const { encodeQualityMenu, resolveQualitySource } = await import('../../../sdk/miniapp/src/host-video-web');
  const pair = { kid:'a'.repeat(32), key:'b'.repeat(32) };
  const other = { kid:'c'.repeat(32), key:'d'.repeat(32) };
  const src = 'https://example.org/sd.mp4';
  const hd = 'https://example.org/hd.mp4';
  const choices = [{id:'sd',label:'360P',src},{id:'hd',label:'720P'}];
  const support = {clearKey:1,clearKeyQuality:1} as const;
  const resolve = async (id: string) => id === 'hd' ? {src:hd, clearKey:other} : {src,clearKey:pair};
  const props = {type:'mp4' as const,clearKey:pair,qualities:choices,defaultQuality:'sd',resolveQuality:resolve};
  expect(authorizeVideo(props, true, support)).toBe('clearKey');
  expect(() => authorizeVideo(props, true, {clearKey:1})).toThrow();
  expect(() => authorizeVideo({...props,resolveQuality:undefined},true,support)).toThrow();
  expect(() => authorizeVideo({...props,audioAnalysis:true},true,support)).toThrow();
  const malformed = {...choices[0],clearKey:pair};
  expect(() => authorizeVideo({...props,qualities:[malformed]},true,support)).toThrow();
  const menu = encodeQualityMenu(choices, 'sd', src, true);
  expect(menu).not.toContain(pair.key);
  expect(menu).not.toContain(src);
  expect(await resolveQualitySource('hd',choices,resolve,support,true)).toEqual({src:hd,clearKey:other});
  expect(await resolveQualitySource('sd',choices,resolve,support,true)).toEqual({src,clearKey:pair});
  for (const item of [{src:hd},{src:hd,clearKey:{...other,kid:''}},{src:hd,clearKey:pair,sources:[]},
      {src:'http://example.org/a',clearKey:pair}]) {
    await expect(resolveQualitySource('hd',choices,()=>item,support,true)).rejects.toThrow();
  }
  await expect(resolveQualitySource('hd',choices,resolve,support,false)).rejects.toThrow();
});
