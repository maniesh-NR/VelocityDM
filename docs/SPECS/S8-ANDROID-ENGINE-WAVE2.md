# Spec — S8 Wave 2: Android engine unification onto the Rust core

Gate: `harness/ASSESSMENTS/0020-s8-android-engine-w2.md` (five roles, 5×
PROCEED-WITH-CONDITIONS, unanimous on in-process JNI / byte-identical
android-frontend / S8 stays ACTIVE). This spec commits BEFORE any
implementing commit (spec-first rule).

## 0. Goal and shape

Android LOCAL downloads run on the shared Rust core (`vdm-core`) embedded
in-process via a new JNI crate; the Kotlin-port engine (`SegmentEngine`) and
its now-dead math (`Vdmctl.kt`, `RangePool.kt`, `TokenBucket.kt`) are
deleted. REMOTE mode (W1) is byte-untouched. The shipped release pipeline is
byte-untouched. All on-device runtime claims are deferred to owner
verification (D5:A class) — CI witnesses compile + host-JVM behavior +
aarch64 cross-compile + APK assembly, nothing more.

Rejected non-goal (recorded, D-A): an on-device daemon process. Android
loopback is a shared trust domain (any app UID reaches an unauthenticated
`127.0.0.1:36990`), so the W1 plain-loopback contract cannot ship on-device
without breaking desktop byte-identity; process supervision buys nothing the
foreground service does not already provide.

## 1. Crate: `crates/vdm-jni` (root workspace member)

- `[lib] crate-type = ["lib", "cdylib"]`, name `vdm-jni` → host
  `libvdm_jni.so`. Deps: `vdm-core`, `vdm-rpc` (path, default features),
  `serde_json` (workspace), `jni = "0.21"` (already in Cargo.lock — zero new
  external crates). `version.workspace = true`; workspace version stays
  1.0.0. NOT added to the win7 workspace (mirror scope = shipped
  daemon+nmh).
- **Pure-Rust ferry layer (JVM-free, cargo-tested on all 3 OSes in the
  required Test jobs):**
  - `new_handle(config_json: &[u8]) -> Result<EngineHandle, String>` —
    parses vdm-jni's own camelCase-tolerant config schema
    (`{"downloadDir": "..."}`; unknown keys ignored), constructs
    `EngineConfig` in Rust (download_dir from init; engine defaults
    otherwise, incl. `max_active = 3` — intentional, documented delta vs the
    ungated Kotlin engine). **Validates the dir: `create_dir_all` + a write
    probe; failure = loud error, never the OS-temp default**
    (`/tmp/velocitydm` is unwritable on Android).
  - `ferry(h, body) -> Vec<u8>` — straight to `vdm_rpc::dispatch(&h.engine,
    body, &h.stop)`. **Hard-block: `queue.set` params carrying
    `onQueueDrained` return a JSON-RPC error** (the `sh -c` spawn semantics
    are desktop-only; on-device the ferry is the only setter and the dir is
    app-private, so the block is complete).
  - `poll_events(h) -> Vec<u8>` — the drainer thread's buffered batch as a
    JSON array (`[]` when quiet).
  - `is_stopped(h) -> bool`, `version() -> &'static str` (vdm_core::VERSION).
- **Drainer thread (backpressure rule — ATKR HIGH-2):** `new_handle` spawns
  a dedicated std thread that is the ONLY owner of the
  `mpsc::Receiver<Event>`; it `try_recv`-drains into a bounded (8192)
  Mutex-protected buffer with drop-progress-keep-membership overflow
  (oldest `TaskProgress` entries dropped first; membership/state events
  kept). Engine publishers can therefore NEVER block on JVM-side
  starvation. The drainer exits when stopped and the channel disconnects.
  `destroy` = stop-flag set + `engine.shutdown()` + drainer join; the
  handle is `Arc<EngineHandle>` handed out via `Box::into_raw(Box::new(
  Arc::clone(...)))` — every call reconstructs `&Arc` (no `&mut`, no global
  table); `destroy` does `Box::from_raw` exactly once (single-owner
  contract: NativeEngine; tests witness no double-destroy).
- **JNI skins (six exports, `Java_com_velocitydm_shared_engine_VdmNative_*`):
  `init(config: JByteArray) -> jlong`, `call(handle, request: JByteArray) ->
  JByteArray`, `pollEvents(handle) -> JByteArray`, `isStopped(handle) ->
  jboolean`, `destroy(handle)`, `version() -> JByteArray`. ABI rule:
  jbyteArray both ways (JNI strings are modified UTF-8; JSON bodies carry
  arbitrary filenames) — Kotlin `String(bytes, UTF_8)` / `toByteArray()`.
  Every skin body is wrapped in `catch_unwind` returning
  `{"jsonrpc":"2.0","id":null,"error":{"code":-32603,"message":"jni panic:
  …"}}` (a panic across the FFI boundary aborts the process).
- **vdm-rpc diff: `event_payload` private → `pub`** (one word, zero behavior
  change) with the **same-commit win7 mirror port** (`win7/crates/vdm-rpc`).
  Bench disposition: no engine-behavior change, no bench A/B owed — the
  rationale is recorded here, per the gate-0019 precedent.
- Cargo tests: ferry round-trips (ping/info/add-unsupported-scheme/list/get/
  pause/resume/remove/settings/errors/unknown-method/malformed-JSON),
  poll_events shapes + ordering + `[]`, init config mapping + dir
  validation, the `onQueueDrained` hard-block (negative), shutdown →
  `is_stopped` contract, `addTorrent {magnet}` param acceptance
  (parse-level), drainer overflow policy.

## 2. Kotlin: `VdmNative` + `NativeEngine` (:shared jvmCommon)

- `VdmNative` object: `load(libPath: String? = null)` (`System.load(path)`
  or `System.loadLibrary("vdm_jni)`) + the six `external fun`s. Load
  failure (UnsatisfiedLinkError) is caught by NativeEngine and surfaced as
  an engine-level error banner — fail-loud, never a crash, never a silent
  fallback (SegmentEngine is deleted; there is nothing to fall back to).
- `NativeEngine(scope, downloadDir) : DownloadEngine` (~200 lines):
  - ctor: `File(downloadDir).mkdirs()`, load + init, spawn the poll loop on
    the injected scope (the SegmentEngine/RemoteEngine engine-scope
    contract).
  - **Poll model (one code path): 200 ms tick (gtk3 REFRESH_MS precedent) —
    `downloads.list` + in-place merge keyed by id (append new rows at the
    end, never reorder; the RemoteEngine relist semantics, snapshot parsing
    via `RemoteMapper.listFromElement` — verified transport-agnostic).**
    Events are drained every tick too (promptness for completed/failed, the
    ordering witness, future SSE parity) but drive no separate state
    machine. `isStopped` ends the loop.
  - `add(url, dirPath, opts)`: `magnet:` → `downloads.addTorrent` with
    `magnetParams` + top-level `outDir` (dispatch accepts it, lib.rs:793);
    else `downloads.add` with a NEW `localAddParams` builder:
    `{url, options:{filename, rateLimitBps, outDir: dirPath, connections,
    mirrors, headers}}` — headers `Map<String,String>` → array-of-pairs
    (`HttpOptions.headers` is `Vec<(String,String)>`); every field tested
    (no Android code has ever sent these shapes). Reply `id` or `-1`
    (RemoteEngine contract).
  - `pause(id)` → `downloads.pause`; `resume`/`remove` suspend → ferry.
  - **Mode-switch/onCleared (sticky-pause rule): `stopAll()` pauses each
    non-completed task via per-id `downloads.pause`** (sets
    `user_paused=true` — `downloads.pauseAll` is NOT sticky and the
    scheduler auto-resumes non-user pauses within 1 s). `onCleared` order:
    cancel the poll job → `destroy(handle)` → cancel scope (engine threads
    are detached; destroy shuts the engine down first).
- REMOTE mode: byte-untouched. `RemoteMapper` gains only the two builders +
  tests (additive).

## 3. Switchover + retirement (one commit, independently revertible)

- `DownloadsViewModel`: `localEngine = NativeEngine(engineScope, dir)` (~10
  lines + doc comment); the `current === localEngine` DownloadService guard
  keeps working (reference equality).
- DELETE: `SegmentEngine.kt`, `Vdmctl.kt`, `RangePool.kt`,
  `TokenBucket.kt`, and their commonTests (`VdmctlTest`, `RangePoolTest`).
  KEEP: `Sanitize.kt` (+SanitizeTest — `isHttpUrl` is live via AddDialog),
  Md3/Format (live), `DownloadEngine` interface + Models. Test-count delta
  recorded in the close-out. Known migration fact (docs): Kotlin-era
  in-flight `.vdmctl` sidecars are schema-incompatible (same filename,
  different schema) → those downloads restart from zero once, safely.
- `.vdmq` note: with a real download dir the engine persists scheduler
  rules to `<dir>/.vdm/scheduler.vdmq` (desktop parity; the
  `onQueueDrained` arm is ferry-blocked so it can never be set on-device).

## 4. Gradle + R8 (the no-Rust-toolchain invariant)

- `android/app/build.gradle.kts` (additive, inert when absent):
  ```kotlin
  providers.gradleProperty("vdmNativeLibDir").orNull?.let { dir ->
    android.sourceSets.getByName("main").jniLibs.srcDir(file(dir))
  }
  ```
  Plain `gradle :app:assembleDebug :app:assembleRelease` stays green with
  ZERO Rust toolchain (frozen-release parity). NO preBuild cargo hooks —
  ever.
- `proguard-rules.pro`: add
  `-keepclasseswithmembernames class * { native <methods>; }` + a comment
  pinning the existing `-keep class com.velocitydm.shared.** { *; }` rule
  as load-bearing for JNI name stability.
- `:shared` build files: no changes (native tests read
  `System.getenv("VDM_NATIVE_LIB")`; env-gated early-return, the
  LanDaemonLiveTest pattern).

## 5. Test matrix + witness classes (honesty labels)

| Witness | What | Where | Class |
| --- | --- | --- | --- |
| cargo ferry tests | §1 list | 3 required Test jobs (JVM-free) | CI-required, every push |
| host jvmTest native suite | version/init/add-vs-in-process-`com.sun.net.httpserver`-server→completed+file-on-disk/pause/resume/remove/in-place-merge/event-ordering/shutdown/destroy-once; emoji+CJK filename golden | `:shared:jvmTest`, env-gated `VDM_NATIVE_LIB`; run for real in the preview job | CI-preview |
| existing 25 jvmTest + commonTest | unchanged, lib-less | android-frontend (byte-identical) | CI, tag-cut-blocking |
| aarch64 cross-compile + tripwires | `nm -D` asserts all six `Java_…VdmNative_*` exports; `readelf -lW` LOAD alignment ≥ 0x4000; APK `unzip -v` shows `lib/arm64-v8a/libvdm_jni.so` STORED | preview job | CI-preview |
| local (this sandbox) | rustup stable reinstall (network verified) → `cargo test -p vdm-jni` + host cdylib build; jvmTest if the Android env re-provision succeeds (RUNBOOK recipe) | local | local, pre-push |
| on-device runtime | add/pause/resume/remove, magnet VIEW intent incl. DHT-bootstrap network behavior, sniffed-HLS add, load-failure banner, background/Doze, dir writes | OWNER (D5:A) — rows added to S12-PROMOTION-GATES §3, item 4 (Android) | owner, never CI-substituted |

Magnet/BT honesty row: routed in code (W1 shape reuse), ferry-level test
only; on-device BT/DHT (public BEP-5 bootstrap, ephemeral UDP, tracker
announces) is UNVERIFIED until the owner check — stated in android docs.

## 6. UI-reachability table (spec-pinned, docs copy at close)

Reachable: segmented HTTP (+mirrors/headers/connections/rate limit/filename
per task), HLS auto-detect (content-type mpegurl / .m3u8 URL; output .ts),
DASH auto-detect (.mpd), magnet/BT via VIEW/share intents, pause/resume/
remove, verifying/seeding chips (W1 mapping), crash-safe `.part`/`.vdmctl`
resume (forward). NOT reachable from the app UI (engine-only, documented):
batch, per-task priorities, scheduler windows, proxy, checksums, quality
presets, `torrents.files`. `.torrent` `content://` intents non-functional
locally (filesystem `torrentPath` only; SAF copy-to-cache = future work,
non-goal). AddDialog keeps the http/https gate (typed-magnet entry = UI
gap owned by the promotion lane).

## 7. CI: new NON-required preview job `android-native-engine`

`Android native engine (Rust cross-compile)`, ubuntu-latest, timeout 30 min,
no rust cache (house style). Steps: checkout → rustup stable (minimal) +
`rustup target add aarch64-linux-android` → **NDK probe**
(`ls -d ${ANDROID_HOME:-/usr/local/lib/android/sdk}/ndk/*`, newest by
`sort -V`; none → `sdkmanager --install "ndk;27.2.12479018"` pinned, S9
rename-probe pattern) → `cargo test -p vdm-jni --locked` →
`cargo build --release -p vdm-jni` → setup-java temurin 17 + gradle 8.9 →
`VDM_NATIVE_LIB=$PWD/target/release/libvdm_jni.so gradle -p android
:shared:jvmTest --no-daemon` → cross-compile
(`CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER`/`CC_aarch64_linux_android`/
`AR` from the NDK llvm toolchain, api 26 = minSdk;
`RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"` unconditional —
idempotent, NDK-version-independent) → tripwires (nm/readelf) → stage
`jniLibs/arm64-v8a/` under `$RUNNER_TEMP` → `gradle -p android
:app:assembleDebug --no-daemon -PvdmNativeLibDir=$RUNNER_TEMP/jniLibs` →
APK stored-.so assertion → `actions/upload-artifact` (name
`velocitydm-android-native-preview`, `if-no-files-found: warn`, zero
release contact). Job/artifact names collide with nothing required and
nothing in release.yml. Failure policy: evidence-then-fix, never a
tag-cut blocker (a red `android-frontend` still is).

## 8. Release train (D6:B/D5x binding — REL wording, verbatim)

W2 ships **no release asset**: the frozen `release.yml` android job (no
Rust step) stays byte-untouched, so the native-engine APK exists **only as
a CI preview artifact / owner-built binary**. v1.0.0-android keeps its
frozen Compose APK; **v1.1.0 ships no android asset change** — the
engine-unification *code* rides the v1.1.0 core/engine train, but the
Android *asset* is a per-surface promotion on the v1.2.0 train, gated on
the owner's D5:A runtime verification and an explicit release-packaging
(release.yml or manual-asset policy) decision that W2 must not invent. No
tags; the `v*` ruleset (27298722) stays active; a red preview job never
blocks tag cuts; a red `android-frontend` still does. versionCode/versionName
1/1.0.0 untouched; no `packaging/**` contact; no new license claims (the
.so embeds this same GPL project's code plus the dependency graph already
shipped inside the desktop binaries; `jni` (MIT/Apache-2.0) recorded by
name+version only).

## 9. Doc truth (C3; the gate's 20-file list)

Change: `harness/ROADMAP.md` (S8 row → "W2 DONE (code + CI witness); owner
on-device verification + v1.2.0 packaging decision open — never DONE while
open"; S12 row drops "Android leg runs on the Kotlin-port engine today"),
`docs/REQUIREMENTS-COVERAGE.md` (Android row: native Rust engine via JNI;
**armv7 disposition amended the same commit** — aarch64 only, armv7 local
engine unavailable, remote mode unaffected; .so-APK = CI/owner-built until
the promotion decision), `android/README.md` (headline, features incl.
HLS/DASH/magnet + caveats, note block, Building: NDK/host-.so steps),
`android/docs/ARCHITECTURE.md` (diagram SegmentEngine→NativeEngine→JNI→
dispatch, jvmCommon, mode-switch, new S8-W2 section: JNI lifecycle, pinned
config, migration + dropped-fields), `android/shared/build.gradle.kts`
(header comment), `DownloadEngine.kt` (interface doc),
`DownloadsViewModel.kt` (comment), `docs/SPECS/S12-PROMOTION-GATES.md`
(§1.1 quality/magnet cells, §1.2 BT, §1.3 connections, §1.5 core-binding;
+§3, item 4 native-engine device rows), `docs/ARCHITECTURE.md` (Android
components incl. the pre-existing stale "MainActivity (Compose)" fix),
`docs/README.md:20` (pre-existing stale "Kotlin + Compose"), `README.md`
(:77 layout; :39 now literally true), `docs/BUILDING.md` (Android NDK +
env-gated jvmTest), `harness/RUNBOOK.md` (preview job + failure policy +
"plain-gradle APK = engine-less local mode" honesty line + local-tools
reality), `docs/RPC.md` (one-line client note: the Android local engine is
an in-process consumer via vdm-jni — recorded decision), issue #5 (W2-land
comment; close conditions = owner verification + packaging decision),
`harness/MEMORY.md` + `harness/BACKUPS.md` (close-out). No-change
rationale recorded for: all Kotlin Md3-token-port mentions (the port
STAYS — pre-12 theming), gate/spec history files.

## 10. Execution (push after EVERY commit — recycle-loss discipline)

C1 gate record + spec (this commit) → C2 `crates/vdm-jni` + `pub
event_payload` + win7 mirror + workspace member + Cargo.lock (required
checks must stay green; local cargo test first) → C2b Kotlin VdmNative +
NativeEngine + env-gated native jvmTests + RemoteMapper builders + gradle
property + proguard (android-frontend green lib-less) → C3 switchover +
SegmentEngine/math retirement + doc truth (coverage-row armv7 amendment
same commit) → C4 preview job + RUNBOOK + MEMORY + issue #5 + BACKUPS row
+ backup LAST (dirty=0). CI evidence-then-fix until 16/16 green
(8 required + 8 preview).
