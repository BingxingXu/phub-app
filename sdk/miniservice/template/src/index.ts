/**
 * MiniService authoring entry.
 *
 * A service is a headless contract: no React/Lynx UI, no host globals, no
 * imports outside this source tree. Device and host access goes through the
 * explicit `ctx` ports injected by the QuickJS runtime:
 * `runtime`, `ble`, `timers`, `storage`, `emit`, `log` and `now`.
 *
 * The runtime calls `createService(ctx)` once and requires the returned object
 * to expose a `methods` table. `onStart` runs after the instance starts and
 * `onStop(reason)` runs before it is torn down. Method handlers receive
 * `(params, requestContext)` and may return a value or a Promise.
 *
 * This template is a non-BLE service: it declares no `capabilities.ble`, so it
 * ships no `device-profile.json` and cannot emit BLE writes. Add a complete
 * `xor8-command-v1` device profile only when you declare BLE capabilities.
 */

export interface ServiceRuntimeInfo {
  readonly abi: string;
  readonly engine: string;
  readonly version: string;
}

export interface BleSubscription {
  readonly id: string;
  unsubscribe(): Promise<unknown>;
}

export interface BlePort {
  read(uuid: string, options?: unknown): Promise<number[]>;
  write(uuid: string, data: number[], options?: unknown): Promise<unknown>;
  subscribe(uuid: string, listener: (value: unknown) => void): Promise<BleSubscription>;
  unsubscribe(subscriptionId: string): Promise<unknown>;
}

export interface TimerPort {
  set(callback: () => void, delayMs: number): unknown;
  clear(handle: unknown): void;
  setTimeout(callback: () => void, delayMs: number): unknown;
  clearTimeout(handle: unknown): void;
  after(delayMs: number, callback: () => void): unknown;
  every(delayMs: number, callback: () => void): unknown;
}

export interface StoragePort {
  get(key: string): Promise<unknown>;
  set(key: string, value: unknown): Promise<unknown>;
  remove(key: string): Promise<unknown>;
}

export type ServiceLogLevel = 'debug' | 'info' | 'warn' | 'error';

export interface ServiceContext {
  readonly runtime: ServiceRuntimeInfo;
  readonly ble: BlePort;
  readonly timers: TimerPort;
  readonly storage: StoragePort;
  emit(name: string, data: unknown): void;
  log(level: ServiceLogLevel, message: string, detail?: unknown): void;
  now(): number;
}

export interface ServiceMethodContext {
  readonly requestId: string;
  readonly sessionId: string;
  readonly deadlineMs: number;
}

export type ServiceMethod = (
  params: unknown,
  context: ServiceMethodContext,
) => unknown;

export interface ServiceDefinition {
  methods: Record<string, ServiceMethod>;
  onStart?(): void | Promise<void>;
  onStop?(reason: string): void | Promise<void>;
}

interface ServiceState {
  ready: boolean;
}

export function createService(ctx: ServiceContext): ServiceDefinition {
  let state: ServiceState = { ready: true };

  function snapshot(): ServiceState {
    return { ready: state.ready };
  }

  const methods: Record<string, ServiceMethod> = {
    getState(): Promise<ServiceState> {
      return Promise.resolve(snapshot());
    },
    stop(): Promise<Record<string, never>> {
      state = { ready: false };
      ctx.emit('stateChanged', snapshot());
      return Promise.resolve({});
    },
  };

  return {
    methods,
    onStart(): void {
      state = { ready: true };
      ctx.log('info', 'mini-service started');
      ctx.emit('stateChanged', snapshot());
    },
    onStop(reason: string): void {
      state = { ready: false };
      ctx.log('info', 'mini-service stopped: ' + reason);
    },
  };
}
