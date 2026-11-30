# Assessment 0021 — S12 promotion-gap fixes (pre-gate §4 row closure)

**Date:** 2026-11-30 (session 28). **Stage:** S12 sub-stage — close the
four open §4 gap-register rows of `docs/SPECS/S12-PROMOTION-GATES.md`
(six surface gaps, G1–G6 + the folded G3b truth fix) across the three
remaining preview trees (Win32/D2D, Slint, Swift/AppKit).
**Authorization:** owner directive "Continue with the next stage"
(2026-11-30, in-chat, session 28) — quoted verbatim here per the REL
condition; scope read as the pre-gate §4 work because D5:A (round 7
defer) blocks every other lane and the register's owning-step column
binds these fixes BEFORE each surface's promotion gate. Spec:
`docs/SPECS/S12-PROMOTION-GAP-FIXES.md` (committed with this record,
BEFORE any implementing commit — spec-first).

## Panel (five-role, independent dispatch, identical evidence packs)

| Role | Verdict | Findings |
| --- | --- | --- |
| ATKR (red team / security) | PROCEED | 2 low |
| FALS (skeptic / docs-vs-truth) | PROCEED-WITH-CONDITIONS | 3 med, 1 low |
| REQ (requirements guardian) | PROCEED-WITH-CONDITIONS | 3 med, 3 low |
| INT (integration adversary) | PROCEED-WITH-CONDITIONS | 1 med, 5 low |
| REL (release blocker / SRE) | PROCEED-WITH-CONDITIONS | 5 low |

**Consensus: zero BLOCK → GATE PASSES.** 20 findings, none blocking;
all folded into the spec before this commit (the spec text above IS the
post-fold version).

## Conditions and their dispositions (all folded into the spec)

1. **[ATKR/FALS/REQ, med] G6 incomplete coverage** — `draw_cards`
   creates a chip brush PER ROW PER PAINT (`main.rs:936`); a
   10-brush + 7-format cache leaves the register row partially closed.
   → Spec §6.2: `Brushes` gains `tertiary`; chips draw from the cached
   set (primary/tertiary/error/on_surface_variant/sec_container).
2. **[INT, med] `GetFocus` module trap** — windows-rs 0.62.2 puts
   `GetFocus` in `Win32::UI::Input::KeyboardAndMouse`, not
   `WindowsAndMessaging` where the spec's other three symbols live.
   → Spec §5.3 pins both import paths + the `IDOK`/`GetDlgCtrlID` cast
   requirements.
3. **[FALS/REQ, med] §9 doc-truth omissions** — `DESIGN-MATERIAL-YOU.md:81`
   (enumerated EDIT list) and `docs/RPC.md:68` (dead `options` param on
   the addTorrent row) both go stale without this stage. → Spec §9.2/§9.3.
4. **[REQ, med] AppKit add-bar Auto Layout risk** — quality/limit had
   no explicit widths; adding a 140pt field risks unsatisfiable
   constraints at the 980pt default window. → Spec §2.5: pinned 64pt
   widths + the computed fit.
5. **[INT, low] AppKit theming array** — the new field must join
   `applyTheme()`'s hard-coded field list or ships unthemed. → Spec §2.5.
6. **[ATKR/FALS/REQ/INT, med/low] Win32 geometry + creation-order
   mechanics** — the `url_w` formula rewrite (+76px), the offset chain,
   the `make_edit` creation position (TAB order is Z-order), and the
   `App`/`WndData` literal updates are now explicit. → Spec §2.1.
7. **[INT, low] E0502 borrow conflict** — cached `Fonts`/`Brushes`
   passed into `draw_cards(&mut WndData)`. → Spec §6.3: `#[derive(Clone)]`
   + clone-out at the top of `paint()`.
8. **[INT, low] dead_code trap** — every cache field must be genuinely
   read by the cache-hit check under `clippy -D warnings`. → Spec §6.3.
9. **[ATKR, low] AppKit remote-`.torrent` misroute** — the naive
   heuristic sends `https://…​.torrent` URLs into a doomed local read.
   → Spec §3.1: scheme guard on the new branch; the pre-existing
   win32/slint/gtk3 sibling wart recorded out-of-scope (§8).
10. **[REL, low] Provenance durability** — the stage's authorization
    must survive context loss. → Spec §9.5: MEMORY quotes the directive
    verbatim; this record cites it (done, above).
11. **[REL, low] §1.1 URL-entry Win32 cell** — gains the Enter-to-add
    note at close (the sibling cells already carry theirs). → Spec §9.1.
12. **[REL, low] RUNBOOK preview-truth block** — the three trees'
    local-verification limits get a RUNBOOK home. → Spec §9.4.
13. **[REQ/FALS/REL, low] spec-text corrections** — `crates/` prefix on
    the task.rs citation; loop line range 1451-1455; "four open rows /
    six surface gaps" wording. → Fixed in the spec text.

## Honest boundaries

- Runtime verification of all six fixes stays the owner's D5:A moment
  (gates doc §3); this stage ships source + compile witnesses only.
- The dev sandbox is Linux: no MSVC, no Swift — win32 verified locally
  by fmt + source review (CI job = compile witness), slint fully
  locally (root member), macos-app by source review only (swift build
  = the witness).
- Zero release.yml / tag / version / required-check / engine / RPC
  contact. Rollback is a clean git revert (no persisted prefs, no
  config-format changes).
- The panel's independent verifications are recorded in their verdict
  texts (transcript, session 28): all six gap claims, the G3b wire
  bug, the witness job names, the win7-workspace exclusion, and the
  release-glob exclusion of all three trees were confirmed against
  source by multiple roles independently.

## What happens next (the C2/C3 commits this gate authorizes)

C2a Win32 (G1+G5+G6), C2b Slint (G2), C2c AppKit (G3+G3b+G4) — each
its own commit, pushed immediately; C3 doc truth per spec §9 + backup
snapshot + BACKUPS row. CI must be green on the three affected preview
jobs + all 8 required checks before C3 lands.
