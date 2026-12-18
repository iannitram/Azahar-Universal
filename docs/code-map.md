# Code map

This fork is upstream Azahar (`azahar-emu/azahar`, GPL-3.0) plus one delta: save-relay save sync in the Android app. This map covers only the delta and the upstream places it hooks into; everything else is upstream's and is not mapped here. The plan and the order of work: `ROADMAP.md`. Status words: `present` (on `master`) or `planned (#issue)`.

Drafted at Spec, 2026-12-05, against upstream `104e0d17c`. Refreshed 2026-12-07 at the move to Dev Loop: on `master` are the save layout (`saverelay/AzaharLayout.kt` and its test, imported from Tandem in #14, so the package now exists) and the app identity (#15, the `applicationId` and `app_name` lines). The rest of the delta is in open PRs (next section); each PR moves its own rows below to `present` when it merges, as the rubric asks.

## Where the Android app lives (upstream, read only for us)

| Path | What it is | Why we care |
|---|---|---|
| `src/android/app/build.gradle.kts` | the app's Gradle build: `namespace` `org.citra.citra_emu`, `applicationId` `org.azahar_emu.azahar` (`googlePlay`: `io.github.lime3ds.android`), minSdk 29, flavors `vanilla` and `googlePlay`, NDK 27, CMake at the repo root, a `downloadedJniLibsPath` for downloaded native libraries | #2 adds save-relay here; #15 gives both flavors our own `applicationId` (M11) |
| `src/android/app/src/main/java/org/citra/citra_emu/` | the Kotlin front end | all of our code |
| `.../activities/EmulationActivity.kt` | hosts a running game: `onCreate` (launch), `onNewIntent` (switch game: `NativeLibrary.stopEmulation()`), `onPause`/`onStop` (background), `onDestroy` (`isFinishing`: stop) | #4 pull before start and push after stop; #12 checkpoint on stop (background) |
| `.../fragments/EmulationFragment.kt` | the in-game menu (`R.id.menu_exit` asks, then `EmulationLifecycleUtil.closeGame()`), `EmulationState.run/pause/stop` | #4 quit path, #12 pause path |
| `.../utils/EmulationLifecycleUtil.kt` | shutdown and pause/resume hook lists | #4 registers its push here rather than editing upstream's call sites |
| `.../NativeLibrary.kt` | JNI calls into the core (`stopEmulation`, `playTimeManagerGetCurrentTitleId`, ...) | title id of the running game |
| `.../model/Game.kt` | a game in the list (`titleId`, `path`) and its launch intent | title id before launch |
| `.../adapters/GameAdapter.kt` | the game list, its long-press menu and `getGameDirectories()`, which builds the save, extdata, update and DLC paths from the title id | the save path rule #3 must match; the game menu gets "Backups" (#6) and "Sync now" (S2) |
| `.../utils/DocumentsTree.kt`, `CitraApplication.documentsTree` | the user folder, reached through the Storage Access Framework tree the player picked (`folderUriHelper`, `copyFile`, `renameFile`, `deleteDocument`) | #3 and #4 read and write saves only through this |
| `.../features/settings/` (`model/CitraSettings.kt` sections, `ui/SettingsFragmentPresenter.kt`) | the settings screens, one `SECTION_*` per screen | #5 adds a Save sync section |
| `.../fragments/LicensesFragment.kt` | the licences list | #2 adds save-relay (MIT) |
| `src/android/app/src/main/jni/` | the C++ side of the app (`native.cpp`, `id_cache.cpp`) | not touched, except `save_relay/CMakeLists.txt` (#2), which links save-relay's JNI glue only for a local checkout (`saveRelayDir`); the pinned `.aar` carries it already built |
| `.github/workflows/build.yml` (job `android`, `.ci/android.sh`) | upstream's Android build | #8 adds a fork job beside it; upstream jobs stay |

## Our delta (planned)

| Module | Owns | Status |
|---|---|---|
| `org.citra.citra_emu.saverelay` (new package under `src/android/app/src/main/java/org/citra/citra_emu/saverelay/`) | everything sync: the parts below | planned |
| `src/saveRelay/java/.../saverelay/SaveRelayLink.kt` (source set compiled only when save-relay is linked) | the one place that calls save-relay's Kotlin wrapper: one `org.saverelay.SaveRelay` per process with `OkHttpRelayHost` (#30) and save-relay's `FileCredentialStore`, folders from `SaveSyncPaths`; `SaveSync` finds it by name, so builds without save-relay stay upstream's | present (#4) |
| `saverelay/AzaharLayout.kt` | title id to save folder and relay game `3ds-<title id>`; lists a title's save files (never its `00000001.metadata`); the `SaveFs` interface; refuses bad ids and path escapes; a title's extdata folder (`extdata/00000000/<ID>/`, id from the title id unless the caller knows the exheader's), shared extdata ids refused (M13, #16). Adapted from Tandem (GPL-3.0, `PEERS.md`) | present (#14, #3, #16) |
| `saverelay/SaveSet.kt` | `SaveMap`: a title's save folder and extdata as save-relay's save set (`savedata/<file>`, `extdata/<id>/<file>` from `user/`, SHA-256 per file, sorted by UTF-8 path bytes), the relay game's manifest, and a pulled save written whole: staged, checked against its hashes, swapped in; the tablet's `00000001.metadata` and the extdata's `metadata`, `icon` and `boss/` kept, and the pull refused when the metadata is missing (extdata with no folder at all waits beside the save and is written by a later sync); a commit mark so a cut-short pull is finished or undone | present (#3, #16); called by the sync hooks (#4) |
| `saverelay/DocumentsSaveFs.kt` | `SaveFs` over the user folder's Storage Access Framework tree, asking the documents provider directly (not `DocumentsTree`, which refuses `sdmc/` paths in the vanilla build and caches listings) | present (#3) |
| `saverelay/SyncEngine.kt` | the hooks' decisions, plain Kotlin: stage the title's save set into `files/save-sync/<title id>/saves/`, pull before boot (push first when a quit push was left waiting), first sync prefers the service's copy (local to backups), later conflicts asked (or newest wins when `conflicts` is `NEWEST_WINS`, the app's setting, #6), held asked (Check again, Play anyway, Cancel), offline and failures start on the local save with a notice, the pulled set written back through `SaveMap.writeSave`; the quit push with its push-waiting flag; `checkpoint` (a push that keeps the mark, a failure noticed at the next launch) | present (#4, #12) |
| `saverelay/SaveSync.kt` | the Android side: `SaveSyncPaths`, inert unless linked and signed in, one worker thread for every sync, a `Session` per launch, dialogs and the syncing line on the emulation screen, the bounded (3 s) wait in `EmulationActivity.onDestroy`, and the background checkpoint from `onStop` (`checkpointCurrent`, #12) | present (#4, #12) |
| `saverelay/RelayClient.kt`, `saverelay/ExtdataIds.kt`, `jni/save_sync.cpp` | the save-relay calls the hooks make (`history` and `restore` added in #6) and their answer envelope (including `data.mirror.pending` for push/checkpoint mirror-behind notices, save-relay#732); every extdata id the exheader names (`ExheaderReader` over JNI into `NCCHContainer`) | present (#4, save-relay#732) |
| `saverelay/Conflict.kt` | `ConflictRule` (asked, or newest wins); `Conflict.resolve`: the copy with the newer RFC 3339 time wins, a tie or an unreadable time goes to the service's copy (save-relay's tie rule, `docs/3ds.md`); `BackupList`: save-relay's `history`, newest first, the current save left out. save-relay keeps the losing copy as a history entry and caps history at 10 (`KEEP`, its `tests/retention.rs`, `drops_oldest_first`); the app does not count to 10 | present (#6) |
| `saverelay/BackupsMenu.kt`, `SaveSync.listBackups` / `restoreBackup`, `dialog_about_game.xml` (`about_game_backups`), `adapters/GameAdapter.kt` | the game's long-press menu: a "Save backups" button (shown for a signed-in 3DS title) lists the backups, asks, then restores one; `SyncEngine.restoreBackup` stages the save set, calls save-relay's `restore`, and writes the result back as a pull does. Owed: the on-device check (tablet) | present (#6), device check owed |
| `saverelay/TitleSyncPrefs.kt`, `SaveSync.canSyncGame` / `isGameSyncEnabled` / `setGameSyncEnabled`, `dialog_about_game.xml` (`about_game_sync_switch`), `adapters/GameAdapter.kt` | per-game "Sync this game" switch (#17): every game syncs by default once signed in (Owner ruling 2026-12-05); opt-outs are stored per title ID in app-private `SharedPreferences` (`save_sync_prefs`, never in the user folder) via `TitleSyncPrefs` / `SyncPreferenceStore`, and checked in `SaveSync.open` and `SyncCoordinator` (`SyncSession.kt`) so switched-off games run with no pull, push, checkpoint, or mark. Also holds `NeedsSignInStore` for `#36` | present (#17, #36), device check owed |
| `features/settings/` Save sync section (`model/CitraSettings.kt` `SECTION_SAVE_SYNC`, `ui/SettingsFragmentPresenter.kt` `addSaveSyncSettings`, a submenu of the settings list shown only when save-relay is linked), `SettingsActivity` foreground calls, `res/` strings and the `res/xml/save_sync_*` backup rules | the list shows Dropbox (#27), Google Drive (#28), and Nextcloud (#29) with sign-in, account name, sign-out, cancel while a browser sign-in is open, the two-cloud mirror section (Add Google Drive / Add Dropbox, plain-word mirror status, Sync now with busy guard, and Remove, save-relay#732), and the last step's note | present (#27, #28, #29, save-relay#732) |
| `saverelay/SaveSyncAccount.kt` | the sign-in screen's steps, plain Kotlin: `AccountRelay` (`accountStatus`, `signInStart` with the page callback, `signInFinish`, `signInCancel`, `setupNextcloud`, `signOut`, `mirrorSignInStart`, `mirrorSignInFinish`, `mirrorSignInCancel`, `mirrorOff`, `mirrorStatus`, `mirrorSync`, `setForeground`), `SyncService`, `SignedIn` (with `needsSignIn`), `MirrorAccount`, `MirrorStatus`, `MirrorSyncOutcome`, `AccountScreen`, `canStartSignIn` / `signInAgainService` (#36), `mirrorCandidate` / `signInMirror` / `removeMirror` / `mirrorStatus` / `syncMirror` with `mirrorSyncBusy` (save-relay#732), Nextcloud URL/field validation, and plain-words notes; a failed or cancelled sign-in keeps the previous state; no save call exists on the interface | present (#27, #28, #29, #36, save-relay#732) |
| `saverelay/SaveSyncScreen.kt`, `saverelay/SignInReturnActivity.kt` | the screen's Android side: `account` (null without save-relay), steps run on their own thread and answered on the activity's, the browser sign-in page in a Custom Tab (default browser only with no Custom Tab provider), the Nextcloud app-password dialog; the return activity forwards only the link's `Uri` to the settings screen and finishes (manifest: `BROWSABLE`, scheme `azahar-signin`, host `signed-in`) | present (#27, #28, #29) |
| `src/saveRelay/java/.../saverelay/SaveRelayAccount.kt` (linked only) | `AccountRelay` over the one `SaveRelayLink.shared` `SaveRelay`, save-relay's `LoopbackSignIn` for Dropbox and Google Drive (`Azahar` words, device `Android`), two-cloud mirror loopback sign-in (`mirrorSignInStart`/`mirrorSignInFinish`) plus `mirrorOff`/`mirrorStatus`/`mirrorSync` (save-relay#732), and `SaveRelay.setup` for Nextcloud; its answers in save-relay's envelope; logs nothing | present (#27, #28, #29, save-relay#732) |
| `saverelay/RelayHttp.kt` | save-relay's network on OkHttp, so every method goes out (Nextcloud's PROPFIND, MKCOL, MOVE and COPY, which Android's `HttpURLConnection` refuses): no redirects followed, no transparent gzip, the size cap of save-relay's host contract, a closed keep-alive connection opened again; logs name only the exception's class, the method and the server; JVM tests against a mock server (`RelayHttpTest`) | present (#30) |
| `src/saveRelay/java/.../saverelay/OkHttpRelayHost.kt` (compiled only when save-relay is linked) | save-relay's `SaveRelayHost` over `RelayHttp` and its `FileCredentialStore` | present (#30) |
| `src/android/app/src/test/java/org/citra/citra_emu/saverelay/` | JVM unit tests on a synthetic Azahar tree (invented title ids) and the service fakes | planned (#3, #4, #6) |
| `.github/workflows/android-fork.yml` | the fork's Android build and unit tests, 3-day artifacts | planned (#8) |
| `docs/save-relay.md`, `docs/upstream-sync.md`, `docs/device-gate.md` | how to bump save-relay, how to merge upstream, the owner's gate steps | `docs/save-relay.md` present (#2); the others planned (#7, #9) |
| `src/android/app/src/debug/AndroidManifest.xml`, `src/android/app/src/debug/res/xml/network_security_config.xml` | debug builds only: cleartext HTTP allowed to `localhost` and `127.0.0.1` (no subdomains); release keeps the default | present (#41) |

## In open PRs on 2026-12-07

What each open PR adds, so an issue started now knows the names it will build on. The table above changes only as each one merges.

| PR | Issue | Adds |
|---|---|---|
| #19 | #2 | the save-relay link: `save-relay.properties` (the pin), Gradle tasks for a local save-relay checkout or the pinned `.aar` checked by SHA-256, `jni/save_relay/CMakeLists.txt` (local mode), the licences entry and `docs/save-relay.md` |
| #20 | #8 | `.github/workflows/android-fork.yml` |
| #22 | #3 | `saverelay/SaveSet.kt` (`SaveMap`), `saverelay/DocumentsSaveFs.kt` (`SaveFs` over the Storage Access Framework tree) |
| #23 | #16 | extdata in `AzaharLayout.kt` and `SaveSet.kt` |
| #24 | #7 | `docs/upstream-sync.md` |
| #25 | #4 | #19's link plus the hooks: `src/saveRelay/java/.../saverelay/SaveRelayLink.kt` (a source set compiled only when save-relay is linked; the one shared `SaveRelay`, which the sign-in screen uses too), `saverelay/RelayClient.kt`, `SyncEngine.kt`, `SaveSync.kt`, `SyncSession.kt`, `ExtdataIds.kt`, `jni/save_sync.cpp`; these replace the planned `SyncHooks.kt` |

Nextcloud needs one more piece (#29): save-relay's `HttpUrlConnectionHost` cannot send WebDAV's PROPFIND, MKCOL, MOVE and COPY (save-relay's `docs/android.md`), so `SaveRelayLink.kt` gets a host that sends every method.

## How save-relay is linked (#2, save-relay#375)

```
Azahar-Universal APK (GPL-3.0)
  org.citra.citra_emu.saverelay.*        our Kotlin (this repo)
        |  calls
        v
  org.saverelay.SaveRelay / SaveRelayHost   save-relay's Kotlin wrapper  \
  libsave_relay JNI (save_relay_jni.c)                                    > save-relay .aar (MIT), release asset
  libsave_relay (Rust, --features ffi)                                   /   pinned tag + SHA-256
        |  asks the host for
        v
  HTTP, credential store, folders        supplied by SaveRelayLink.kt
```

- The `.aar` is fetched by a Gradle task at a pinned save-relay release tag and checked against its SHA-256 before use (the same pattern as upstream's `downloadVulkanValidationLayers` task), then added as a `files(...)` `implementation` dependency. No save-relay source is copied into this repo.
- save-relay is MIT; the combined app ships under GPL-3.0 with save-relay's licence and NOTICE in the licences screen and the APK.
- Until save-relay#375 publishes the asset, issues build against a small stub of the wrapper's documented calls in the test source set only.
- The pin (`version`, `url`, `sha256`) lives only in `src/android/app/save-relay.properties`. No save-relay release carries the `.aar` yet, so `sha256` is empty and a local checkout (`saveRelayDir`, built with cargo) is the only way to link it today; with neither, the app builds without save-relay. `docs/save-relay.md` (#2).

## How it fits together

```
game list tap -> EmulationActivity.onCreate
   -> EmulationFragment's emulation thread: SaveSync.Session.beforeBoot -> SyncEngine.launch:
      push first if flagged, pull (own stale mark is no hold), first sync keeps the service's copy, set mark
   -> NativeLibrary run ... game plays ...
   app to background -> SyncEngine.checkpoint: push, keep mark                     (#12)
   NativeLibrary.run returns (menu Exit, game exit, activity finishing, game switch) ->
      Session.gameEnded: flag push-waiting, SyncEngine.quit: push, clear mark (#4);
      EmulationActivity.onDestroy (finishing) waits for it at most 3 s
   no network or failure at any step -> local save untouched, plain notice        (M6)
```

## Platforms (R04)

| Platform | 1.0 | Notes |
|---|---|---|
| Android | our delta | minSdk 29 (upstream's); the Galaxy Tab S12+ is the gate device; phone and tablet screens both (resolution independence) |
| Windows, macOS, Linux | upstream only, no sync | built by upstream's CI as upstream ships it; desktop sync is #11, after 1.0, in `src/citra_qt/` |
| iOS | none | after 1.0, if an Azahar iOS front end exists |

## Rules that keep the delta small

- New code goes in the `saverelay` package; upstream files get only the few calls that hook it in, so upstream merges (#7) stay easy.
- Upstream's whitespace rules hold for every file we add (`hooks/pre-commit`, clang-format and ktlint in CI).
- Licence headers: upstream's check (`.ci/license-header.rb`, run by `license-header.yml` on PRs to `master`) wants the Citra/Azahar header on every changed `.kt`. Our own new files say `// Copyright 2026 Azahar-Universal contributors`, `// Licensed under GPLv3 or any later version`, `// Refer to the LICENSE.txt file included.`; imported peer files keep their author's header. Both fail upstream's check by design (its own message allows that for code not by the Azahar team); #8 runs a fork variant that accepts these two forms.
- No game data, saves, keys or dumps in any file, test or log (M8; M14 in save-relay).
