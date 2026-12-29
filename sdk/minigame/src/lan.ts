import type { HostPort } from './runtime';

export type LanCommand = { op: 'host' | 'scan' | 'join' | 'data' | 'close'; value: string };
export type LanEvent = { event: 'address' | 'room' | 'connected' | 'data' | 'closed' | 'error'; value: string };
export type LocalRoom = ReturnType<typeof localRoom>['api'];

// Keep in sync with the QuickJS implementation in phaser-runtime/js/host.js.
// Native host code rechecks these limits and owns the consent decision.
function localAddress(ip: string) {
  if (typeof ip !== 'string' || ip.length > 15) return false;
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.join('.') !== ip || !parts.every(x => Number.isInteger(x) && x>=0 && x<=255))
    return false;
  const [a,b,,d] = parts;
  return d>0 && d<255 && (a===10 || (a===192 && b===168) ||
    (a===172 && b>=16 && b<=31) || (a===100 && b>=64 && b<=127));
}
export function localRoom(port: HostPort, foreground: () => boolean) {
  const listeners = new Set<(message: LanEvent) => void>();
  const available = port.lanV1 === true;
  let started = false;
  function submit(op: LanCommand['op'], value = '') {
    if (!available || !foreground() || typeof value !== 'string') return false;
    if (op === 'join' && !localAddress(value)) return false;
    if (op === 'data' && (!started || !value || value.length > 960 ||
        /[\0\ud800-\udfff]/u.test(value) || new TextEncoder().encode(value).length > 960)) return false;
    const previous = started;
    started = op !== 'close';
    try { port.post({type:'lan', op, value}); }
    catch { started = previous; return false; }
    return true;
  }
  function receive({event, value}: LanEvent) {
    if (!available || (!foreground() && event !== 'closed') || typeof value !== 'string' ||
        !['address','room','connected','data','closed','error'].includes(event)) return;
    if (event === 'closed' && !started && value !== 'self') return;
    if (event === 'closed' && started && value === 'self') return;
    if (event === 'connected') started = true;
    if (event === 'closed' || (event === 'error' && value === 'denied')) started = false;
    for (const fn of [...listeners]) fn({event, value});
  }
  return {
    api: {
      available,
      host: () => submit('host'),
      browse: () => submit('scan'),
      join: (ip: string) => submit('join',ip),
      send: (data: string) => typeof data === 'string' && submit('data',data),
      close: () => submit('close'),
      onEvent(fn: (message: LanEvent) => void) {
        listeners.add(fn);
        return () => { listeners.delete(fn); };
      },
    },
    receive,
    hide() {
      if (started) receive({event:'closed', value:'hidden'});
    },
    destroy() { listeners.clear(); },
  };
}
