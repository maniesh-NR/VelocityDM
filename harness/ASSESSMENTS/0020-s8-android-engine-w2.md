# Assessment 0020 — S8-W2 activation gate: Android engine unification onto the Rust core

Date: 2026-11-30 (session 25). Five roles dispatched in parallel with identical
evidence packs (ATKR/FALS/REQ/INT/REL), independent in-tree research. Evidence
base: `crates/vdm-core` (engine/mod.rs, engine/events.rs, engine/task.rs,
engine/scheduler.rs, engine/gate.rs, engine/state.rs), `crates/vdm-rpc/src/lib.rs`,
`android/shared` (commonMain + jvmCommon + jvmTest + commonTest), `android/app`
(ViewModel/Service/gradle/proguard), `.github/workflows/{ci,release}.yml`,
`win7/crates/`, `harness/{ROADMAP,DECISIONS,RUNBOOK}.md`, root `Cargo.toml` +
`Cargo.lock`. Every load-bearing claim below was re-verified in-tree by the
chair this session (proguard keep, EngineConfig serde, pause/pause_all
semantics, addTorrent outDir, SSE dual payload classes, jni 0.21.1 already in
lock, win7 mirror layout, minSdk/targetSdk, RemoteMapper.addParams, local
toolchain state).

## Verdicts

| Role | Verdict | Headline finding |
| --- | --- | --- |
| ATKR | PROCEED-WITH-CONDITIONS | EventBus blocking backpressure (sync_channel(1024) publish under senders-Mutex) can stall the WHOLE engine if the JVM side stops draining; JNI modified-UTF-8 boundary; handle UAF class; `queue.set onQueueDrained` arms a persisted `sh -c` reachable through the ferried surface |
| FALS | PROCEED-WITH-CONDITIONS | 6 of 19 lettered claims falsified as worded: SSE has TWO payload classes (8 events + 10 Hz full-snapshot ticks) so `event_payload` alone cannot reproduce the data flow; `RemoteMapper.addParams` omits outDir/connections/mirrors/headers; `pause_all` is NOT sticky (scheduler auto-resumes within 1 s); "LanDaemonLiveTest testserver pattern" does not exist (env-gated external daemon, no in-process server in the android tree); release-artifact gap: frozen release.yml can never produce the native-engine APK |
| REQ | PROCEED-WITH-CONDITIONS | Wording outruns evidence in four places ("byte-identical method surface", "REQUIRED android job", "no bench owed", "armv7/arm64" coverage row); 20-file doc-truth list + UI-reachability table + `.vdmctl` schema-incompatibility migration note owed |
| INT | PROCEED-WITH-CONDITIONS | Buildable with existing machinery: pure-Rust ferry layer cargo-testable WITHOUT a JVM (runs in the 3 required Test jobs), jni 0.21.1 already in Cargo.lock (zero new external crates), R8 pre-solved by the existing `-keep class com.velocitydm.shared.**` rule; local rustc/cargo GONE (reinstall via network, verified reachable) |
| REL | PROCEED-WITH-CONDITIONS | Frozen release.yml android job (assembleDebug, no Rust) byte-untouched; v1.1.0 ships NO android asset change (D6:B/D5x); the v\* ruleset is the backstop that makes SegmentEngine deletion safe; no version bump, no tag contact, no new license claims |

Consensus resolution: **in-process JNI** (unanimous; the on-device daemon
process variant is REJECTED — ATKR's loopback-trust-domain argument is
decisive: Android loopback is a shared trust domain, every app UID can reach
an unauthenticated `127.0.0.1:36990`, so the W1 plain-loopback contract cannot
be shipped on-device without breaking desktop byte-identity or inventing a new
authenticated transport). Shape: new crate `crates/vdm-jni` whose `call`
ferries straight to `vdm_rpc::dispatch` (the full surface, claim scoped to the
app-used subset), Kotlin `NativeEngine : DownloadEngine` in `:shared`
jvmCommon, SegmentEngine DELETED (see dissent resolution below), host-JVM
env-gated behavioral jvmTest witness, one new non-required preview CI job
(NDK cross-compile + host round-trips + APK-with-.so assembly), required jobs
byte-identical, all on-device runtime claims deferred to owner verification.

## Decision resolutions (D-A…D-F)

- **D-A in-process JNI — UNANIMOUS.** Daemon-process variant recorded as a
  rejected non-goal with the loopback-trust reason (above) + process
  supervision cost.
- **D-B SegmentEngine DELETE — 4/5 (FALS/REQ/INT/REL; ATKR dissents).**
  ATKR's HIGH-1 (pipeline APKs lose local mode) is real but fully mitigated by
  facts the panel verified: (1) the `v*` ruleset (27298722) blocks ALL tag
  cuts today (RUNBOOK 249–261) — no release APK can ship without an owner
  action that by construction owns packaging; (2) the loss is fail-LOUD
  (UnsatisfiedLinkError → surfaced error banner, never silent); (3) REL-F1/F2
  boundary wording + RUNBOOK record make "plain-gradle APK = remote-mode
  engine-less artifact" a documented artifact class. ATKR's alternative
  (dark landing: keep SegmentEngine default, NativeEngine behind a preview
  property) keeps two engines with permanent drift — the exact duplication S8
  exists to end — and enlarges the promotion gate to own both the engine flip
  and packaging. Dissent recorded; deletion proceeds with the boundary
  conditions folded.
- **D-C arm64-v8a ONLY — majority (FALS/REQ/INT; ATKR wanted +x86_64, REL
  open).** x86_64 recorded as a one-line follow-up (host jvmTest already
  witnesses the x86-64 behavior path); armeabi-v7a is an explicit non-goal.
  HARD condition (REQ-4): the REQUIREMENTS-COVERAGE "armv7/arm64" row is
  amended in the same commit as the switchover.
- **D-D android-frontend byte-identical — UNANIMOUS.** All Rust/.so/APK
  witness lives in the new preview job. REL-F3 invariant: plain
  `gradle :app:assembleDebug/Release` stays green with ZERO Rust toolchain
  present (no preBuild cargo hooks; the `-PvdmNativeLibDir` property is
  inert when absent).
- **D-E S8 stays ACTIVE — UNANIMOUS.** Row flips to "W2 DONE (code + CI
  witness); owner on-device verification + v1.2.0 packaging decision open —
  never DONE while open". Issue #5 gets a W2-land comment naming the two
  close conditions; it closes only with the whole S8.
- **D-F magnet routing ADOPTED — 3/5 (FALS/REQ/INT; ATKR: route-but-disabled,
  REL: defer).** NativeEngine routes `magnet:` → `downloads.addTorrent` with
  top-level `outDir` (the exact W1 `RemoteEngine` shape, extended by one
  field). ATKR's real concern — public-DHT-bootstrap + tracker-announce
  network behavior on mobile, unwitnessed — is folded as: (a) ferry-level
  test only, no live BT witness claimed; (b) explicit docs row "magnet/BT
  on-device = unverified until the owner D5:A check"; (c) native-engine
  device rows added to the Android promotion checklist (S12-PROMOTION-GATES
  §3, item 4) so the debt has exactly one home. REL's revert-unit concern is
  answered by the routing being ~5 lines inside the C3 switchover commit
  (revertible with the unit). Dissents recorded.

## Load-bearing findings (all verified in-tree this session)

1. **EventBus blocking backpressure (ATKR HIGH-2, FALS-E).**
   `events.rs:128-137`: `subscribe()` = `sync_channel(1024)`; `publish` does
   `senders.retain(|tx| tx.send(evt).is_ok())` **while holding the senders
   Mutex** — `SyncSender::send` BLOCKS when full. HTTP tasks publish
   `TaskProgress` at ~10 Hz each (task.rs:1544-1561); one active task fills
   1024 slots in ~100 s. An undrained receiver therefore stalls EVERY
   publisher: task threads, the 1 s scheduler thread, and any `call()` whose
   dispatch publishes (`downloads.add` → insert_snapshot → publish). The
   desktop survived because `sse_loop` drains every 50 ms on a dedicated
   thread. **Condition folded:** vdm-jni owns a dedicated Rust drainer thread
   per handle (the only `Receiver` owner), try_recv-draining into a bounded
   buffer with drop-progress-keep-membership overflow policy; engine
   publishers can never block on JVM-side starvation; drainer is stop-aware.
2. **SSE has two payload classes (FALS-B, verified lib.rs:641-666).** The 8
   `event_payload` shapes PLUS 10 Hz ticks `{"type":"tasks","tasks":[changed
   snapshots]}` (change-key `state|done|speed|error`). `pollEvents` +
   `event_payload` alone cannot reproduce the data flow → **NativeEngine
   polls `downloads.list` every 200 ms (one code path, full snapshots) and
   drains events for promptness + ordering; the gtk3 200 ms precedent.**
   `event_payload` becomes `pub` (one-word diff) with the **same-commit win7
   mirror port** (win7/README "sources identical" invariant).
3. **`pause_all` is NOT sticky (FALS-N, verified mod.rs:586-602 +
   scheduler.rs:241-252).** `pause` sets `user_paused=true`; `pause_all` does
   NOT, and the scheduler auto-resumes Paused&&!user_paused tasks within
   1 s. The mode-switch stop must use **per-id `downloads.pause`**.
4. **Per-task dir must be wired explicitly (REQ-1, FALS-G, verified
   RemoteMapper.kt:83-92).** `RemoteMapper.addParams` deliberately sends only
   `filename` + `rateLimitBps` (remote: the daemon's downloadDir owns
   placement). Local adds need `outDir=dirPath` (engine honors per-task
   `options.outDir`, task.rs:1161-1166) plus `connections`/`mirrors`/
   `headers` (Map → array-of-pairs: `HttpOptions.headers` is
   `Vec<(String,String)>`)/`rateLimitBps`/`filename`. NativeEngine gets its
   own `localAddParams` + `magnetParams`(+outDir) builders, pinned by tests
   (no Android code has ever sent these fields — the shapes are new).
5. **JNI string boundary (ATKR HIGH-3).** JNI strings are modified UTF-8
   (CESU-8); Rust strings are UTF-8. **Condition folded: jbyteArray both
   ways** (Kotlin `String(bytes, UTF_8)` / `toByteArray()`), byte-exact.
   Every exported JNI fn wraps its body in `catch_unwind` returning a
   JSON-RPC error (workspace release profile is `panic="unwind"`;
   a panic unwinding out of `extern "system"` aborts the process).
6. **Handle lifecycle (ATKR HIGH-4, INT).** `Arc<EngineHandle>` handed out as
   `Box::into_raw(Box::new(Arc<...>))`; every call does
   `Arc::clone(&*ptr)` (no `&mut`, no global table, thread-safe);
   `destroy` = `Box::from_raw` exactly once (single-owner contract:
   NativeEngine; double-destroy never issued — witnessed by test). Engine
   threads are detached and hold `Arc<Engine>` past destroy (scheduler sleeps
   1 s between stop checks) — destroy also sets stop + shuts the engine down.
7. **`onQueueDrained` `sh -c` (ATKR HIGH-5, verified mod.rs:193-201 +
   lib.rs:909-931).** Reachable through the ferried surface (`queue.set`) and
   PERSISTED to `<download_dir>/.vdm/scheduler.vdmq`, auto-reloaded at
   `Engine::new`. **Condition folded: vdm-jni hard-blocks `queue.set` params
   carrying `onQueueDrained`** (JSON-RPC error). On-device the ferry is the
   only setter, and the download dir is app-private (no desktop
   contamination path), so the block is complete; negative ferry test rides
   the battery.
8. **Default download_dir is OS-temp (ATKR MED-1, FALS-P).**
   `scheduler.rs:122-124` → `/tmp/velocitydm` on Android = unwritable.
   **Condition folded: `init` validates the dir (create_dir_all + write
   probe) and fails loudly otherwise.** EngineConfig serde has NO rename_all
   (verified mod.rs:46-48) → vdm-jni parses its own camelCase-tolerant config
   schema and constructs `EngineConfig` in Rust; the exact constructed config
   is pinned by the spec (download_dir from init; engine defaults otherwise,
   incl. `max_active=3` — an intentional, documented behavioral delta vs the
   ungated Kotlin engine).
9. **R8 is pre-solved (FALS-L, verified proguard-rules.pro:5).**
   `-keep class com.velocitydm.shared.** { *; }` keeps the JNI class name
   stable under minification. Belt-and-braces
   `-keepclasseswithmembernames class * { native <methods>; }` added with a
   comment pinning the load-bearing rule.
10. **jni 0.21.1 is already in Cargo.lock (verified :2998-3000, via the
    eframe/android-activity path; cesu8 rides along).** vdm-jni adds ZERO new
    external crates; it already compiles in this workspace's three-OS CI.
11. **The frozen release pipeline can never produce the native-engine APK
    (FALS-#2, ATKR HIGH-1, REL-F1, verified release.yml:221-245).** The
    android release job = plain `assembleDebug` + rename + upload, no Rust.
    Boundary (REL §3 wording adopted verbatim into the spec): W2 Android
    artifacts are CI-preview/owner-built ONLY; v1.0.0-android keeps its
    frozen Compose APK; v1.1.0 ships NO android asset change (the
    engine-unification CODE rides the v1.1.0 core/engine train; the Android
    ASSET is a v1.2.0 per-surface promotion, owner-gated on D5:A verification
    + an explicit release-packaging decision W2 must not invent); no tags;
    the `v*` ruleset stays active; a red preview job never blocks tag cuts; a
    red `android-frontend` still does.
12. **Local toolchain reality (ATKR MED-12, INT — chair-verified this
    session).** `tools/rustup/toolchains/*/bin/` contains ONLY cargo-clippy +
    clippy-driver (no rustc/cargo); `tools/cargo/bin/` empty; local Android
    SDK/NDK/Gradle/JDK17 gone (recycled); system OpenJDK 21 present; network
    REACHABLE (static.rust-lang.org → 200). Plan: rustup stable reinstall
    (minimal profile) → local witness = `cargo test -p vdm-jni` + host cdylib
    build; `:shared:jvmTest` re-provisioning attempted (cmdline-tools +
    gradle 8.9 zip + JDK — the W1 RUNBOOK recipe); the aarch64 cross-compile
    witness is CI-only unless the local NDK re-provision proves cheap. All
    witness classes are labeled local vs CI honestly in the spec.
13. **SegmentEngine has ZERO jvmTest coverage today (INT — the "tests to
    replace" claim was wrong).** The Kotlin math tests (VdmctlTest,
    RangePoolTest, SanitizeTest) are commonTest on commonMain code, not
    engine tests. Deleting SegmentEngine costs no engine-test deletions; the
    native suite is net-new coverage. With SegmentEngine deleted,
    `Vdmctl.kt`/`RangePool.kt`/`TokenBucket.kt` become production-dead
    (Sanitize.kt stays — `isHttpUrl` is live via AddDialog) → all three plus
    their commonTests are deleted in the same commit (FALS-M; house
    dead-code-rot precedent), test-count delta recorded.
14. **`.vdmctl` schema incompatibility (REQ-2, verified Vdmctl.kt:18-27 vs
    state.rs:8-21).** Same filenames (`<out>.part`/`<out>.vdmctl`), different
    schema: Kotlin-era sidecars fail `ResumeState::from_str` → in-flight
    Kotlin downloads restart from zero at the upgrade (safe, no wild seeks).
    One-time migration honesty note owed in android docs.
15. **UI-reachability table owed (REQ-9).** BT/magnet reachable via VIEW/share
    intents (manifest filter + MainActivity auto-add), NOT via AddDialog
    (`isHttpUrl` gate); HLS/DASH reachable via BrowserActivity sniffing +
    intents; `.torrent` `content://` URIs remain non-functional locally
    (dispatch takes a filesystem `torrentPath` — SAF copy-to-cache is future
    work, explicit non-goal); batch/priorities/scheduler/proxy/checksum/quality
    are engine-reachable, app-UI-unreachable (table in the spec; PROMOTION-
    GATES cells flip at close). `daemon.info`'s features list omits "dash" —
    docs must not source capability claims from it alone.
16. **Workspace/CI blast radius (REL-F7, INT).** vdm-jni joins the ROOT
    workspace only; win7 does NOT gain vdm-jni (mirror scope = shipped
    daemon+nmh); its default cargo tests must be JVM-free (they are: the pure
    ferry layer needs no JVM) so the 3 required Test jobs stay
    toolchain-clean; fmt/clippy cleanliness is day-one (push-after-every-
    commit limits blast radius); Cargo.lock gains only the vdm-jni package
    node; workspace version stays 1.0.0 (`version.workspace = true`).
17. **jvmTest env-gating (ATKR MED-10, REQ-6).** Native round-trip tests ride
    `:shared:jvmTest` but early-return unless `VDM_NATIVE_LIB` is set (the
    proven LanDaemonLiveTest pattern); the byte-identical `android-frontend`
    job stays green lib-less; the preview job exports the var and the
    in-process `com.sun.net.httpserver` test server is a NEW pattern (FALS-#1
    — no in-process server exists in the android tree today).

## Folded conditions → spec (`docs/SPECS/S8-ANDROID-ENGINE-WAVE2.md`)

The spec (same commit, spec-first) pins: crate shape + exact JNI ABI
(jbyteArray, catch_unwind, six exports incl. `isStopped`); the drainer-thread
backpressure rule; the stop-contract (`daemon.shutdown` ferry → engine
shutdown + stop flag; `isStopped` the only oracle); the poll model (200 ms
`downloads.list` + event drain; RemoteMapper reuse for snapshot parsing; add
params builders incl. headers Map→pairs + outDir); magnet routing + its
honesty rows; per-id sticky pause for mode switch; onCleared teardown order;
`queue.set onQueueDrained` hard-block; init dir validation; arm64-v8a only +
coverage-row amendment; android-frontend byte-identity + the no-Rust-toolchain
gradle invariant; the preview-job step list (NDK probe + pinned sdkmanager
fallback, host build + ferry tests, env-gated jvmTest, cross-compile with
unconditional 16 KB alignment, `nm -D` six-symbol tripwire, `readelf` LOAD
alignment assertion, APK stored-.so assertion, distinct artifact name); the
release-train boundary (REL §3 verbatim); version/lock discipline; the
doc-truth 20-file list + no-change rationale list; the commit chain C1→C4
with push-after-every-commit; bench disposition (vdm-rpc diff = the one-word
`pub` visibility change only, zero behavior change, win7 mirrored same-commit
— bench not owed, rationale explicit); local vs CI witness-class honesty.

## Dispositions

- No BLOCK verdicts; the single dissent class (ATKR on D-B, ATKR/REL on D-F)
  is resolved by the majority with the dissent + mitigation recorded above.
- CLEAN_ROOM row not owed (first-party code only, no S11/T2 linkage).
- Owner-gated items stay explicit: on-device runtime verification (D5:A),
  release-packaging decision (v1.2.0 promotion lane), both recorded in the
  ROADMAP row + issue #5 close conditions + the promotion checklist.
