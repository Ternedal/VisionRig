# Kaliv native producer core

Kotlin/JVM reference core for Kaliv Android and Quest producers.

Implemented in this slice:
- authenticated VisionRig gateway client;
- strict desired-state, heartbeat and frame-receipt validation;
- crash-safe durable sequence/drop state compatible with the Python producer semantics;
- fail-closed desired-state control loop;
- hardware-agnostic encoded-frame capture interface reusable by Android camera and Quest passthrough adapters;
- Kotlin/JVM CI tests.

## Redirects and origin pinning (issue #181)

A frame is a camera image, so it must only ever reach the configured gateway.
`VisionRigGatewayClient` therefore pins every client it is given, the default
included:

- redirects are switched off (`followRedirects(false)`,
  `followSslRedirects(false)`), also on a client the caller injects;
- a 3xx answer from any endpoint is a `ProducerProtocolException`, and a frame
  that met one is recorded as dropped;
- a network interceptor refuses any request whose scheme, host or port differs
  from the gateway URL's before it is sent (`GatewayOriginRefusedException`,
  surfaced as `ProducerProtocolException`, not as a transient outage).

`GatewayRedirectTest` proves zero requests reach another host for 302/307/308
on frames, capabilities and heartbeats, for an injected redirect-following
client, and for a request rewritten to another host.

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
