# Code map

This fork is upstream Azahar (`azahar-emu/azahar`, GPL-3.0) plus two fork deltas: save-relay save sync (and mirrored-cloud extensions) in the Android app, and XREAL One / One Pro / One Pro+ auto-detection & Flat/Half-SBS/Full-SBS 3D switching across Linux, Windows, and Android (`#88`, owner ruling 2026-12-28). This map covers only our deltas and the upstream places they hook into; everything else is upstream's and is not mapped here. The plan and the order of work: `ROADMAP.md`. Status words: `present` (on `master`) or `planned (#issue)`.

Drafted at Spec, 2026-12-05, against upstream `104e0d17c`. Refreshed 2026-12-18 against Waves 4-13 (`PR #69`, `PR #73`, `PR #74`, `PR #75`, `PR #76`, `PR #77`, `PR #78`, `PR #79`, `PR #81`, `PR #82`): all core 1.0 Android sync, sign-in, conflict, unsafe-title skip list (S1), per-game Sync now (S2), two-cloud mirror, 3DS Game Library, `#71` Settings UI/Game Library wiring, and `#72` CI hardening are `present` on `master`, and the Game Library lists what is published through `gameFilesList` (`save-relay#733`); remaining items are the published `.aar` pin (`#2`, `#8`) and the physical New 3DS XL hardware gate (`#9`).

## Where the Android app lives (upstream hook sites)

| Path | What it is | Fork hooks |
|---|---|---|
| `src/android/app/build.gradle.kts` | App Gradle build (`namespace` `org.citra.citra_emu`, `compileSdkVersion = "android-37"`, `targetSdk = 37`, `minSdk = 29`, `ndkVersion = "27.3.13750724"`, flavors `vanilla` and `googlePlay`) | `#15` sets `applicationId` to `io.github.iannitram.azahar_universal` (`googlePlay`: `.googleplay`); `#2` adds `saveRelayMode` (`local`/`release`/`off`), `SAVE_RELAY_VERSION`, `src/saveRelay/java` & `src/androidTest/saveRelay`, `okhttp:4.12.0`, `mockwebserver:4.12.0`, `buildSaveRelayLocal`/`downloadSaveRelay`/`verifySaveRelay`, and ktlint exclude `**/org/saverelay/**` |
| `src/android/app/proguard-rules.pro` | R8 / ProGuard keep rules | Keeps `org.saverelay.**`, `* implements org.saverelay.SaveRelayHost` (for JNI lookup under R8 full mode), `(android.content.Context)` constructors of `SaveRelayLink`/`SaveRelayAccount`/`SaveRelayGameLibrary`, `ExheaderReader` native methods, and `KeepAliveWorker` |
| `src/android/app/src/main/AndroidManifest.xml` | App manifest, permissions, backup rules, intent queries | Adds `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `RUN_USER_INITIATED_JOBS`, `<queries>` for `CustomTabsService` and `ACTION_VIEW` (`https`), `save_sync_*` backup/extraction rules (excluding credentials, relay config/data, save-sync, game-library-state, and `save_sync_prefs.xml`), and `SignInReturnActivity` (`azahar-signin://signed-in`, `BROWSABLE`) |
| `src/android/app/src/main/java/org/citra/citra_emu/` | The Kotlin front end | All fork Kotlin lives in the `saverelay` package, with minimal hook calls in upstream files below |
| `.../activities/EmulationActivity.kt` | Hosts a running game (`onCreate`, `onNewIntent`, `onResume`, `onStop`, `onDestroy`) | `onCreate`: `SaveSync.attach(this)`; `onNewIntent`: `SaveSync.cancelCurrent()` before `stopEmulation()` and `SaveSync.awaitQuit()` after; `onResume`: `SaveSync.foregrounded()` (`#38`); `onStop`: `SaveSync.checkpointCurrent()` (`#12`); `onDestroy`: `cancelCurrent()` / `awaitQuit()` (when finishing) and `SaveSync.detach(this)` |
| `.../fragments/EmulationFragment.kt` | In-game menu and `EmulationState` emulation thread | `onCreate`: `SaveSync.open(game)`; `EmulationState.stop()`: `sync?.cancel()`; emulation thread: `if (sync?.beforeBoot() != false) NativeLibrary.run(gamePath)` with `finally { sync?.gameEnded() }` (`#4`) |
| `.../utils/EmulationLifecycleUtil.kt` | Upstream shutdown and pause/resume helper | **Untouched by the fork** (`SaveSync` calls `EmulationLifecycleUtil.closeGame()` when closing emulation on a cancelled/held launch) |
| `.../NativeLibrary.kt` | JNI calls into the core (`stopEmulation`, `run`, ...) | Read-only upstream boundary |
| `.../model/Game.kt` | A game in the list (`titleId`, `path`, `title`) and its launch intent | Title id and ROM path passed to `SaveSync` and `BackupsMenu` |
| `.../adapters/GameAdapter.kt`, `dialog_about_game.xml` | Game list and long-press About Game dialog | Wires `about_game_backups` (`SaveSync.canShowBackups` -> `BackupsMenu.show`, `#6`), `about_game_sync_switch` (`SaveSync.canSyncGame` / `isGameSyncEnabled` / `setGameSyncEnabled`, `#17`), `about_game_sync_skipped` (`SaveSync.skipReason`, S1), and `about_game_sync_now` (`SaveSync.canSyncNow` -> `SyncNowMenu.run`, S2) |
| `.../utils/DocumentsTree.kt` | Upstream SAF tree wrapper | **Bypassed** by `DocumentsSaveFs`, which queries `ContentResolver`/`DocumentsContract` directly because `DocumentsTree` refuses `sdmc/` paths in vanilla builds and caches listings |
| `.../utils/GameHelper.kt` | Game list scanner | Scans app-private `games/` directory (`addLocalGamesRecursive`, non-Google-Play builds, PR `#73`) so titles installed by `GameLibraryDialog` appear in the game list |
| `.../features/settings/` (`CitraSettings.kt`, `SettingsActivity.kt`, `SettingsFragmentPresenter.kt`) | Settings screens (`SECTION_*`) | `SECTION_SAVE_SYNC` submenu (shown when `SaveSync.isLinked`), `SettingsActivity` (`internal ARG_MENU_TAG`, foreground notifications via `SaveSyncScreen.setForeground`, `launchSaveSyncSignIn` `#36`), Save sync UI for Dropbox (`#27`), Google Drive (`#28`), Nextcloud (`#29`), and Second cloud mirror (`save-relay#732`); detached-fragment guards, `isAnySaveSyncBusy`, `signOutBusy`, `mirrorStatusGen`, second-cloud "Sign in again", null-account fallback, and **Game library** entry point (`#71`, PR `#82`) |
| `.../fragments/LicensesFragment.kt`, `res/values/licenses.xml` | App licences screen | Adds `license_save_relay*` (MIT, escaped quotes) (`#2`, M8) |
| `src/android/app/src/main/jni/` (`CMakeLists.txt`, `save_sync.cpp`, `save_relay/CMakeLists.txt`) | Native C++ / JNI layer | `CMakeLists.txt` adds `save_sync.cpp` (`ExheaderReader.nativeStorageInfo` over `NCCHContainer` with exact bit-1 `use_extended_savedata_access` mask & JNI exception/null guards) and conditionally adds `save_relay/` in local-checkout mode (`SAVE_RELAY_DIR`) |
| `.github/workflows/` (`build.yml`, `libretro.yml`, `stale.yml`, `android-fork.yml`) | CI workflows | `android-fork.yml` runs fork `android` and `android-linked` jobs (`#8`, `#43`, `#72`, PR `#82`: post-`rc.4` `SAVE_RELAY_REF`, `hashFiles` cache keys, `assembleVanillaRelWithDebInfo` R8 check, and M8 `unzip -l` checks for `libsave_relay.so`, `LICENSE`, `NOTICE`); `stale.yml` has fork repo guard; `build.yml` and `libretro.yml` gate macOS/iOS/tvOS jobs behind `workflow_dispatch` (`#48`) |

## Our delta

| Module | Owns | Status |
|---|---|---|
| `org.citra.citra_emu.saverelay` (`src/android/app/src/main/java/org/citra/citra_emu/saverelay/`, 21 `.kt` files) | All fork Android sync, sign-in, conflict, mirror, and Game Library code | present |
| `saverelay/AzaharLayout.kt` | Title id to save folder and relay game `3ds-<title id>`; lists save files (never `00000001.metadata`); `SaveFs` interface; refuses bad ids, path escapes, and shared extdata ids (M13, `#16`). Adapted from Tandem (GPL-3.0, `PEERS.md`) | present (`#14`, `#3`, `#16`) |
| `saverelay/SaveSet.kt` | `SaveMap`: maps save + extdata to save-relay's save set (`savedata/<file>`, `extdata/<id>/<file>`, SHA-256, UTF-8 sorted), manifest JSON, strict-scope & reserved-prefix `checkIncoming`, two-pass atomic `recover()` + `rollbackSwaps()` (`hadPending` tracking), commit mark + `runCatching` cleanup, and pending extdata reconciliation (`#61`, PR `#73`, PR `#74`, PR `#75`) | present (`#3`, `#16`, `#61`, `#70`) |
| `saverelay/DocumentsSaveFs.kt` | `SaveFs` over the user folder's Storage Access Framework tree via `ContentResolver`/`DocumentsContract` directly (`listChildren`, `validateSegment`, named cursor column indices throwing `IOException` when missing, explicit tree URI resolution) | present (`#3`, PR `#75`, PR `#76`, PR `#77`) |
| `saverelay/ExtdataIds.kt`, `jni/save_sync.cpp` | Reads every extdata id named in a title's NCCH exheader (`ExheaderReader.storageInfo` -> `nativeStorageInfo` with exact bit-1 mask and JNI exception guards) | present (`#4`, `#16`, PR `#77`) |
| `saverelay/RelayClient.kt` | `RelayClient` interface (`pull`, `push`, `checkpoint`, `status`, `resolveConflict`, `remark`, `history`, `restore`), `RelaySide`, `RelayAnswer` envelope parser (including `data.mirror.pending`, `save-relay#732`, and the raw `data` passed to `resolveConflict`, `save-relay#673`) | present (`#4`, `#6`, `save-relay#673`, `save-relay#732`) |
| `saverelay/Conflict.kt` | `Conflict.choice` (reads save-relay's `resolveConflict` answer; null means ask the player; the rule itself is save-relay's, `save-relay#673`), `Backup`, `Backup.label` (UTC RFC 3339 formatting + blank guards), `BackupList.parse` (non-blank `entry`, capped at `MAX_BACKUPS = 10`, M12) | present (`#6`, PR `#77`) |
| `saverelay/SyncEngine.kt` | Plain-Kotlin sync decisions: `launch`, `quit`, `checkpoint`, `remark` (the waiting mark, never throws, save-relay#676), `syncNow` (S2), `backups`, `restoreBackup`, `PushResult.needsSignIn` (`reauth_needed` propagation), `apply` guard before `clearPushWaiting`, `stageConsistent` torn-save guard (`#38`), `push-waiting` and durable `checkpoint-failed` flags (`#55`), conflicts settled by the shared rule with `Words.conflictKept` / `conflictUndecided`, `Words.playingAnyway` | present (`#4`, `#6`, `#12`, `#31`, `#38`, `#55`, `#70`, PR `#75`, PR `#79`) |
| `saverelay/SyncSession.kt` | `SyncCoordinator`, `SyncHost` (nullable `showPrompt` handle), `PromptDialogHandle`, `KeepAlive`, `SessionSetup`, `Session` lifecycle (`beforeBoot`, `gameEnded`, `checkpoint`, `cancel`, `foregrounded`, `hasActiveSession`; `foregrounded` also queues `remark` on the worker for the open synced game, only when the quit will push, dropped once the quit has begun, save-relay#676), leaf `stateLock` around post-`prepare()` assignment & `cancel()` on `InterruptedException`, rotation-safe prompting | present (`#4`, `#12`, `#17`, `#26`, `#32`, `#36`, `#38`, `#70`, PR `#75`, PR `#76`, PR `#79`) |
| `saverelay/SaveSyncKeepAlive.kt` | Expedited WorkManager foreground keep-alive (`KeepAliveCounter`, `KeepAliveWork`, `KeepAliveScheduler` with injectable counter, `WorkKeepAlive`, `KeepAliveWorker` with API 29+ `FOREGROUND_SERVICE_TYPE_DATA_SYNC` guard, `!isStopped` guard, and `Result.retry()` when stopped while busy) for in-flight pushes | present (`#32`, PR `#77`) |
| `saverelay/SaveSync.kt`, `res/values/save_relay_strings.xml` | Android facade: `SaveSyncPaths`, lazy reflection bridge to `SaveRelayLink`/`SaveRelayAccount` (caching `accountIsForeground` before lazy init), `attach`/`detach`, `open`, `skipReason` (S1), `canShowBackups`, `canSyncGame`, `canSyncNow`, `syncNow` (S2), `isGameSyncEnabled`/`setGameSyncEnabled`, `listBackups`, `restoreBackup` (marks `needsSignInStore` on reauth), `cancelCurrent`, `awaitQuit`, `checkpointCurrent`, `foregrounded`, titled prompt dialogs with `dismissSilently` listener cleanup | present (`#4`, `#6`, `#10`, `#12`, `#17`, `#36`, `#70`, PR `#75`, PR `#76`, PR `#79`) |
| `saverelay/BackupsMenu.kt` | Game menu "Save backups" dialog list and restore confirmation (`BackupsMenu.show`) with cancel-token & synchronous-throw lockout guards, strict Activity lifecycle guards, and `applicationContext` toasts | present (`#6`, `#10`, PR `#76`) |
| `saverelay/UnsafeTitles.kt` | Unsafe-title skip list (`UnsafeTitleList`, `UnsafeTitles.DEFAULT`) returning plain-word skip reasons for titles unsafe to sync (S1) | present (S1, PR `#79`), device check owed |
| `saverelay/SyncNowMenu.kt` | Per-game "Sync now" menu runner (`SyncNowMenu.run`) with cancelable Material3 progress dialog, `DefaultLifecycleObserver` rotation safety, re-entry guard, the conflict question (`SyncNowPrompter` in `SyncSession.kt`; unanswered when the screen goes out of view), and sign-in-again prompt (S2) | present (S2, PR `#79`), device check owed |
| `saverelay/TitleSyncPrefs.kt` | Per-game opt-out store (`TitleSyncPrefs`, `SyncPreferenceStore`, atomic `FileSyncPreferenceStore` with `Locale.ROOT` & corrupt-properties fallback, `InMemorySyncPreferenceStore`, `#17`) and `NeedsSignInStore` (`#36`) in app-private storage | present (`#17`, `#36`, PR `#77`), device check owed |
| `saverelay/SaveSyncAccount.kt` | Plain-Kotlin sign-in & mirror state machine: `AccountRelay`, `SyncService`, `SignedIn`, `MirrorAccount`, `MirrorStatus`, `MirrorSyncOutcome`, `AccountScreen`, `SaveSyncAccount` (primary sign-in/out, `signInAgainService`, strict Nextcloud validation rejecting `:`/multiline user, multiline password, and URL userinfo/query/fragment, second-cloud mirror sign-in/status/sync/remove) | present (`#27`, `#28`, `#29`, `#36`, `#71`, `save-relay#732`, PR `#77`) |
| `saverelay/SaveSyncScreen.kt`, `saverelay/SignInReturnActivity.kt`, `saverelay/TabProvider.kt` | Shared per-process `SaveSyncAccount` cache (`@Synchronized` in `SaveSyncScreen.account`), Android sign-in runner, Nextcloud dialog (TalkBack-safe `EditText` hints, duplicate-submit guard, error scroll-to-view), Chrome Custom Tab selection (`TabProvider` excluding Firefox, `#45`, with `https`/`http` scheme and `SecurityException` guards), and `azahar-signin://signed-in` return activity | present (`#10`, `#27`, `#28`, `#29`, `#36`, `#45`, `#71`, PR `#76`) |
| `saverelay/RelayHttp.kt` | OkHttp 4.12.0 transport for save-relay supporting WebDAV methods (`PROPFIND`, `MKCOL`, `MOVE`, `COPY`) with `Locale.ROOT`, `callTimeoutMs`, no redirects/gzip, response size cap, `X-Relay-Hidden-Retry-After` non-408/503 spoofing guard, and safe error logging (server only) | present (`#30`, PR `#77`) |
| `saverelay/GameLibrary.kt`, `saverelay/GameLibraryDialog.kt`, `res/values/save_relay_library_strings.xml` | Android 3DS Game Library installer over mirrored clouds (`GameLibraryClient` with `gameFilesList`; `GameLibraryController.catalog` lists published and installed games, keeps installed ones removable when a cloud cannot answer, and names a silent or signed-out cloud; `GameLibraryController` with `activeDownloadClient` failover progress tracking, `isValidAppId`, `allowedStateRoot`, canonicalized `isProtectedSavePath`, recursive `containsProtectedSaveDir`, `defaultFreeBytes >= 0L`; `GameLibraryViewModel`; sanitized `GameLibraryWords.errorMessage`; `GameLibraryDialog` with `handedOff` `showing` guard, `threw` error override, TalkBack accessibility, 48dp narrow-width buttons, and split `cancelWorker`) | present (`save-relay#733`, `#10`, `#71`, PR `#76`, PR `#77`, PR `#81`), device check owed |
| `src/saveRelay/java/.../saverelay/` (4 `.kt` files, linked builds only) | `SaveRelayLink.kt` (`RelayClient` + dynamic `shared(appContext)`), `OkHttpRelayHost.kt` (`SaveRelayHost` over `RelayHttp` + `FileCredentialStore` with JNI exception guards), `SaveRelayAccount.kt` (`AccountRelay` + `safeRelay` + `FOREGROUND_TIMEOUT_MS` + `LoopbackSignIn`/`MirrorLoopbackSignIn` with `cancelActive()`, `reuseAddress = true`, and `accept()`/`finish()` exception separation), `SaveRelayGameLibrary.kt` (`GameLibraryClient` + `GameFilesProgressSink` with `ic_stat_notification_logo`) | present (`#2`, `#4`, `#27`-`#30`, `#71`, `save-relay#732`, `save-relay#733`, PR `#75`, PR `#76`, PR `#77`) |
| `src/android/app/save-relay.properties` | Single pin file (`version=1.0.0-rc.4`, `url`, `sha256=` empty until `save-relay#375` ships `.aar`) | present (`#2`), `.aar` pin owed |
| `src/android/app/src/test/java/org/citra/citra_emu/saverelay/` | 17 JVM unit-test files (16 test suites + `FakeRelay.kt`, 259 `@Test` methods) on synthetic Azahar trees and fakes | present (`#3`, `#4`, `#6`, `#12`, `#16`, `#17`, `#27`-`#32`, `#36`, `#38`, `#45`, `#55`, `#61`, `#71`, `#732`, `#733`, PR `#77`, PR `#79`) |
| `src/android/app/src/androidTest/saveRelay/.../SaveRelaySmokeTest.kt` | Arm64 instrumented smoke test (3 `@Test` methods: version, library load, licence/NOTICE assets) | present (`#2`) |
| `src/android/app/src/debug/AndroidManifest.xml`, `.../res/xml/network_security_config.xml` | Debug builds only: cleartext HTTP allowed to `localhost` and `127.0.0.1` (no subdomains) for local Nextcloud test container | present (`#41`) |
| `.github/workflows/android-fork.yml` | Fork CI workflow (`fork-android`): `android` (unlinked until `.aar` pin) and `android-linked` (checks out `iannitram/save-relay` at post-`rc.4` `SAVE_RELAY_REF`, builds Rust `aarch64-linux-android`, runs `ktlintCheck`, `assembleVanillaDebug`, `assembleVanillaRelWithDebInfo`, M8 APK packaging check, and `testVanillaDebugUnitTest`) | present (`#8`, `#43`, `#72`, PR `#82`) |
| `docs/save-relay.md`, `docs/upstream-sync.md`, `docs/device-gate.md` | How to link/bump save-relay (+ `android-37.0` SDK workaround `#57`), how to merge upstream (`#7`), and the owner's hardware gate checklist (`#9`) | present (`#2`, `#7`, `#9`, `#57`, PR `#77`, PR `#79`) |
| `src/common/xreal/` (`xreal_protocol.*`, `xreal_mode.*`, `xreal_control_client.*`) & `src/tests/common/xreal.cpp` | Shared C++ XREAL One-series protocol framer/parser (`169.254.2.1:52999` / `169.254.1.1:52999`, `STEREO_GET`, `ULTRAWIDE_GET`, `EDID_GET`, `DP_WORKING_STATE`), VID/PID (`0x3318`, incl. One Pro+ `0x0444`) & display name matcher, Flat/Half-SBS/Full-SBS state machine with 3D depth preservation, cross-platform POSIX/Winsock2 TCP client, and Catch2 tests | present (`#88`) |
| `src/citra_qt/xreal/` (`xreal_display_controller.*`) + hooks in `citra_qt.*`, `uisettings.h`, `config.cpp`, `configure_enhancements.*` | Desktop Qt (Linux & Windows) XREAL screen hotplug/geometry detection, fullscreen routing to glasses on plug-in, automatic Flat / Half-SBS / Full-SBS 3D switching, return to primary monitor in flat mode on disconnect, and Enhancements settings toggles | present (`#88`) |
| `org.citra.citra_emu.xreal` (`XrealProtocol.kt`, `XrealModeTracker.kt`, `XrealPrefs.kt`, `XrealControlClient.kt`, `XrealDisplayController.kt`, `res/values/xreal_strings.xml`) & JVM tests | Android XREAL detector (`DisplayManager`, `UsbManager`, `ConnectivityManager` `TRANSPORT_ETHERNET` `bindSocket` -> TCP `52999`), secondary display routing (Top Screen default, configurable in Graphics settings), automatic Flat / Half-SBS / Full-SBS 3D switching, disconnect recovery to primary screen in flat mode, and JVM unit tests | present (`#88`) |

## How save-relay is linked (#2, save-relay#375)

```
Azahar-Universal APK (GPL-3.0)
  org.citra.citra_emu.saverelay.*             fork Kotlin (always compiled)
        |  reflection via SaveSync / GameLibraryDialog
        v
  src/saveRelay/.../
    SaveRelayLink, SaveRelayAccount,
    SaveRelayGameLibrary, OkHttpRelayHost     linked-only bridge source set
        |  calls
        v
  org.saverelay.SaveRelay / SaveRelayHost     save-relay Kotlin wrapper  \
  libsave_relay.so (JNI + Rust --features ffi)                            > save-relay .aar (MIT) or local cargo build
        |  asks the host for
        v
  OkHttpRelayHost (RelayHttp), FileCredentialStore, SaveSyncPaths
```

- The `.aar` is fetched by a Gradle task at a pinned save-relay release tag and checked against its SHA-256 before use, then added as an `implementation(files(...))` dependency. No save-relay source is copied into this repo.
- save-relay is MIT; the combined app ships under GPL-3.0 with save-relay's `LICENSE` and `NOTICE` in the Licenses screen and APK `assets/licenses/save-relay/`.
- The pin (`version`, `url`, `sha256`) lives only in `src/android/app/save-relay.properties`. Because no save-relay release carries the `.aar` yet (`save-relay#375`), `sha256` is empty and local checkout (`-PsaveRelayDir=...`, used by CI's `android-linked` job) is the active linking mode; without it, the app builds unlinked. See `docs/save-relay.md`.

## How it fits together

```
game list tap -> EmulationActivity.onCreate -> SaveSync.attach(this)
   -> EmulationFragment.onCreate -> SaveSync.open(game) (checks signed-in, 3DS title id, TitleSyncPrefs)
   -> EmulationFragment emulation thread: Session.beforeBoot -> SyncEngine.launch:
      tidy (recover / retryPendingExtdata) -> push first if push-waiting -> pull (first sync keeps server;
      a conflict is settled by save-relay's resolveConflict, null asks the player) -> two-pass atomic SaveMap.writeSave -> set open-elsewhere mark
   -> NativeLibrary.run ... game plays ...
   onResume -> SaveSync.foregrounded() (advances resumeStamp torn-save guard, #38; queues SyncEngine.remark, save-relay#676)
   onStop (background) -> SaveSync.checkpointCurrent() -> SyncEngine.checkpoint (push, keep mark, WorkKeepAlive, #12)
   onNewIntent / onDestroy (finishing) -> SaveSync.cancelCurrent() -> NativeLibrary.stopEmulation() ->
      EmulationFragment finally { Session.gameEnded() -> markPushWaiting -> SyncEngine.quit (push, clear mark, WorkKeepAlive) }
      -> SaveSync.awaitQuit() (bounded 3 s wait) -> SaveSync.detach(this)
   no network or failure at any step -> local save untouched, plain notice (M6)
```

## Platforms (R04)

| Platform | 1.0 | Notes |
|---|---|---|
| Android | our delta | minSdk 29 (upstream's); the Galaxy Tab S12+ is the gate device; phone and tablet screens both |
| Windows, Linux (incl. SteamOS) | XREAL auto-display (`#88`); no desktop save sync yet | `src/common/xreal/` + `src/citra_qt/xreal/`; desktop save sync is `#11`, after 1.0, in `src/citra_qt/` |
| macOS, iOS | not planned | dropped by owner ruling 2026-12-15 (`#48`); upstream CI jobs run only by hand (`workflow_dispatch`) |

## Rules that keep the delta small

- New code goes in the `saverelay` and `xreal` packages/directories; upstream files get only minimal hook calls so upstream merges (`#7`) stay clean.
- Upstream's whitespace rules hold for every file we add (`hooks/pre-commit`, clang-format and `ktlintCheck` in CI): no tabs, no trailing spaces.
- Licence headers: new fork files carry the GPLv3 header (`Refer to the LICENSE.txt file included.`); imported peer files keep their author's header.
- No game data, saves, keys or dumps in any file, test or log (M8; M14 in save-relay).
