# phub MiniService native runtime (QuickJS)

Native half of the isolated MiniService worker. The Kotlin service process
(`host-app/debug-verifier-overlay/HostServiceWorker.kt`) calls the JNI entry
points declared here; this directory builds `libphub_service_runtime.so`.

## Engine pin

| Item | Value |
| --- | --- |
| Engine | QuickJS `2026-06-04` (upstream, unmodified) |
| Source | <https://bellard.org/quickjs/quickjs-2026-06-04.tar.xz> |
| SHA-256 | `b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a` |
| Size | 621500 bytes |
| License | MIT (see `LICENSES.txt`) |

The tarball is **not** vendored. `fetch-quickjs.sh` downloads it, verifies the
digest and extracts into `.quickjs/` (git-ignored):

```sh
./fetch-quickjs.sh                # into host-app/native/service-runtime/.quickjs
./fetch-quickjs.sh --dest /tmp/qjs
```

Only the engine core is compiled (`quickjs.c`, `libregexp.c`, `libunicode.c`,
`dtoa.c`, `cutils.c`). `quickjs-libc.c` — which provides the `os` and `std`
modules — is deliberately excluded and never registered with the context.

## Build

```sh
cmake -S host-app/native/service-runtime -B /tmp/qjs-build \
  -DCMAKE_TOOLCHAIN_FILE=$HOME/Library/Android/sdk/ndk/27.0.12077973/build/cmake/android.toolchain.cmake \
  -DANDROID_PLATFORM=android-29 -DANDROID_ABI=arm64-v8a \
  -DQUICKJS_SRC=$HOME/Desktop/workspace/phub/host-app/native/service-runtime/.quickjs/quickjs-2026-06-04
cmake --build /tmp/qjs-build -j8
```

The [Android library](../../flutter/android/service-runtime/build.gradle.kts) builds the same CMake project. The Flutter app currently packages `arm64-v8a`.

## JNI contract

Library `phub_service_runtime`; class `com.mydeepdesign.phub.HostQuickJs`.

| Method | Behaviour |
| --- | --- |
| `nativeCreate(instanceName, heapBytes, stackBytes, execSliceMs, restricted): Long` | Creates a runtime/context, applies memory and stack limits, installs the `__host` bootstrap, registers the instance (max 2). Returns `0` on failure. |
| `nativeLoad(handle, fd, length, sha256Hex): String` | Reads exactly `length` bytes from a read-only `ParcelFileDescriptor`, verifies SHA-256, evaluates the service module, calls `createService(ctx)`/`onStart()`. Returns `{"ok":true}` or `{"ok":false,"error":{...}}`. |
| `nativeDispatch(handle, requestJson): String` | Validates the JSON request, clamps the remaining RPC duration to `[1, 30000]` ms, converts it to a monotonic absolute deadline for the JS slice, calls the declared method with the duration as `requestContext.deadlineMs`. Synchronous results return a full response; promise results return `{"ok":true,"pending":true}` and settle through `nativePump`. |
| `nativePump(handle, timeoutMs): String` | Runs due timers and the promise job queue within the per-second budget, settles pending invokes, and returns a JSON array of outbound host-port commands (`log`, `event`, `ble`, `storage`, `timer`, `response`). |
| `nativeInterrupt(handle)` | Sets the interrupt flag; the interrupt handler aborts the running script at the next bytecode check. |
| `nativeClose(handle)` | Calls `onStop`, drops pending invokes. Idempotent. |
| `nativeDestroy(handle)` | Refuses new calls, then frees the runtime once every in-flight JNI call has released its reference. The Kotlin worker interrupts and joins its pump thread before calling it; a dispatch or pump that races with destroy sees the destroyed flag and returns an error/empty batch instead of touching freed memory. |
| `nativeVersion()` | `quickjs-2026-06-04/phub-service-js-v1`. |

The Android worker parks for up to 10 ms after an empty pump. The native timeout bounds JavaScript execution only, so continuous polling of an empty queue would still consume a CPU core. Loading a service, dispatching a method, receiving a host response or event, and shutting down wake the worker immediately. The periodic wakeup also services JavaScript timers, which have a 100 ms minimum delay.

Limits enforced in C: 64 KiB per Binder message, 2 MiB service code, 16 MiB JS
heap, 512 KiB stack, 100 ms execution slice by default, 500 ms JS per second,
16 pending invokes, 64 outbound commands / 256 KiB per pump. Service code never
arrives as a Binder byte array and no path or generic FD is accepted from JS.

Host-port commands are stamped with the trusted `sessionId`/`callRequestId` of the
invoke whose async scope produced them. The bootstrap attaches that identity to
host-promise continuations, timers and subscription listeners, so a continuation
from session A is never attributed to a later session B; the broker also rejects a
stamp the addressed session never issued.

## JS bootstrap (ES2015)

The host supplies `restricted` before runtime creation. Restricted sessions omit
`ctx.ble` and `ctx.storage`, reject those commands at both native and Binder
boundaries, and require `onStart` to settle during the initial job drain.

The device bootstrap installs `ctx.ble`, `ctx.emit`, `ctx.timers`, `ctx.storage`,
`ctx.log` and `ctx.now` on top of `__phubNativeCall`. It is written in ES2015
(no optional chaining, no top-level await, no `import`) to match the Lynx
background-thread language floor.

`ctx.timers` exposes callback-first `set/clear`, `setTimeout/clearTimeout`,
`setInterval/clearInterval`, plus delay-first `after(delay, callback)` and
`every(delay, callback)`. `every`/`setInterval` reschedule after each run and
share the 16-timer budget. `ctx.ble.subscribe` resolves to
`{ id, unsubscribe() }`, and `ctx.ble.unsubscribe(id)` remains available.

## Verification status

- Engine fetch + digest check: run and passed.
- `arm64-v8a` and `x86_64` builds: passed with NDK 27, no compiler warnings.
- JNI/JS behaviour (Promise pump, interrupt, heap limit, two-instance
  isolation): **not executed**. There is no Android device in this environment;
  `host-app/tests/run-service-runtime.py` reports those cases as BLOCKED. Do not
  claim the P0 prototype gate passed until it runs on a real API 29+ device and
  the PID/limit/kill evidence is recorded.
