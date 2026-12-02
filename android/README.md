# VelocityDM for Android

A Material You (Material Design 3, wallpaper dynamic color on Android
12+) **View-based Material 3** front-end (Android Views + MDC — S12-e;
the Jetpack Compose stack is gone) over the **shared Rust engine
embedded in-process** (S8-W2, gate 0020): `crates/vdm-jni` exposes the
engine through a JNI byte-array ferry to `vdm_rpc::dispatch` — the
exact daemon method surface — and `NativeEngine` polls
`downloads.list` every 200 ms. The Kotlin-port engine (SegmentEngine)
is retired; local downloads get the full core feature set (HTTP/HTTPS
segmentation, HLS, DASH, magnet/BT, mirrors, checksums, scheduler)
for free.

## Features

- HTTP/HTTPS accelerated downloads (the Rust engine's guided
  work-stealing leases, persistent connections, AIMD connection
  tuning)
- HLS (`.m3u8`, AES-128) and DASH (`.mpd`) downloads via auto-detect
  (content-type / extension)
- `magnet:` links via share/open-with intents (routed to
  `downloads.addTorrent`; on-device BT/DHT behavior is an
  owner-verification item — S12-PROMOTION-GATES §3, item 4 (Android))
- Pause/resume with crash-safe `.part`/`.vdmctl` state (the Rust
  schema; in-flight Kotlin-era sidecars are schema-incompatible and
  restart from zero once, safely, at the upgrade)
- Per-download speed limit, filename override, mirrors/headers/
  connections when driven programmatically (the add dialog exposes
  filename + limit)
- Download takeover: register as handler for browser downloads,
  `.torrent` files and `magnet:` links (share/open-with)
- Built-in sniffer browser (`BrowserActivity`, a real Activity since
  S12-e) that lists videos/music found in page traffic
  (m3u8/DASH/mp4/webm) for one-tap download
- Foreground service with progress notifications, boot receiver
- Behavioral delta vs the retired Kotlin port: the engine's scheduler
  gates concurrent ACTIVE downloads at 3 (maxActive) — queued tasks
  start as slots free

## Layout

- `shared/` — Kotlin Multiplatform module:
  `commonMain` = the Md3 token-engine port (Kotlin twin of
  `crates/vdm-md3`, golden-tested against the Rust-generated
  `md3-tokens-baseline.json`), formatting, URL/filename sanitization,
  task models; `jvmCommon` = the NativeEngine orchestration (VdmNative
  JNI skin, 200 ms poll, in-place merge) + the remote/ LAN client
  stack; `jvm()` target runs the tests host-side.
- `app/` — the View-based Material 3 UI (programmatic View tree:
  MaterialToolbar, RecyclerView of Material cards, FAB, add-URL dialog
  with URL validation / filename / speed limit), ViewModel, foreground
  service, boot receiver, sniffer browser.

## Building

No Gradle wrapper is committed — the CI/release builds install
Gradle 8.9 directly (`gradle/actions/setup-gradle`). Locally, with the
SDK installed (`platform-tools`, `platforms;android-34`,
`build-tools;34.0.0`) and JDK 17+:

```sh
export ANDROID_HOME=$HOME/android-sdk   # or android/local.properties
gradle -p android :shared:jvmTest       # unit tests (no device needed)
gradle -p android :app:assembleDebug    # debug APK (one universal APK)
gradle -p android :app:assembleRelease  # minified release (R8)
```

One universal APK per release (`velocitydm-<ver>-android.apk`); there
are no per-ABI splits.

### The native engine (S8-W2)

Plain gradle builds need ZERO Rust toolchain: the Kotlin compiles
identically without the library, and local mode then fails LOUDLY at
`System.loadLibrary` (banner: local engine unavailable — remote mode
unaffected). APKs that actually carry `libvdm_jni.so` are built by the
`android-native-engine` CI preview job (or by hand):

```sh
# host cdylib (jvmTest witness — the live NativeEngine tests run for
# real when this env var is set, and skip cleanly when it is not):
cargo build --release -p vdm-jni
VDM_NATIVE_LIB=$PWD/target/release/libvdm_jni.so \
  gradle -p android :shared:jvmTest

# arm64 APK with the engine (NDK toolchain; api 26 = minSdk):
rustup target add aarch64-linux-android
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang
export CC_aarch64_linux_android=$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER
export AR_aarch64_linux_android=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
  cargo build --release -p vdm-jni --target aarch64-linux-android
mkdir -p /tmp/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libvdm_jni.so /tmp/jniLibs/arm64-v8a/
gradle -p android :app:assembleDebug -PvdmNativeLibDir=/tmp/jniLibs
```

arm64-v8a only (S8-W2 decision): x86_64 emulator builds and armeabi-v7a
are explicit non-goals; the frozen release pipeline ships no
native-engine asset — owner round 6 (D12, 2026-11-30) resolved that
the v1.2.0 promotion SHIPS the arm64-v8a native-engine APK, with the
`release.yml` staging landing at that gate.

> Note: the engine's `queue.set onQueueDrained` (`sh -c` semantics) is
> hard-blocked in the ferry — desktop-only. On-device runtime behavior
> (ART, arm64 load path, mobile-network BT/DHT) is owner verification
> (S12-PROMOTION-GATES §3, item 4 (Android)), not CI-tested.

## Remote mode (S8-W1)

The toolbar overflow menu gains **Remote**: pair the phone with a
desktop daemon running in LAN mode.

1. On the desktop: `velocitydm daemon --addr 0.0.0.0:36990` — the
   daemon prints the bearer token and the certificate fingerprint
   (`velocitydm lan-token` reprints them; `--rotate` replaces the
   token).
2. On the phone: Remote dialog -> enable, enter the desktop's host,
   port, and token (optionally the fingerprint, which pre-pins the
   daemon and closes the first-connect window). **Test** probes
   `daemon.ping` and reports honestly.
3. In remote mode the phone is a remote control: adds send
   url + filename only (the daemon's downloadDir owns placement), the
   task list is the daemon's (states `verifying`/`seeding` included),
   and the stale banner appears while the daemon is unreachable (rows
   freeze; a 2 s probe reconnects automatically).

Security posture (spec `docs/SPECS/S8-LAN-RPC-WAVE1.md`): non-loopback
daemon peers require TLS (self-signed certificate) + the bearer token;
the phone pins the certificate fingerprint on first use (TOFU) — a
later change is a hard failure, never silently re-pinned. Switching
local <-> remote pauses local tasks gracefully (resumable via
`.part`/`.vdmctl`); the two task lists are never merged. The token is
stored in app-private SharedPreferences (a keystore-encrypted store is
a recorded follow-up). Desktop snapshot fields the card does not
render (BT p/s, ETA, connections, peers/seeds) are dropped (see the
mapping table in the spec); real-device pairing/Doze behavior is an
owner-verification item, not CI-tested.
