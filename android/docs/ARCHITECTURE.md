# Android architecture notes (S12-e Views + KMP; S8-W2 native engine)

> **Status:** this describes the current `com.velocitydm.android` tree
> after the S12-e restructure (View-based Material 3 UI + KMP `:shared`
> module; gate 0005) and the S8-W2 local-engine swap (gate 0020): the
> Kotlin-port SegmentEngine is RETIRED — local downloads run the shared
> Rust engine embedded in-process. The old note about a richer
> Room/DataStore `com.velocitydm.app` candidate is retired — that design
> remains a possible future migration, not a tracked stage.

```
  Android View tree (Material 3 via MDC — MaterialToolbar, RecyclerView
  of MaterialCardViews, FAB, MaterialAlertDialog)      [app module]
      |  StateFlow<List<TaskState>>
  DownloadsViewModel
      |  intents (enqueue / pause / resume / remove)
  DownloadService  (foreground, dataSync, progress notifications)
      |
  NativeEngine (android/shared, jvmCommon source set — S8-W2)
    - VdmNative: 6 JNI exports of crates/vdm-jni (byte-array ABI)
    - ferry: vdm_rpc::dispatch — the exact daemon method surface
      (queue.set onQueueDrained hard-blocked: desktop-only sh -c)
    - poll: downloads.list every 200 ms, in-place merge keyed by id;
      events drained each tick (drainer thread in Rust — the engine's
      EventBus can never block on the JVM side)
    - engine: vdm-core (http/hls/dash/bt, scheduler, mirrors,
      checksums) + rustls(ring) — one .so, arm64-v8a
      |
  JNI boundary (catch_unwind on every export; isStopped oracle)
```

## Module structure (Kotlin Multiplatform)

`android/shared/` is a KMP module with two targets, `android()` and
`jvm()`, plus a custom `jvmCommon` intermediate source set that both
JVM-family targets compile:

- `commonMain` — pure, platform-independent logic: the **Md3 token
  engine port** (Kotlin twin of `crates/vdm-md3`), byte/speed/ETA
  formatting, URL validation + filename sanitization, and the task
  models (String paths only). (S8-W2: the Kotlin download-engine math —
  range pool, `.vdmctl` schema, token bucket — was retired with
  SegmentEngine; those jobs live in the Rust core now.)
- `jvmCommon` — the NativeEngine orchestration (`VdmNative` JNI skin,
  200 ms poll, in-place merge) and the remote/ LAN client stack
  (RemoteEngine/RemoteRpc/RemoteMapper/SseFrameParser/TofuTrustManager).
  Any future non-JVM target adds one `actual` set behind this boundary.
- `jvmTest` — runs the common tests on the host JVM, including the
  **Rust<->Kotlin drift tripwire**: `Md3GoldenTest` asserts every field
  of every named seed against `md3-tokens-baseline.json`, generated
  from the canonical Rust engine by `scripts/gen-md3-baseline.py`; plus
  `NativeMapperTest` (the local add-payload shape pins) and the
  env-gated `NativeEngineLiveTest` (real-`libvdm_jni.so` round-trips —
  see the S8-W2 section).

## Scheme -> MDC mapping (Material You on Android)

Colors resolve per element via `ui/Chrome.kt`:

| Element | Android 12+ (dynamic) | Android < 12 (engine) |
| --- | --- | --- |
| Title / accents / progress / downloading label | `colorPrimary` (wallpaper) | `scheme.primary` |
| FAB container / icon | `colorPrimaryContainer` / `colorOnPrimaryContainer` | same roles from the Kotlin port |
| Card background | `colorSurfaceContainer` | `scheme.surfaceContainer` |
| Filename / primary text | `colorOnSurface` | `scheme.onSurface` |
| Stats / empty state / URLs | `colorOnSurfaceVariant` | `scheme.onSurfaceVariant` |
| Completed label | `colorTertiary` | `scheme.tertiary` |
| Failed label / error text | `colorError` | `scheme.error` |

- On Android 12+ the whole app follows the **wallpaper Material You**
  scheme (MDC dynamic color) — the OS-specific element the S12 stage
  keeps.
- On Android < 12 the chrome comes from the **shared Kotlin Md3 port**
  seeded `0x4156A4` (`vdm_md3::DEFAULT_SEED` — the same engine, same
  math, same seed as the desktop frontends). Pre-12 colors visibly
  change versus the old hand-copied Google baseline (engine tone
  tables, brand-blue hue) — that is the point: one seed, same roles on
  every OS.
- **Intentional remainder on < 12:** MDC-owned containers this app does
  not paint (dialog accents, ripples) keep MDC baseline values. The
  promotion gate may bake a generated overlay if that mixture matters
  on real hardware.

## Local engine (S8-W2, gate 0020)

`engine/NativeEngine` implements the `DownloadEngine` interface over
`engine/VdmNative` — the six JNI exports of `crates/vdm-jni`:

- **Ferry**: `call(handle, requestJson)` goes straight to
  `vdm_rpc::dispatch` — the exact daemon method surface. The one
  in-process guard: `queue.set` with `onQueueDrained` (the scheduler's
  `sh -c` spawn) is rejected with a JSON-RPC error; on-device the ferry
  is the only setter and the download dir is app-private, so the block
  is complete.
- **Config**: `init({"downloadDir": ...})` — the dir is REQUIRED and
  validated in Rust (create + write probe; the engine's OS-temp default
  is unwritable on Android). Engine defaults otherwise, incl.
  `maxActive = 3` — an intentional behavioral delta vs the retired
  un-gated Kotlin port (queued tasks start as slots free).
- **Poll model** (one code path): `downloads.list` every 200 ms (the
  gtk3 cadence), in-place merge keyed by id — rows update in place, new
  rows append at the end, missing rows drop; snapshot parsing reuses
  `RemoteMapper.listFromElement` (the W1 mapping table: verifying/
  seeding/notice/userPaused ride along). Events are drained each tick
  (promptness, ordering) by a DEDICATED RUST DRAINER THREAD buffering
  into a bounded 8192 queue with drop-progress-keep-membership overflow
  — the engine's EventBus (`sync_channel(1024)`, publish under the
  senders mutex) can never block on JVM-side starvation.
- **ABI**: byte arrays both ways (JNI strings are modified UTF-8);
  every export is `catch_unwind`-guarded; `init` failures throw with
  the reason; `isStopped` (set by `daemon.shutdown`/destroy) is the
  only shutdown oracle.
- **Adds**: `magnet:` → `downloads.addTorrent` (+ top-level `outDir`);
  otherwise `downloads.add` with `localAddParams` — per-task
  `outDir = dirPath` plus every `DownloadOptions` field (headers as
  array-of-pairs: the Rust `HttpOptions.headers` is `Vec<(String,String)>`).
- **Mode switch / teardown**: `stopAll()` pauses each task per-id
  (`downloads.pause` sets `userPaused` — sticky; `downloads.pauseAll`
  does NOT and the scheduler auto-resumes non-user pauses within 1 s).
  `onCleared` order: poll loop stops, `destroy(handle)` exactly once,
  then the scope cancels.
- **Load failure** (a build without `libvdm_jni.so` — the plain-gradle
  frozen-release shape): `loadError` + the honest no-fallback banner;
  remote mode is unaffected.
- **Migration note**: in-flight Kotlin-era `.vdmctl` sidecars are
  schema-incompatible (same filename, different schema — the Rust
  `ResumeState` has no serde defaults for the Kotlin fields) → those
  downloads restart from zero once, safely, at the upgrade. Forward
  resume works via the Rust schema.
- **Witness classes**: cargo ferry tests (the 3 required Test jobs,
  JVM-free); the host-JVM `NativeEngineLiveTest` (env-gated
  `VDM_NATIVE_LIB`, run for real by the `android-native-engine` CI
  preview job — real round-trips incl. pause/resume/remove against a
  drip server and an emoji+CJK filename golden); the arm64
  cross-compile + APK-with-.so assembly (same job). On-device runtime
  (ART, arm64 load path, mobile-network BT/DHT incl. the public BEP-5
  DHT bootstrap) is OWNER verification (D5:A) — see
  S12-PROMOTION-GATES §3, item 4 (Android); CI never substitutes for it.

## Security posture (gate 0005; S8-W2 additions)

- Resume state is validated by the Rust engine's `ResumeState` loader
  (crates/vdm-core engine/state.rs — bounds-checked, tampered state
  restarts instead of seeking wild offsets). (The Kotlin `.vdmctl`
  strict validator was retired with SegmentEngine; Kotlin-era sidecars
  are schema-incompatible and restart from zero once, safely.)
- Every filename (dialog override, URL-derived, browser-sniffed) passes
  `sanitizeFilename` (separators stripped, control chars dropped,
  reserved device names rejected, length capped).
- URL entry points validate real http/https URLs (not
  `startsWith("http")`).
- Cleartext: the manifest `usesCleartextTraffic` attribute is the one
  source of truth (the dead, unreferenced network security config XML
  was removed).


## Remote mode (S8-W1, gate 0018)

`data/DownloadsViewModel` holds BOTH engines behind the shared
`engine/DownloadEngine` interface: `NativeEngine` (local — the shared
Rust engine embedded via vdm-jni, S8-W2) and `remote/RemoteEngine`
(:shared jvmCommon — a remote-control client of the desktop daemon).
The mode is a persisted setting (`RemotePrefs`, default OFF — local
behavior is unchanged until pairing).

- **RemoteEngine** implements the gate-0010 SSE consumer contract:
  initial `downloads.list`; `tasks` ticks merge in place keyed by id;
  membership/metadata changes and non-tick events coalesce into a
  150 ms re-list; ticks are dropped inside the resync window so the
  full re-list precedes any merge after (re)connect; a dead stream
  freezes rows (stale banner) and probes every 2 s — probe failures
  never mutate the list.
- **RemoteRpc** (OkHttp): cookie-less, redirects refused, bearer token
  on every request, dedicated no-read-timeout SSE client; failures are
  typed (unreachable / 401 / TLS).
- **TofuTrustManager**: first-use pins the daemon certificate's SHA-256
  (the MITM window — mitigated by entering the fingerprint printed by
  `velocitydm lan-token`); a changed certificate is a hard failure.
- **Mapping** (`remote/RemoteMapper`): the explicit snapshot->TaskState
  table — state/error/notice/userPaused pass through (verifying and
  seeding render as distinct chips); etaSecs/connections/peers/seeds/
  priority/startAt/checksumOk/createdAt are dropped (the card renders
  none of them).
- **Mode switch**: leaving local calls `NativeEngine.stopAll()`
  (sticky per-id pauses, resumable); leaving remote closes the stream
  only (the daemon is untouched). Lists are never merged (independent
  id namespaces); notifications use distinct tags (`local`/`remote`).
- **Tests**: `:shared:jvmTest` covers the parser, mapper, config
  validation and TOFU decision (fixed OpenSSL fixtures); the live
  stack (OkHttp client <-> rustls daemon) is witnessed by the env-gated
  `LanDaemonLiveTest` (runbook recipe) and by the Rust-side feature
  suite in `crates/vdm-rpc/tests/lan.rs`.
