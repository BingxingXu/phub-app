# MiniService

This project is a headless service package. Edit `service.json`, `api.json` and
files under `src/` or `tests/`; `service.js` is built from `src/index.ts`. Never
add React/Lynx UI, host globals or host permissions.

## Runtime contract

`src/index.ts` must export `createService(ctx)` returning:

```ts
{
  methods: Record<string, (params, requestContext) => unknown>,
  onStart?(): void | Promise<void>,
  onStop?(reason: string): void | Promise<void>,
}
```

The QuickJS runtime injects `ctx.runtime`, `ctx.ble`, `ctx.timers`,
`ctx.storage`, `ctx.emit`, `ctx.log` and `ctx.now`. There is no `ctx.serviceId`
and no `ctx.ports`: the service id is stamped into the package at build time,
and every host operation uses the explicit ports above.

- `ctx.timers.set/clear`, `setTimeout/clearTimeout`, `after` and `every` are
  bounded by the host (16 timers, 100 ms minimum).
- `ctx.ble.subscribe` resolves to `{ id, unsubscribe() }`; `ctx.ble.unsubscribe(id)`
  is also available.
- Methods must match `api.json` exactly and at least one method must use
  `access: "stop"`.
- Source is bundled into one ES2015 `service.js` with no runtime imports.

## Device profile

This starter is a **non-BLE** service: `service.json` has no
`capabilities.ble`, the build emits no `device-profile.json`, and the host
accepts that package without a profile.

A BLE service must declare `capabilities.ble` and ship a complete
`device-profile.json` accepted by the host (`profileId: "xor8-command-v1"`,
GATT UUIDs, frame rules, allowlist and a trusted stop plan). The builder rejects
a BLE service without one and rejects a non-BLE service that carries one.

## Metadata fields

- `idInjection` names the placeholders the release tooling substitutes. The
  builder applies the `serviceId` token (`${SERVICE_ID}` by default); `buildId`
  and `releaseId` are assigned by the release worker and are metadata here.
- `storage` is metadata only. It records whether the service expects persisted
  state; the builder does not create or migrate storage.

The phub SDK includes the public API guide in `docs/api.md` and the versioned
manifest schema and validation functions in `shared/contracts/`.
