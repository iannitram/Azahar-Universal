# Roadmap

From `SPEC.md` to this fork's 1.0: save-relay save sync built into Azahar on Android, so a 3DS save moves between the owner's New 3DS XL and Azahar-Universal on the Galaxy Tab S12+. Everything else is upstream Azahar's (its milestones: https://github.com/azahar-emu/azahar/milestones). How the code is laid out: `docs/code-map.md`. This fork's 1.0 is part of save-relay's 1.0 (Must M21, save-relay#396).

Drafted at Spec on 2026-12-05; `SPEC.md` and the peers were approved the same day (owner ruling 2026-12-05), which added M10-M13 and their issues. Carbon audit and full roadmap revision on 2026-12-18 against `master` (`681fcb46`).

Updated: 2026-12-18

features:
- sync-link: save-relay's Android library linked into the app, pinned with a checksum, its licence shown (#2) (release: 1.0)
- app-identity: Installs as "Azahar Universal" with its own application id, beside the official Azahar (#15) (release: 1.0)
- save-map: Azahar's per-title save folder mapped to save-relay's save set, relay game `3ds-<title id>`, with every title's extdata always (#3, #16, #61) (release: 1.0)
- sync-hooks: Pull on game start, push on quit, the open-elsewhere mark until quit, a checkpoint push in the background, every game on with a per-game off switch (#4, #12, #17, #26, #31, #32, #38, #44, #55) (release: 1.0)
- sign-in: The Save sync settings screen for Dropbox, Google Drive and Nextcloud, Custom Tab return and re-auth flow (#5, split into #27, #28, #29, plus #30, #36, #41, #45) (release: 1.0)
- conflict: Newest wins, the older copy kept as a backup to restore from the game's menu, 10 per game (#6) (release: 1.0)
- two-cloud-mirror: Optional second-cloud mirror (Dropbox/Google Drive) in Save sync settings with pending catch-up notices (save-relay#732 / X24, PR #68) (release: 1.0)
- game-library: Android 3DS Game Library installer over mirrored clouds with failover, space checks, and protected-save guards (save-relay#733 / X25, PR #67) (release: 1.0)
- upstream-sync: Upstream Azahar taken by merge, never cherry-pick (#7) (release: 1.0)
- ci: The fork's Android build and tests in CI (#8, #43, #48) (release: 1.0)
- device-gate: The owner's round trip on the New 3DS XL and the Galaxy Tab S12+ (#9, save-relay#399, save-relay#735) (release: 1.0)
- design-pass: The design pass on the save-sync screens, the last stage before 1.0 (#10) (release: 1.0)
- desktop-sync: Sync in desktop Azahar on Windows and Linux (#11, save-relay#397) (release: after-1.0)

One line per feature, in the pipeline's block format: `- <id>: <title> (release: 1.0|after-1.0)`. Every issue carries exactly one `feature:<id>` label and the milestone `1.0` or `After 1.0`.

## Current State (2026-12-18 Audit)

All core 1.0 Android code (`M1`-`M13`, plus `save-relay#732` two-cloud mirror and `save-relay#733` 3DS Game Library) and Waves 4-10 Swarm hardening (`PR #69`, `PR #73`, `PR #74`, `PR #75`, `PR #76`, `PR #77`, `PR #78`) are merged on `master`, backed by 19 main Kotlin modules in `saverelay/`, 4 linked-only bridge modules in `src/saveRelay/`, 15 JVM unit-test files (222 `@Test` methods), and 1 instrumented smoke test (`SaveRelaySmokeTest`, 3 `@Test` methods).

### Spec Compliance Matrix (M1-M13, S1-S2)

| Spec | Requirement | Issues / PRs | Code | Verification / Remaining Gate |
|---|---|---|---|---|
| M1 | Save sync settings (Dropbox, GDrive, Nextcloud sign-in/out) | #5, #27, #28 (closed), #29, #30 (closed), #36, #45; PRs #35, #40, #51, #52, #63, #66, #74, #75, #76, #77, #78 | Complete | JVM tests pass (incl. Nextcloud `:` check, Turkish locale, `Retry-After` guard, Material3 Nextcloud password toggle, `SaveRelayAccount` fail-fast `init`); S12+ Chrome Dropbox passed; owed: Nextcloud live container (#29), Firefox-default Custom Tab (#45), re-auth (#36), email vs display-name ruling (#27), device gate (#9) |
| M2 | Pull newest save before game starts | #4, #26 (closed); PRs #25, #34, #75, #76 | Complete | JVM tests + S12+ WebDAV pull verified; full 3-service + 3DS XL round trip owed (#9) |
| M3 | Push save on game quit | #4, #32 (closed); PRs #53, #74, #75, #76, #77 | Complete | JVM tests + S12+ WebDAV quit push verified; real in-game save change + 3DS XL round trip owed (#9) |
| M4 | Open-elsewhere mark until quit + background checkpoint | #4, #12, #31, #38, #44, #55 (sub-issues closed); PRs #33, #37/#46, #54, #60, #65, #74, #75, #76, #77 | Complete | JVM tests + S12+ Home/force-stop/failed-checkpoint verified; real in-game flush before `onStop` owed (#9) |
| M5 | Conflict: newest wins, older copy restorable from game menu | #6; PRs #39/#46, #74, #75, #76, #77, #78 | Complete | JVM tests (including tie/unparseable wording, trimmed timestamps & RFC 3339 UTC labels) + `BackupsMenu` spinner + S12+ newer-local, newer-remote, tie, restore verified; device gate (#9) |
| M6 | Safe failure handling + offline start with plain notice | #4, #26 (closed); PRs #34, #69, #74, #75, #76, #77, #78 | Complete | Hardened two-pass atomic `recover()` + `rollbackSwaps()` (`hadPending` tracking), strict-scope `checkIncoming()`, `DocumentsSaveFs` SAF column `IOException`, `SyncSession` `stateLock`/`cancel()` guards, `KeepAliveWorker` `Result.retry()`, and unlimited default `RelayHttp` `callTimeoutMs`; device gate (#9) |
| M7 | Title-for-title 3DS layout map (`3ds-<titleid>`) | #3 (closed); PRs #14, #22 | Complete | JVM tests pass; real New 3DS XL parity owed (#9) |
| M8 | save-relay MIT licence/NOTICE in app; GPL-3.0; no game data | #2, #8, #43 (closed); PRs #19, #20, #47, #77 | Complete | Smoke test passed on S12+; `licenses.xml` escaped & full backup/device-transfer exclusions landed; awaiting published `.aar` pin (#2) and `android` CI pin (#8, patch posted on #72) |
| M9 | Upstream Azahar taken by real merge, hooks tested | #7; PRs #24, #56, #77 | Complete | First `--no-ff` merge (`sync/2026-12-16`, 29 commits, 0 conflicts) landed; `docs/upstream-sync.md` refreshed; confirm external daily fork-sync registry entry |
| M10 | All games sync once signed in + per-game off switch | #17 (closed); PRs #66, #74, #77 | Complete | `TitleSyncPrefsTest` passes (incl. corrupt `.properties` fallback); atomic `.tmp` + `fsync` + move persistence; device gate (#9) |
| M11 | Own app name ("Azahar Universal") & applicationId | #15 (closed); PR #18 | Complete | Verified installed beside official Azahar on S12+ |
| M12 | Cap at 10 backups per game, dropping oldest first | #6; PRs #39/#46, #74 | Client cap enforced | Client `BackupList.parse` caps at 10 and rejects blank entries; server-side `save-relay` `retain_entries` currently excludes conflict losers from 10-cap (needs owner ruling / `save-relay` fix) |
| M13 | Sync every title's extdata always (never shared extdata) | #16, #61 (closed); PRs #23, #62, #75, #76, #77 | Complete | `save_sync.cpp` exact bit-1 mask + JNI guards, exheader multi-ID & pending extdata preservation verified in JVM tests; real extdata title owed (#9) |
| S1 | Skip list of unsafe titles with plain reason | Not filed | Not started | Optional 1.0 Should; decide before 1.0 freeze |
| S2 | Per-game "Sync now" in game menu | Not filed | Not started | Optional 1.0 Should (settings-level mirror "Sync now" exists via PR #68) |

### Landed Cross-Repo Extensions (Unmapped Prior to 2026-12-18)

- **Two-cloud mirror (`save-relay#732` / X24, PR #68, PR #73, PR #75, PR #76, PR #77, PR #78):** Optional second cloud (Dropbox or Google Drive) in Save sync settings with loopback OAuth (`cancelActive()` & `accept()`/`finish()` exception separation), plain-word status, manual "Sync now" catch-up, busy-guard, and `data.mirror.pending` notices. Owes `#71` patch apply, S12+ verification (`save-relay#735`), and post-`rc.4` `.aar` pin.
- **3DS Game Library installer (`save-relay#733` / X25, PR #67, PR #73, PR #76, PR #77, PR #78):** `GameLibrary.kt`, `SaveRelayGameLibrary.kt`, and `GameLibraryDialog.kt` for installing/removing published 3DS titles over mirrored clouds with failover (including fallback `progress()` polling), space checks, live progress polling, `handedOff` dialog lock & `threw` error guards, TalkBack accessibility (localized action descriptions, `maxLines = 2`, non-focusable dividers), narrow-width layout safety, `Locale.ROOT` ROM scanning, and protected save-folder guards. Owes upgraded `SettingsFragmentPresenter.kt` + `strings.xml` patch apply (#71), S12+ verification (`save-relay#735`), and post-`rc.4` `.aar` pin.

## Milestones

- **1.0:** #2-#10, #12, #15-#17, #26-#29, #36, #45, plus `save-relay#732` (X24) and `save-relay#733` (X25). Done when `#71`/`#72` patches apply, `save-relay` publishes the Android `.aar` (#2, #8), and the owner's device gate (#9, `docs/device-gate.md`) passes. Then save-relay's gate G12 (save-relay#399) and X27 (save-relay#735) can close.
- **After 1.0:** #11 (desktop Azahar on Windows and Linux, including SteamOS). Also after 1.0, outside this repo: other emulators and forks (save-relay#395), Nextcloud or Google Drive on the console (save-relay#398), and the save manager app (save-relay#403).
- **Not planned:** macOS and iOS (owner ruling 2026-12-15: "We'll probably never run Azahar on Maco OS or iOS"). This fork builds, checks and plans nothing for them; the macOS and iOS CI jobs run only by hand (`workflow_dispatch`, #48).

## Execution Waves

Each wave's independent workstreams run in parallel; a later wave waits for its prerequisites (see issue `Blocked by` lines for exact ordering).

| Wave | Scope & Issues | Status | Concrete Exit Criteria |
|---|---|---|---|
| **Wave 1: Fork plumbing** | #7 upstream sync, #8 Android CI, #2 link save-relay, #15 own app id/name, #43 linked CI, #48 drop macOS/iOS CI | **Code landed** (#15, #43, #48 closed; #2, #7, #8 await external pin/registry) | Fork builds linked in CI, installs beside official Azahar, merges upstream via `--no-ff`. Remaining: pin published `.aar` (`sha256` in `save-relay.properties`), disable upstream `Detect first-time contributors` workflow, confirm daily fork-sync registry (#7). |
| **Wave 2: Save map & Sign-in** | #3 save map, #16/#61 extdata, #5 (#27 Dropbox, #28 GDrive, #29 Nextcloud), #30 OkHttp WebDAV, #36 Sign in again, #41 debug cleartext, #45 Custom Tab | **Code landed** (#3, #16, #28, #30, #41, #61 closed; #5, #27, #29, #36, #45 owe checks) | All three providers + re-auth + Custom Tab + WebDAV host merged with JVM tests. Remaining: live Nextcloud container check (#29), email vs display-name ruling (#27), on-device checks consolidated in Wave 11. |
| **Wave 3: Sync hooks, Conflicts & Mirrored Extensions** | #4 launch/quit/mark, #26 follow-ups, #31 first-boot mark, #32 keep-alive, #12/#38/#44/#55 background checkpoint, #17 per-game switch, #6 conflicts/backups, X24 mirror (PR #68), X25 Game Library (PR #67) | **Code landed** (#17, #26, #31, #32, #38, #44, #55 closed; #4, #6, #12 owe checks) | Full sync lifecycle, keep-alive foreground service, conflict resolution, backups menu, two-cloud mirror, and Game Library core merged. |
| **Wave 4: Carbon Hardening & Doc Sync** | Carbon adversarial review fixes, `ROADMAP.md` & `docs/code-map.md` refresh, `docs/device-gate.md` draft | **Merged (`PR #69`)** | R8 keep rules, two-pass swap rollback, `SyncSession` race fix, `SyncEngine` `apply()`/`needsSignIn`, `GameLibrary` cancel/path guards, `BackupsMenu`, `SignInReturnActivity`, `RelayHttp`, `Conflict` RFC 3339 + 10-cap, `SaveRelayAccount` `SO_REUSEADDR`. |
| **Wave 5: Mirror & Game Library Polish + Patch Prep** | X24 mirror busy-guard & re-auth row, X25 Game Library live progress + SAF scan, `#70` closed, `#11` macOS dropped, `#71`/`#72` patches posted | **Merged (`PR #73`)** | Mirror busy-guard + Game Library progress/SAF landed; verified `git apply` patches posted on `#71` (`SettingsFragmentPresenter.kt`) and `#72` (`.github/workflows/android-fork.yml`). |
| **Wave 6: Pre-Release Polish & Swarm Hardening** | Carbon P0 compile fix (`SettingsActivity.ARG_MENU_TAG`) & `SaveSyncScreen.openPage` guards, Neon `#6` tie-case conflict wording & RFC 3339 UTC backup labels (+4 JVM tests), Hydrogen `SaveSet` / `SaveSyncKeepAlive` / `TitleSyncPrefs` hardening & `docs/code-map.md` refresh | **Merged (`PR #74`)** | P0 `SignInReturnActivity` compile error fixed; `openPage()` guarded; `#6` tie wording + 207 JVM `@Test` methods green; `SaveSet` Pass 1 `recover()` + `rollbackSwaps()` + strict-scope `checkIncoming()`, `KeepAliveCounter` + `doWork()` guards, and `TitleSyncPrefs` atomic `.tmp` + `fsync` + move landed. |
| **Wave 7: Design Pass & Core Hardening** | Neon `#10` string extraction (`save_relay_strings.xml`), Hydrogen `DocumentsSaveFs` / `SaveSet` `hadPending` rollback / `SyncSession` nullable prompt handle, Carbon `SaveRelayAccount` `safeRelay` & `FOREGROUND_TIMEOUT_MS` + `RUN_USER_INITIATED_JOBS` | **Merged (`PR #75`)** | String resources extracted, `hadPending` rollback landed, nullable `showPrompt` handle + `safeRelay` + `RUN_USER_INITIATED_JOBS` merged (208 JVM `@Test` methods). |
| **Wave 8: Compile Fixes, TalkBack/UI Polish & Regression Tests** | Carbon P0 `GameLibraryDialog` compile fixes + poller/SAF/session/loopback hardening, Neon `#10` TalkBack/48dp/narrow-width/dialog-lifecycle fixes across `GameLibraryDialog`, `SaveSyncScreen`, `BackupsMenu`, `SaveSync`, Hydrogen ktlint cleanup + 5 JVM regression tests & `docs/code-map.md` refresh | **Merged (`PR #76`)** | 2 P0 compile blockers resolved; TalkBack & narrow-phone UI polish landed; `DocumentsSaveFs`/`SyncSession`/`SaveRelayAccount` hardened; ktlint clean; 213 JVM `@Test` methods green. |
| **Wave 9: Native Exheader Fix, R8/SAF/Dialog/Mirror Hardening & Release Docs** | Hydrogen P0 `save_sync.cpp` bit-1 mask & JNI guards + R8 full-mode keep rules + `RelayHttp`/`SaveRelayLink`/`OkHttpRelayHost`/`SaveSyncKeepAlive`/`TitleSyncPrefs`/`Conflict` hardening + 6 JVM tests, Carbon `GameLibraryDialog`/`SaveRelayAccount`/`DocumentsSaveFs`/`GameLibrary`/`SaveSyncAccount` fixes, Neon backup/extraction exclusions, `licenses.xml` escapes & `docs/` refresh | **Merged (`PR #77`)** | P0 extdata bitmask fixed; R8 full-mode, SAF, dialog, loopback & failover hardened; backup exclusions & docs current; 219 JVM `@Test` methods green. |
| **Wave 10: ktlint Fix, Carbon/Neon Hardening, Upgraded `#71` Patch & Tests** | P0 `GameLibraryDialog.kt:389` ktlint fix, Carbon `SaveRelayAccount` fail-fast `init` + `RelayHttp` unlimited default `callTimeoutMs` + `GameHelper` `Locale.ROOT` + upgraded `#71` patch (`Game library` entry point, `isAnySaveSyncBusy`, idle `refreshMirrorStatus`, null-account fallback, `strings.xml` `"tablet"`->`"device"`), Neon `#10` Material3 Nextcloud password toggle + `BackupsMenu` spinner + `GameLibraryDialog` localized a11y, Hydrogen +3 JVM tests & docs refresh | **Merged (`PR #78`)** | P0 ktlint CI blocker fixed; Carbon/Neon hardening landed; upgraded `#71` patch posted; 222 JVM `@Test` methods green. |
| **Wave 11: Final 1.0 Release Gate, Local Patches (`#71`/`#72`), `.aar` Pin & Hardware Verification (Current Wave)** | Apply `#71`/`#72` patches locally, pin published `save-relay` `.aar` (`#2`, `#8`), owner rulings (`#6` M12 server cap, `#27` email display, S1/S2), live Nextcloud container check (`#29`), Hardware Device Gate (`#9`, `docs/device-gate.md`, `save-relay#399`, `save-relay#735`) | **Active (2026-12-18)** | `#71`/`#72` patches applied; `android-linked` green on pinned `.aar` + minified `relWithDebInfo` build check; `#29` Nextcloud container check posted; release candidate passes every step in `docs/device-gate.md` on New 3DS XL + Galaxy Tab S12+. |
| **Wave 12: Post-1.0 Desktop Sync** | #11 (Windows & Linux including SteamOS, Qt front end `src/citra_qt/`, save-relay#397) | **After 1.0** | Desktop Azahar links save-relay's desktop library and syncs per-OS/package user folders (`save-relay#393`). |

Peer code: the Tandem import (GPL-3.0, `PEERS.md`) is the base for #3's Azahar layout and config reading.

## Mac, PC and Linux (R04)

- **1.0 is Android only** (owner ruling 2026-12-05). Our delta touches only `src/android/`; upstream's desktop builds (Windows, Linux) and its libretro core keep building from upstream's own CI unchanged, with no sync in them; the macOS and iOS jobs run only by hand (#48).
- **After 1.0:** desktop Azahar sync (#11) in the Qt front end (`src/citra_qt/`) on Windows and Linux (including SteamOS), linking save-relay's desktop library; the user folder differs per OS and per package (native, Flatpak, AppImage), which save-relay#393's layout map lists.

## Risks & Mitigations

- **Published `.aar` lag (`save-relay#375`) & post-`rc.4` API drift:** `v1.0.0-rc.3` has no `.aar` asset, `v1.0.0-rc.4` has no GitHub release, and `save-relay.properties` still has `sha256=` empty. PRs #67 and #68 call `gameFiles*` and `mirror*` bindings that require a post-`rc.4` commit; `android-linked` in `android-fork.yml` must track a compatible `SAVE_RELAY_REF` until the first `.aar` release ships.
- **Minified build reflection stripping:** `SaveRelayLink`, `SaveRelayAccount`, `SaveRelayGameLibrary`, `SaveRelayHost` implementations, `ExheaderReader`, and `KeepAliveWorker` are accessed via reflection/JNI/WorkManager. Keep rules in `proguard-rules.pro` and a minified CI build check prevent silent release-build regressions.
- **M12 server-side backup cap mismatch:** Tablet run 3 on #6 observed `save-relay`'s `retain_entries` excluding conflict-loser backups from the 10-entry cap. `BackupList.parse` now enforces a 10-entry display cap on Android, while server-side retention awaits an owner ruling / `save-relay` update.
- **Upstream moves fast:** Each upstream sync (`docs/upstream-sync.md`, #7) uses a real `--no-ff` merge and re-runs the fork's unit and linked builds in CI; `android-37.0` local SDK workaround (`docs/save-relay.md`, #57) stays local until upstream bumps `compileSdk`.
- **Force-stop & mid-write interruption:** Background checkpoints (#12), `WorkKeepAlive` (#32), torn-save resume guards (#38), durable `checkpoint-failed` flags (#55), two-pass atomic `recover()` + `rollbackSwaps()` recovery (`hadPending` tracking) and strict-scope `checkIncoming()` in `SaveSet`, `DocumentsSaveFs` SAF hardening, `SyncSession` `stateLock`/`cancel()` guards, and atomic `.tmp` + `fsync` + move writes in `TitleSyncPrefs` protect saves and preferences against process kills and partial SAF failures.
- **App id & licence compliance:** Each upstream merge must preserve `io.github.iannitram.azahar_universal` (`applicationId`), `"Azahar Universal"` (`app_name`), and save-relay's MIT `LICENSE`/`NOTICE` in the APK (`M8`, `M11`).
