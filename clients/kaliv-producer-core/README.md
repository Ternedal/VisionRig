# Kaliv native producer core

Kotlin/JVM reference core for Kaliv Android and Quest producers.

Implemented in this slice:
- authenticated VisionRig gateway client;
- strict desired-state, heartbeat and frame-receipt validation;
- crash-safe durable sequence/drop state compatible with the Python producer semantics;
- fail-closed desired-state control loop;
- hardware-agnostic encoded-frame capture interface reusable by Android camera and Quest passthrough adapters;
- Kotlin/JVM CI tests.

## Redirects, proxies and origin pinning (issue #181)

A frame is a camera image sent with the gateway's bearer token, so it must
only ever reach the configured gateway. `VisionRigGatewayClient` therefore pins
every client it is given, the default included:

- redirects are switched off (`followRedirects(false)`,
  `followSslRedirects(false)`), also on a client the caller injects;
- proxies are switched off (`Proxy.NO_PROXY`), which also overrides any proxy
  selector, including the system one. Over plain HTTP a proxy would otherwise
  receive the frame and the token while the URL still names the gateway;
- a 3xx answer from any endpoint is a `ProducerProtocolException`, and a frame
  that met one is recorded as dropped;
- the origin (scheme, host, port) is checked as the last application
  interceptor, after any caller interceptor and before a connection is
  opened, and again as a network interceptor on the request that goes on the
  wire. A refusal is a `GatewayOriginRefusedException`, surfaced as
  `ProducerProtocolException`, never as a transient outage.

`GatewayRedirectTest` proves that no request reaches another host or a proxy:
302/307/308 on frames, capabilities and heartbeats; an injected
redirect-following client; an explicit proxy, a proxy selector and the system
proxy selector; and a request rewritten to another host, to an unreachable
port, or to another scheme (before connecting and on the wire).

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
