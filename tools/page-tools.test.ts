import {expect, test} from 'bun:test'
import {registerPageTools} from '../sdk/miniapp/src/host'

test('a replaced page tool cannot resolve, receive events or unregister its successor', async () => {
  const previous = new Map(['lynx', 'NativeModules'].map(key => [key, Reflect.get(globalThis, key)]))
  type Listener = (raw: string) => Promise<void>
  const listeners = new Set<Listener>()
  const emitter = {
    addListener(_: string, fn: Listener) { listeners.add(fn) },
    removeListener(_: string, fn: Listener) { listeners.delete(fn) },
  }
  const registrations: number[] = []
  const replies: string[] = []
  const called: string[] = []
  let release!: () => void
  const pending = new Promise<void>(resolve => { release = resolve })
  const dispatch = (id: string) => Promise.all([...listeners].map(fn =>
    fn(JSON.stringify({kind:'tool', id, name:'page.details', arguments:{}}))))
  Reflect.set(globalThis, 'lynx', {getJSModule: () => emitter})
  Reflect.set(globalThis, 'NativeModules', {MiniAppHost: {
    pageCapability(op: string, raw: string, reply: (result: string)=>void) {
      const data = JSON.parse(raw)
      if (op === 'register') registrations.push(data.tools.length)
      else replies.push(data.id + ':' + data.result.owner)
      reply('{"ok":true,"active":true}')
    },
  }})
  const install = (owner: string) => registerPageTools([{
    name:'page.details', description:'Details', async run() {
      called.push(owner)
      if (owner === 'first') await pending
      return {owner}
    },
  }])
  const first = install('first')
  let second: ReturnType<typeof install> | undefined
  try {
    await first.ready
    const oldEvent = dispatch('old')
    second = install('second')
    await second.ready
    release()
    await oldEvent
    await dispatch('new')
    first.dispose()
    await dispatch('again')
    second.dispose()
    second.dispose()
    expect(called).toEqual(['first','second','second'])
    expect(replies).toEqual(['new:second','again:second'])
    expect(registrations).toEqual([1,1,0])
    expect(listeners.size).toBe(0)
  } finally {
    first.dispose()
    second?.dispose()
    for (const [key,value] of previous) {
      if (value === undefined) Reflect.deleteProperty(globalThis,key)
      else Reflect.set(globalThis,key,value)
    }
  }
})
