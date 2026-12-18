# Kaliv native producer core

Kotlin/JVM reference core for Kaliv Android and Quest producers.

Implemented in this slice:
- authenticated VisionRig gateway client;
- strict desired-state, heartbeat and frame-receipt validation;
- crash-safe durable sequence/drop state compatible with the Python producer semantics;
- fail-closed desired-state control loop;
- hardware-agnostic encoded-frame capture interface reusable by Android camera and Quest passthrough adapters;
- Kotlin/JVM CI tests.

## Transport and origin pinning (issue #181)

A frame is a camera image sent with the gateway's bearer token, so it must
only ever reach the configured gateway. `VisionRigGatewayClient` therefore
owns its OkHttp transport and runs no caller code inside OkHttp's chain:

- It builds a fresh client and takes only connect/read/write/call timeouts,
  retry-on-connection-failure and the dispatcher from the `OkHttpClient` it is
  given. DNS, socket factory, TLS trust and hostname verification,
  authenticators and cache are OkHttp's defaults; redirects are off; proxies
  are off (`Proxy.NO_PROXY`, which also overrides the system selector).
- A client carrying application or network interceptors is refused at
  construction (`IllegalArgumentException`). Since OkHttp 5.4 an interceptor
  can swap DNS, proxy, socket factory, authenticator or TLS for one call
  without changing the URL.
- Stop and cancel checks go through `ProducerCallGate`. Neither method gets
  the request or the chain, so they can stop a call but not redirect it.
  `beforeCall()` runs after OkHttp has registered the call with the client's
  dispatcher, so a stop followed by `cancelAll()` cannot miss a call that
  already passed the gate. `beforeCall()` throwing an `IOException` sends
  nothing; `afterCall()` throwing closes the response; both are classified
  like a connection failure. To cancel calls in flight, pass a client whose
  dispatcher you control and call `cancelAll()`.
- When a response is rejected (refusal or stop), a failing `close()` is added
  as suppressed to the primary exception and never replaces it.
- An origin guard is the last application interceptor (scheme, host, port,
  and the call's transport must still be the pinned client's) and the last
  network interceptor (origin of the request on the wire). A refusal is
  recorded against the exact OkHttp `Call` and checked whether the call threw
  or returned, so it stays a `ProducerProtocolException` and the frame is
  recorded as dropped. A genuine connection failure stays
  `DROPPED_UNAVAILABLE`.
- A 3xx from any endpoint is a `ProducerProtocolException`.

Migrating a caller that added a stop interceptor (for example ModelRig's
vendored `VisionRigStopGate.client()`): pass the base client with your
dispatcher as `client`, and move the before/after checks into a
`ProducerCallGate` passed as `callGate`.

`GatewayRedirectTest` covers redirects, proxies (explicit, selector, system),
injected DNS and socket factory, authenticator follow-ups, every per-call
transport override OkHttp offers, rewrites (other host, closed port, scheme
before connecting and on the wire), wrapped, nested, cancelled, concurrent
and fabricated-response refusals, genuine outages and dispatcher
cancellation, and the call gate.

Implemented on top of this core:
- Android CameraX binding in `clients/kaliv-android-producer`;
- Meta Quest 3/3S passthrough Camera2 binding in `clients/kaliv-quest-producer`;
- shared coroutine cadence/lifecycle orchestration through `ProducerRunner` and `ProducerRunController`.

Still outside this core's scope:
- application UI/background-service ownership;
- SensorPacket/v2 depth/IR transport for native mobile/Quest clients.

The platform adapters reuse this protocol/state-machine core rather than defining alternate producer contracts.


## Build and test

The build has no Gradle wrapper; use a system Gradle. The build uses the Kotlin
JVM plugin 2.5.0 with `jvmToolchain(17)`. CI runs it with Temurin JDK 17 and
Gradle 8.14.3 (Kotlin 2.5 needs at least 8.14) from the repository root:

```bash
gradle -p clients/kaliv-producer-core test --no-daemon
```

The Android and Quest builds include this project as a composite build
(`includeBuild("../kaliv-producer-core")`), substituting the
`dk.kaliv.visionrig:kaliv-producer-core` dependency.


## Durable state identity

Native producer state is keyed by the normalized VisionRig gateway URL, `sourceId`
and `sourceType`. Switching gateways or source types therefore does not reuse an
unrelated sequence/drop journal.

The state file provides crash/restart integrity through atomic replacement. It is
not a multi-process leader-election mechanism: run only one active producer for
a given state identity at a time.


## ProducerRunner

`ProducerRunner` drives a `ProducerLoop` with bounded cadence:
- enabled sources use configured FPS cadence;
- disabled sources back off to a slower control poll;
- captured frames count even when delivery is dropped;
- no extra terminal delay is added after the configured frame limit;
- loop cleanup runs from `finally` and cannot mask a primary runner failure or cancellation.


## ProducerRunController

`ProducerRunController` wraps `ProducerRunner` for application lifecycle use. It guarantees one active producer job, supports idempotent start/stop, prevents an old cancelled job from clearing a restarted job reference, and treats normal coroutine cancellation as lifecycle control rather than producer failure.
