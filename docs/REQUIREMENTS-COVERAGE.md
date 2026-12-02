# Requirements coverage

The original project brief, checked line-by-line against this tree. All
numbers refer to verified artifacts (tests in-tree, binaries built).

## Original request

| Requirement | Status | Where / evidence |
| --- | --- | --- |
| Clean-room IDM-style download manager, brand VelocityDM | Done | [CLEAN_ROOM.md](CLEAN_ROOM.md); no proprietary code, GPL-3.0-or-later |
| Windows 7+ (x86/x64) | Done | Windows x64/x86 (full GUI+TLS) + Windows 7 headless payloads cross-built via cargo-zigbuild and shipped; Win7 uses the pinned 1.75 toolchain workspace (`win7/`) |
| macOS Catalina+ | Partial | Bundle script + Info.plist done (`packaging/macos/bundle-macos.sh`); final link step needs a Mac (documented) |
| Linux Mint Cinnamon/MATE/Xfce/Debian | Done | glibc build verified end-to-end; `.desktop` + install.sh; musl static build for older baselines |
| Flatpak | Done | `packaging/flatpak/io.github.velocitydm.VelocityDM.yml` |
| Portable version | Done | `--portable` flag (config beside the binary) + launcher script |
| Android 8+ arm64 with 1DM-style features | Done (source) | `android/` — Views app, native Rust engine in-process (S8-W2: `crates/vdm-jni` ferrying `vdm_rpc::dispatch` — HTTP/HLS/DASH/magnet via the shared core; the Kotlin-port engine is retired), sniffer browser, takeover, foreground service; remote mode (S8-W1) pairs with a desktop daemon over authenticated TLS + token (LAN). **arm64-v8a only** — armv7 devices have no local engine (remote mode unaffected); native-engine APKs are CI-preview/owner-built until the v1.2.0 promotion gate (D12 resolved v1.2.0 ships the arm64-v8a native-engine APK; `release.yml` staging lands at the gate; plain-gradle APK = engine-less local mode, fail-loud banner) |
| Browser extensions Chrome/Edge/Firefox/Opera (MV3) | Done | 4 zips built (`extensions/dist`); MV3 service worker (Firefox/Safari event-page variant); 253 node assertions |
| Safari extension | Preview (CI build witness only) | Safari manifest variant (`downloads`/`proxy` stripped — APIs Safari lacks; gate 0019) + converter-driver CI witness (unsigned `xcodebuild` on `macos-latest`); no signed/notarized artifact — distribution is the owner Apple-ID lane (S9-W2); native messaging needs the containing-app `SafariWebExtensionHandler` bridge (W2, own gate) — see `docs/EXTENSIONS.md` §Safari |
| Video stream sniffing/capture | Done | Extension `webRequest` sniffing with quality labels; HLS engine with AES-128 + SAMPLE-AES (AAC/TS) + EXT-X-MAP init sections; DASH `.mpd` engine (S6: static manifests — SegmentTemplate/SegmentTimeline/SegmentList/SegmentBase+SIDX, DRM loud-fail); Android sniffer browser |
| Rust engine | Done | `vdm-core` (engine), `vdm-rpc`, `velocitydm`, `velocitydm-nmh` |
| Material Design 3 GUI | Done | egui Material You theme (dynamic color seeds, light + dark; desktop), MDC Views + wallpaper dynamic color on Android 12+ (Android; S12-e) |
| GUI/engine decoupled, non-blocking channels | Done | Engine threads ↔ `EventBus` (sync channel) ↔ RPC SSE / GUI poll at 5–10 Hz; GUI is a client of the same engine API |
| Refresh-rate limiting (10–30 Hz) | Done | SSE ticks 10 Hz, GUI repaint request 200 ms (5 Hz), progress updates ≥ 100 ms |
| Zero-copy streaming writes | Done | 64–256 KiB read buffers stream straight to `pwrite`-style positioned writes on the pre-allocated `.part`; no full-file buffering (verified: 6 MB RSS during 3 MB transfer) |
| Connection pooling | Done | Keep-alive `Conn` **held across leases** (recycled after every cleanly drained body), stale-connection free retry, HLS per-worker reuse; reconnect only on error/mirror-switch — A/B: 70% fewer TCP connections (ALGORITHMS.md) |
| English UI, no emoji, no DRM circumvention | Done | All UI strings English; no emoji in product surfaces; no DRM code |

## This round's ask: incorporate XDM / Motrix / Gopeed improvements

See [IMPROVEMENTS.md](IMPROVEMENTS.md) — 24 adopted ideas, each mapped to
origin and implementation. Headline additions this round: full BitTorrent +
magnet stack, torrent creation and seeding, refresh-link, scheduler
(start-at, daily stop-window, queue-drain actions), global speed limiter,
batch patterns, HTTP/SOCKS5 proxies, extension link-grabber + download
takeover with cookies.

## Test evidence

| Suite | Count | Result |
| --- | --- | --- |
| `cargo test --workspace` (unit + integration + full-stack E2E) | 287 | all pass |
| `cargo test -p vdm-rpc --features lan --locked` (feature-gated LAN mode) | +5 | pass |
| `node extensions/tests/run-tests.mjs` | 253 assertions | pass |
| `scripts/e2e.sh` cross-component smoke | 24 checks | all pass |
| `scripts/e2e-cross.sh` feature-combination suite | 27 checks | all pass |
| `scripts/bench-perf.sh` A/B performance | 4 runs | pass (byte-identical) |

E2E coverage: daemon↔CLI↔seeder↔torrent↔magnet↔NMH↔SSE, checksum, resume,
refresh, batch, limits, scheduler, settings, memory (RSS ~6–7 MB after
mixed HTTP+HLS+BT+magnet load).

Cross-feature combinations verified (`e2e-cross.sh`): segmented×per-task
limit×mirrors×checksum×pause/resume (with .part crash-safety), HLS
AES-128×quality×global limiter (byte-exact decrypt vs openssl reference),
concurrent HTTP×batch×torrent×magnet under the max-active gate + global
limit, NMH×magnet (addTorrent) + NMH×HTTP with filename override.

Performance round (paper-informed; see ALGORITHMS.md "Research notes"):
persistent connections across leases, throughput-weighted mirror selection,
guided lease sizing, size-capped connection counts, staggered starts,
paced 64 KiB writes (bounded pause latency under hard limits), positioned
pwrite I/O, RFC 3986 dot-segment URL normalization, HLS per-worker
connection reuse. A/B on 128 MiB / 8 connections with simulated WAN RTT:
1.74× faster at 40 ms RTT, 1.23× at 250 ms, 70% fewer TCP connections.

## Known limitations (honest list)

1. **macOS bundle not linked here** — cross-linking eframe needs Apple
   frameworks; script + Info.plist ready. Windows x64/x86 and Windows 7
   payloads ARE cross-built via cargo-zigbuild (mingw) and shipped.
2. **UDP trackers + DHT implemented** (S5 BEP-15 + S4 BEP-5): magnets resolve
   via HTTP/UDP trackers and DHT. Documented in ALGORITHMS.md.
2b. **DASH implemented for static `.mpd` manifests** (S6): dynamic/live
   manifests, `presentationTimeOffset` ≠ 0, and every DRM ContentProtection
   scheme loud-fail with a named reason; first Period only (multi-period
   downloads carry a completion notice). Dynamic DASH remains a documented
   non-goal.
3. **Live HLS (no `#EXT-X-ENDLIST`) rejected** — VOD playlists only.
4. **SAMPLE-AES AAC and fMP4 EXT-X-MAP shipped (S7)**: the supported
   slice is AAC-ADTS over MPEG-TS with identity keyformat; every other
   shape (fMP4+SAMPLE-AES, video/AC-3/LATM sub-samples, DRM keyformats)
   loud-fails with a named reason.
5. **Android native-engine APK not shipped by the frozen release
   pipeline** (S8-W2): the release.yml android job is plain-gradle (no
   Rust step) by design, so its APKs carry no `libvdm_jni.so` and local
   mode fails loudly (banner). Native-engine APKs are CI-preview
   (`android-native-engine` job) / owner-built; owner round 6 (D12,
   2026-11-30) resolved that **v1.2.0 ships the arm64-v8a native-engine
   APK**, with the `release.yml` staging landing at the v1.2.0 promotion
   gate (still owner-gated on D5:A). On-device runtime behavior is
   owner verification (D5:A), never CI-substituted.
6. Scheduler stop-window uses UTC wall-clock (documented in
   `engine/scheduler.rs`).
