# S12 promotion-gap fixes — close the four open §4 gap-register rows (six surface gaps) before the promotion gates

**Status: SPEC (five-role gate 0021 reviewed this BEFORE any implementing
commit; verdicts + folded conditions in
`harness/ASSESSMENTS/0021-s12-promotion-gap-fixes.md`).** Owner
directive: "Continue with the next stage" (2026-11-30, session 28) —
with D5:A deferred (round 7), the only agent-executable implementation
work the prepared plan names is the promotion-blocking gap register of
`docs/SPECS/S12-PROMOTION-GATES.md` §4: four open rows (six surface
gaps) whose owning step reads "fix BEFORE each remaining surface's gate
(parity criterion 3)". The promotion gates themselves stay D5:A-gated;
this stage changes ZERO gate decisions and makes ZERO release contact.
Tracker: issue #16.

## 0. Scope — exactly the open §4 rows, nothing else

| # | Surface | §4 row | Gap (verified in source 2026-11-30) |
| --- | --- | --- | --- |
| G1 | Win32/D2D | Filename override | no `filename` anywhere in `frontend/win32/src/` — the add bar is URL/quality/limit only (`frontend/win32/src/main.rs:1330-1338`) |
| G2 | Slint | Filename override | no `filename` in `crates/velocitydm-slint/` — add bar is URL/quality/limit (`ui/app-window.slint:492-506`) |
| G3 | Swift/AppKit | Filename override | `macos-app` `RpcClient.add(url:quality:limitBps:)` sends quality + rateLimitBps only (`RpcClient.swift:201-218`); no filename field exists in the add bar (`AppController.swift:146-166`) |
| G4 | Swift/AppKit | Local .torrent path | `addDownload()` handles `magnet:` then falls through to the HTTP add — a local path in the URL field fails at the daemon; the placeholder PROMISES "path to .torrent" (`AppController.swift:385-407`) |
| G5 | Win32/D2D | Enter-to-add + TAB traversal | no `IsDialogMessage`/`VK_RETURN` handling anywhere — the message loop is bare `GetMessageW/TranslateMessage/DispatchMessageW` (`main.rs:1451-1455`); EDITs carry `WS_TABSTOP` already (`main.rs:388`) but nothing translates TAB |
| G6 | Win32/D2D | Per-paint brush/text-format churn | `paint()` calls `make_brushes()` (10 × `CreateSolidColorBrush`) on EVERY paint, every draw fn creates `IDWriteTextFormat`s per call (`main.rs:736`, `793-907`), AND `draw_cards` creates a fresh chip brush PER ROW PER PAINT (`main.rs:936`) — all at the 200 ms refresh cadence |

**Adjacent truth bug found at spec time (folded, G3b):** the AppKit
`addTorrent(magnet:)` sends `["magnet": …, "options": [:]]` — the
daemon's `downloads.addTorrent` reads `rateLimitBps` from the
TOP LEVEL of params (`crates/vdm-rpc/src/lib.rs:790-812`), so the
limit field is silently DROPPED for magnet adds today, while the §1.1
parity matrix marks Swift "Speed limit ✓". Same class as the
SwiftUI-copy's documented fix ("the AppKit copy's ignored key" —
`macos-swiftui/.../RpcClient.swift:260`). Fixing the add path without
fixing this would ship a knowingly false ✓ — it rides this stage.

## 1. Wire truth (all already supported by the shipped daemon — zero engine/RPC change)

- `downloads.add` → `options.filename` (string), camelCase-tolerant
  parse into `HttpOptions.filename: Option<String>`
  (`crates/vdm-core/src/engine/task.rs:33`); `options.quality`,
  `options.rateLimitBps` as today.
- `downloads.addTorrent` → TOP-LEVEL `torrentPath` (file path) or
  `magnet`, TOP-LEVEL `rateLimitBps`, optional `outDir`/`filePriorities`
  (`crates/vdm-rpc/src/lib.rs:1008-1019`). The `options` key the AppKit
  copy sends today is ignored by the daemon.
- In-process surfaces (`add_download(&url, HttpOptions)`) already carry
  `filename` in `HttpOptions` — the gtk3/SwiftUI/Qt trees close this
  gap by binding a real input to that field; this stage does the same
  on the three remaining trees.

## 2. G1/G2/G3 — filename override (HTTP add path only, mirroring gtk3/SwiftUI/Qt)

Rules (identical semantics on all three surfaces):

1. A real always-visible input in the add bar, placeholder
   `filename (optional)`, laid out between the limit field and the Add
   action. **Win32:** a new `IDC_EDIT_FILENAME` (const 117) EDIT —
   width 120 layout px — whose `make_edit` call is CREATED between the
   `edit_limit` creation (`main.rs:1336`) and the `btn_add` creation
   (`main.rs:1339`), because `IsDialogMessageW` TAB order follows
   creation/Z-order (§5.1). The layout offset chain becomes: quality
   `+url_w+8` w64, limit `+url_w+80` w64, filename `+url_w+152` w120,
   Add `+url_w+280` w72, trailing margin 8, left `PAD` 16 →
   `url_w = width - s(376.0)` in `layout_children` (`main.rs:501-523`);
   the `App` struct literal (`main.rs:1412-1438`) and the struct
   definition gain `edit_filename: HWND`, with a sane initial
   `make_edit` coordinate matching the new chain. **Slint:** a new
   `LineEdit` bound to a new `add-filename` in-out property, width
   130px (min-width math holds: fixed items ≈ 404px at the 760px
   floor, URL keeps ≈ 356px). **AppKit:** a new `NSTextField` via the
   existing `setupInput`, explicit width 140.
2. On add: trimmed; empty → `None`; non-empty → the override. It binds
   ONLY the HTTP add path. Magnet and .torrent adds keep their existing
   signatures (the engine's `add_torrent` has no filename parameter —
   identical to the gtk3/SwiftUI/Qt closures of this gap).
3. After a successful add the URL field clears exactly as today; the
   filename field (like quality/limit) KEEPS its value — gtk3 behavior
   (`gtk3/src/main.rs:411` clears URL only) is the parity reference.
4. AppKit `RpcClient.add` grows `filename: String?` → `options
   ["filename"] = f` when non-empty (mirrors the SwiftUI copy,
   `macos-swiftui/.../RpcClient.swift:239-243`).
5. **AppKit add-bar fit (gate-0021 REQ finding):** pin explicit widths
   for the previously width-less quality/limit fields (64pt each,
   mirroring `labeledField`'s fixed-width pattern,
   `AppController.swift:215-226`) so the Auto Layout system stays
   satisfiable at the 980pt default window (948pt add bar: url≥560 +
   64 + 64 + 140 + Add + 4×8 spacing ≈ 930 ≤ 948). **AppKit theming
   (gate-0021 INT finding):** the new `filenameField` MUST join the
   hard-coded themable-field array in `applyTheme()`
   (`AppController.swift:518`) or it renders unthemed.

## 3. G4 — AppKit local .torrent path add

1. In `addDownload()`, after the `magnet:` branch and before the HTTP
   branch: if the trimmed URL has NO URL scheme (`!url.contains("://")`)
   AND (ends in `.torrent` OR `FileManager.default.fileExists(atPath:)`)
   — call a NEW `RpcClient.addTorrent(path:limitBps:)` sending TOP-LEVEL
   `["torrentPath": path]` + `rateLimitBps` (the SwiftUI copy's exact
   shape). The scheme guard (gate-0021 ATKR finding) keeps remote
   `https://…​.torrent` links on the HTTP-download path instead of
   misrouting them into a doomed local `fs::read` — deliberately
   stricter than the win32/slint/gtk3 historical heuristic (their
   remote-.torrent wart is observed, recorded here, and NOT touched:
   outside this stage's rows). This mirrors the URL-field add pattern
   and makes the add-bar placeholder's existing promise true.
2. Failures surface verbatim into the URL field exactly like the other
   branches (no silent fallback, no magnet rewrite of a failed path
   add).

## 4. G3b — AppKit magnet limit truth fix

`addTorrent(magnet:)` sends `rateLimitBps` at the TOP LEVEL (same new
signature shape as the path variant); the dead `options: [:]` key is
deleted. The §1.1 "Speed limit ✓" cell becomes true for magnets.

## 5. G5 — Win32 Enter-to-add + TAB traversal

1. The message loop becomes
   `GetMessageW → if !IsDialogMessageW(hwnd, &mut msg) { TranslateMessage; DispatchMessageW }`
   — the platform-standard dialog-translation path. All EDITs and
   BUTTONs already carry `WS_TABSTOP` (`main.rs:388,413,415`), so TAB
   traversal follows creation order: add bar (URL → quality → limit →
   filename → Add) → header buttons → settings panel.
2. `IsDialogMessageW` routes Enter (no default button exists) as
   `WM_COMMAND` with `IDOK`. The wndproc gains an `IDOK` branch BEFORE
   the `BN_CLICKED` block: it triggers `add_download` ONLY when the
   focused control is one of {`IDC_EDIT_URL`, `IDC_EDIT_QUALITY`,
   `IDC_EDIT_LIMIT`, `IDC_EDIT_FILENAME`, `IDC_BTN_ADD`} — Enter in the
   add bar adds (the parity-matrix "Enter-to-add" behavior), Enter in
   settings fields does NOT add (no surprising side effects), Space on
   a focused button still clicks it.
3. **windows-rs 0.62 import truth (gate-0021 INT finding):**
   `IsDialogMessageW`, `GetDlgCtrlID`, `IDOK` live in
   `windows::Win32::UI::WindowsAndMessaging`, but `GetFocus` lives in
   `windows::Win32::UI::Input::KeyboardAndMouse` (its feature is
   already enabled — import path only). `IDOK` is a `u32` const and
   `GetDlgCtrlID` returns `i32` while control IDs are `usize` — the
   comparisons use explicit `as usize` casts (default-level clippy has
   no cast lint; the raw mismatched types are a build break).
   `IDOK` (1) cannot collide with the 101+ control IDs; the branch
   returns `LRESULT(0)` unconditionally so the existing `BN_CLICKED`
   handling is untouched.

## 6. G6 — Win32 per-paint brush/text-format churn → cached chrome

1. `D2d` grows `rt_gen: u32`, bumped on every render-target
   (re)creation in `ensure_target` — brushes are target-bound objects
   and must not outlive a device-loss recreation.
2. A `Chrome` cache in `WndData` holds:
   - `brushes: Option<Brushes>` keyed by `(rt_gen, (prefs.seed,
     prefs.dark))` — rebuilt when the target is recreated or the
     scheme changes (`retheme()` derives the scheme from exactly that
     pair). `Brushes` gains a `tertiary` field, and the per-row STATE
     CHIP brushes in `draw_cards` (`main.rs:929-936`) switch from
     per-row `CreateSolidColorBrush` to the cached
     `primary/tertiary/error/on_surface_variant/sec_container` set —
     the gate-0021 ATKR/FALS/REQ finding that the register row is only
     partially closed otherwise (per-row churn survives a 10-brush
     cache). A rebuild failure resets the target exactly like today's
     `make_brushes` failure path.
   - `fonts: Option<Fonts>` keyed by the DPI scale `k = dpi / 96.0` —
     the seven distinct `IDWriteTextFormat`s the paint path creates
     today (`(20,true) (16,true) (14,true) (12,false) (11,true)
     (11,false) (16,false)` at `main.rs:793-907`). `IDWriteTextFormat`
     is factory-scoped (not target-scoped), so it survives target
     recreation and does not key on `rt_gen`.
3. `paint()` consults the cache. **Borrow pattern (gate-0021 INT
   finding):** `draw_cards` takes `&mut WndData` (it pushes zones), so
   the cached `Fonts`/`Brushes` are `#[derive(Clone)]` (COM wrappers —
   clones are cheap AddRef refs) and CLONED OUT at the top of `paint()`
   into the existing local-variable call shape, avoiding E0502. Every
   cache field must be genuinely read by the cache-hit check (a
   written-never-read field is a `dead_code` clippy failure under
   `-D warnings`).
4. No drawing behavior changes — identical sizes/weights/colors,
   created once per (scheme, dpi, target) instead of per frame/per row.
5. Win7 mirror: unaffected (frontend/win32 is not in the win7
   workspace — mirror scope is daemon+NMH).

## 7. Witnesses (existing CI only — no new jobs, no required-check changes)

| Surface | Witness | Job (existing, name immutable) |
| --- | --- | --- |
| Win32 | fmt + clippy `-D warnings` + release build | `Windows frontend (Win32 + Direct2D)` |
| Slint | workspace build + clippy (root member) | `Test (ubuntu-latest)` / `Test (windows-latest)` / `Test (macos-latest)` + `Clippy` |
| AppKit | `swift build` | `macOS frontend (Swift + AppKit)` |

Honest local-verification boundary (unchanged from gates 0004/0013):
the dev sandbox is Linux — no MSVC, no Swift toolchain. Local checks:
`cargo fmt --check` on the win32 standalone workspace (fmt needs no
compile), full local build/clippy for the slint member via the root
workspace, SOURCE REVIEW ONLY for macos-app (the swift-frontend job is
the compile witness). No UI unit tests are added: consistent with how
gtk3/SwiftUI/Qt closed the same gaps (compile + structural review;
these are input-binding changes with no isolated logic to pin). The
runtime half stays the owner's D5:A moment (§3 of the gates doc).

## 8. Out of scope (recorded, not silently dropped)

- The egui reference's dead `add_filename` field (§1.1 note) — the
  shipped surface, NOT a §4 register row; touching it is release-train
  business, not pre-gate business.
- The win32/slint/gtk3 remote-`.torrent`-URL heuristic wart (a remote
  link ending in `.torrent` falls into their local-path branch and
  fails the read) — pre-existing behavior outside this stage's rows;
  recorded here, AppKit's new branch takes the stricter scheme-guarded
  form (§3.1).
- Android promotion-lane UI items (quality preset, typed-magnet entry,
  BT p/s line, settings UI) — owned by the promotion stage, D5:A-gated.
- The release-mode APK size delta measurement — owned by the Android
  gate (§4 row 7).
- Any release.yml / version / tag / required-check contact; any change
  to `S12-PROMOTION-GATES.md` §2/§3 (packaging plan and
  owner-verification protocol stay as prepared).
- S9-W2, T1/T3, S10 — owner-gated lanes, untouched.

## 9. Doc truth at close (C3, one commit)

1. `S12-PROMOTION-GATES.md`: §1.1 "Filename override" cells → ✓ for
   Win32/Slint/AppKit with file pointers; "Local .torrent path" Swift
   cell → ✓ (scheme-guarded, stricter than the in-process heuristic);
   "URL entry" Win32 cell gains the Enter-to-add + TAB note (the
   gtk3/SwiftUI/Qt cells in that row already carry theirs — gate-0021
   REL finding); §1.1 "Speed limit" Swift magnet note (G3b made the ✓
   true); §4's four open rows → CLOSED with the implementing SHAs
   (G3b recorded inside the filename/§1.1 notes).
2. `docs/DESIGN-MATERIAL-YOU.md:81`: the Win32 note's enumerated
   control list gains filename (gate-0021 FALS finding — it says
   "native EDITs for URL/quality/limit" today).
3. `docs/RPC.md:68`: the `downloads.addTorrent` row drops the dead
   `options` param and documents the three real top-level knobs
   (`rateLimitBps`, `outDir`, `filePriorities`) — gate-0021 FALS
   finding; the only live sender of the dead key was the AppKit copy
   G3b deletes.
4. `harness/RUNBOOK.md`: a short Win32/Slint/AppKit preview-truth
   block (the no-MSVC / no-Swift sandbox limits + which CI job is each
   tree's compile witness) — gate-0021 REL finding.
5. `harness/MEMORY.md`: the session-28 entry QUOTES the owner
   directive verbatim ("Continue with the next stage", 2026-11-30,
   scope = the open §4 rows only) so the stage's provenance survives
   context loss — gate-0021 REL finding; the gate-0021 assessment
   record cites it too.
6. ROADMAP S12 cell gains the gap-closure line; issue #16 comment.
   No other docs claim these surfaces shipped anything — the preview
   trees' READMEs stay honest (preview status unchanged).
