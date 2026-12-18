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
builds its own OkHttp transport instead of cloning the client it is given:

- From the caller's `OkHttpClient` it takes only settings that cannot move the
  destination: connect/read/write/call timeouts, retry-on-connection-failure,
  the dispatcher (so the app can cancel calls) and its interceptors.
- Everything that decides where bytes go, or makes extra requests, stays
  OkHttp's default: system DNS, the default socket factory, platform TLS trust
  and hostname verification, no authenticator, no proxy authenticator, no
  cache. A custom `dns`, `socketFactory`, `authenticator`, `proxy` or
  `proxySelector` on the injected client is ignored.
- Redirects are off and proxies are off (`Proxy.NO_PROXY`, which also
  overrides the system proxy selector).
- A 3xx from any endpoint is a `ProducerProtocolException`; a frame that met
  one is recorded as dropped.
- Caller interceptors are fenced by an origin guard (scheme, host, port)
  twice: as the last application interceptor, before a connection is opened,
  and as the last network interceptor, on the request that goes on the wire.
  The guard records a refusal for the call, so a refusal stays a
  `ProducerProtocolException` even if caller code wraps or flattens the
  exception. A genuine connection failure stays `DROPPED_UNAVAILABLE`.

`GatewayRedirectTest` proves that no request reaches another host or a proxy
for redirects, proxies (explicit, selector, system), an injected DNS resolver
or socket factory, an authenticator follow-up, and requests rewritten to
another host, an unreachable port or another scheme; and that wrapped
refusals and genuine outages stay classified apart.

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
JVM plugin 2.4.21 with `jvmToolchain(17)`. CI runs it with Temurin JDK 17 and
Gradle 8.10.2 from the repository root:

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
