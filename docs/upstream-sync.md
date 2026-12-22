# Upstream sync

How Azahar-Universal takes in new work from upstream Azahar ([azahar-emu/azahar](https://github.com/azahar-emu/azahar)). An upstream sync is a real `git merge` of upstream's `master` into ours, on a `sync/<date>` branch, opened as a PR into our `master`. Never a cherry-pick, rebase or squash: a merge keeps upstream's history and commit SHAs, so the next sync only brings in what is new.

**Never contact upstream.** Fetch from it, nothing else. No pushes, issues, PRs or comments in azahar-emu/azahar: its `AI-POLICY.md` forbids agent-made ones. The `upstream` remote's push URL is disabled on purpose; leave it that way. Use `gh` only with `-R iannitram/Azahar-Universal`.

## When to sync

- When `git rev-list --count origin/master..upstream/master` (after a fetch) is not 0. The daily fork sync checks this.
- Before starting work that touches files upstream is changing, so the conflict is resolved once, in the sync PR.
- Not while another `sync/<date>` PR is open: finish or close that one first.

## Steps

One-time setup in a clone that lacks the remote:

```sh
git remote add upstream https://github.com/azahar-emu/azahar.git
git remote set-url --push upstream DISABLED-never-push-upstream
```

Each sync (date is the day the branch is cut, `YYYY-MM-DD`):

```sh
git fetch origin
git fetch upstream
git rev-list --count origin/master..upstream/master     # 0: nothing to sync, stop (no empty PR)
git worktree add -b sync/<date> ../Azahar-Universal-wt/sync-<date> origin/master
cd ../Azahar-Universal-wt/sync-<date>
git merge --no-ff upstream/master                        # a merge commit, even if it could fast-forward
# resolve conflicts (below), then
git add <files> && git commit                            # keep git's "Merge remote-tracking branch 'upstream/master'" subject
git submodule update --init --recursive --depth 1 -j 8   # upstream may have moved submodules
git push -u origin sync/<date>
```

Never `git rebase`, `git cherry-pick`, `git merge --squash` or a squash-merge of the PR. Merge the PR with a merge commit, so `master` contains upstream's commits as they are.

The PR: base `master`, title `upstream-sync: merge upstream Azahar <old>..<new>`. The body gives the upstream range (old and new `upstream/master` SHAs and `git rev-list --count <old>..<new>`), every conflict with how it was resolved, what was tested, and any SDK, NDK or CMake version upstream now requires.

## Resolving conflicts

The rule: **upstream's side wins, except on the fork-owned lines and files below.**

- On a fork-owned line, keep ours. If upstream changed the same line (say a new `applicationId` comment or a renamed property), keep our value and carry over upstream's surrounding change.
- Where our change and upstream's fix the same thing, keep upstream's and drop ours. Say so in the PR body, and close any fork issue the upstream fix makes moot.
- Anything else: take upstream's (`git checkout --theirs <file>` for a whole file, or edit the hunk).
- If upstream moves or rewrites code a fork-owned hunk sits in, re-apply the fork's hunk to upstream's new code rather than keeping the old code. Every fork-owned hunk carries a comment naming its issue; find them with `git grep -n "Azahar-Universal\|fork-owned\|save-relay"`.
- Upstream deleting a file we still need is a conflict to stop on: describe it in the PR and ask the owner.

List every conflicted file (`git diff --name-only --diff-filter=U` before committing) in the PR body.

## Fork-owned lines and files

All items below are on `master` unless noted otherwise.

**App identity (#15)**, on `master` since #18:
- `src/android/app/build.gradle.kts`: the two `applicationId` lines, `defaultConfig` (`io.github.iannitram.azahar_universal`) and the `googlePlay` flavour (`io.github.iannitram.azahar_universal.googleplay`), with their comments.
- `src/android/app/src/main/res/values/strings.xml`: `app_name` (`Azahar Universal`) and its comment. Upstream's other strings, translations included, are upstream's. Fork UI strings live in fork-only `res/values/save_relay_strings.xml` and `res/values/save_relay_library_strings.xml`.

**CI (#8, #43, #48, #83)**:
- `.github/workflows/android-fork.yml`, `.github/actions/ci-failure-comment/action.yml` and `.github/scripts/run-logged.sh`: the fork's own Android build and sticky PR failure summary comment action/wrapper. Fork-only files; upstream never touches them.
- `.github/workflows/stale.yml`: the guard line `if: ${{ github.repository == 'azahar-emu/azahar' }}` on the `stale-issues` job. The rest of the file is upstream's.
- `.github/workflows/build.yml`, `libretro.yml`, `format.yml` and `license-header.yml`: a one-line `if: ${{ github.event_name == 'workflow_dispatch' }}` under each of the jobs `macos` (build.yml) and `libretro-macos`, `libretro-ios`, `libretro-tvos` (libretro.yml), `workflow_dispatch:` in build.yml's `on:` block (#48, owner ruling 2026-12-15), plus `pull-requests: write` and the `Post CI failure summary comment` step (`run-logged.sh` wrapper in `format.yml` and `license-header.yml`, #83). Disabled upstream jobs: those four. When upstream edits these jobs, keep upstream's body and our `if:` and failure-comment lines.

**save-relay wiring (#2, #16, #30)**:
- `src/android/app/save-relay.properties` (the pin) and `docs/save-relay.md`. Fork-only files.
- `src/android/app/src/main/jni/save_sync.cpp` and `src/android/app/src/main/jni/save_relay/CMakeLists.txt` (fork-only), plus the `save_sync.cpp` entry and `if (SAVE_RELAY_DIR) add_subdirectory(save_relay)` block in `src/android/app/src/main/jni/CMakeLists.txt`.
- `src/android/app/build.gradle.kts`: the save-relay block (imports, `saveRelay*` values, `-DSAVE_RELAY_*` CMake arguments, `testInstrumentationRunner`, `buildConfigField("String", "SAVE_RELAY_VERSION", ...)`, save-relay `sourceSets`, `dependencies` for `.aar`/OkHttp/JUnit/MockWebServer/`androidTestImplementation`, ktlint exclude for `org/saverelay`, and download/verify/cargo tasks).
- `src/android/app/src/main/AndroidManifest.xml`: `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `RUN_USER_INITIATED_JOBS`, `<queries>` for Custom Tabs and `https` browsers, `save_sync_data_extraction_rules` / `save_sync_backup_rules`, and `SignInReturnActivity`. Plus fork-only `src/android/app/src/main/res/xml/save_sync_*.xml` and debug-only `src/android/app/src/debug/AndroidManifest.xml` + `network_security_config.xml`.
- Licences: the `license_save_relay*` strings in `src/android/app/src/main/res/values/licenses.xml` and the save-relay `License(...)` entry in `src/android/app/src/main/java/org/citra/citra_emu/fragments/LicensesFragment.kt` (with GPLv3-or-later header). Expect a conflict there whenever upstream edits the file; keep upstream's body and our entry, and the GPLv3 header.
- `src/android/app/proguard-rules.pro`: keep rules for `org.saverelay.**`, `* implements org.saverelay.SaveRelayHost`, `SaveRelayLink`/`SaveRelayAccount`/`SaveRelayGameLibrary`, `ExheaderReader`, and `KeepAliveWorker`.
- `src/android/app/src/saveRelay/java/` and `src/android/app/src/androidTest/saveRelay/`. Fork-only.

**Save mapping, sync engine, sign-in, mirror & Game Library (#3-#6, #12, #16, #17, #27-#36, #45, S1, S2, #732, #733)**:
- `src/android/app/src/main/java/org/citra/citra_emu/saverelay/` (the whole package) and its tests in `src/android/app/src/test/java/org/citra/citra_emu/saverelay/`. Fork-only. If upstream renames the `org.citra.citra_emu` package, move these with it.
- `src/android/app/src/main/res/values/save_relay_strings.xml` and `save_relay_library_strings.xml`. Fork-only.

**Upstream Kotlin/layout hook sites**:
- `src/android/app/src/main/java/org/citra/citra_emu/activities/EmulationActivity.kt`: `SaveSync.attach`, `cancelCurrent`, `awaitQuit`, `foregrounded`, `checkpointCurrent`, `detach`.
- `src/android/app/src/main/java/org/citra/citra_emu/fragments/EmulationFragment.kt`: `SaveSync.open`, `sync?.cancel()`, `sync?.beforeBoot()`, `sync?.gameEnded()`.
- `src/android/app/src/main/java/org/citra/citra_emu/adapters/GameAdapter.kt` and `src/android/app/src/main/res/layout/dialog_about_game.xml`: `about_game_backups` (`BackupsMenu.show`), `about_game_sync_switch` (`SaveSync.canSyncGame` / `isGameSyncEnabled` / `setGameSyncEnabled`), `about_game_sync_skipped` (`SaveSync.skipReason`, S1), and `about_game_sync_now` (`SaveSync.canSyncNow` -> `SyncNowMenu.run`, S2).
- `src/android/app/src/main/java/org/citra/citra_emu/utils/GameHelper.kt`: `addLocalGamesRecursive` scan of app-private `games/` (non-Google-Play builds).
- `src/android/app/src/main/java/org/citra/citra_emu/features/settings/model/CitraSettings.kt`, `.../ui/SettingsActivity.kt`, and `.../ui/SettingsFragmentPresenter.kt`: `SECTION_SAVE_SYNC`, `ARG_MENU_TAG`, `SaveSyncScreen.setForeground`, `launchSaveSyncSignIn`, and Save sync / mirror / Game Library settings rows.

**Fork docs**, on `master` since #1 and #13:
- `README.md`: the fork notice at the top (the quoted block above the Azahar logo). The rest of the README is upstream's.
- `AGENTS.md`, `CLAUDE.md`, `CHANGELOG.md`, `PIPELINE.md`, `PEERS.md`, `GLOSSARY.md`, `ROADMAP.md`, `SPEC.md` and `docs/`. Fork-only files.

Keep this list current: a PR that adds a fork-owned hunk to an upstream file adds it here in the same PR.

## Upstream's own workflows

Upstream's workflows in `.github/workflows/` (`build.yml`, `format.yml`, `libretro.yml`, `license-header.yml`, `transifex.yml`, the `first_time_contributor_*` files, `stale.yml` and `ci-merge.js`) stay as upstream has them. Never edit or delete them to make the fork's CI pass; the only fork changes to any of them are the `stale.yml` guard line above, the `#48` macOS/iOS/tvOS `workflow_dispatch` guards, and the `#83` sticky PR failure summary comment steps. The fork's checks live in `android-fork.yml`.

## What to test in a sync PR

Run on the merge commit, before asking for review:

1. **Android build and unit tests**, from `src/android`:
   ```sh
   ./gradlew ktlintCheck assembleVanillaDebug testVanillaDebugUnitTest
   ```
   This covers all fork JVM test suites (`AzaharLayoutTest`, `SaveMapTest`, `ExtdataMapTest`, `SyncEngineTest`, `SyncCoordinatorTest`, `SaveSyncAccountTest`, `GameLibraryTest`, etc.). If upstream raised `compileSdk`, the NDK or the CMake version, install it with `sdkmanager` and say so in the PR body.
2. **CI**: `android-fork.yml` must be green on the PR. Upstream's own workflows may run or skip; their result on the fork is not a gate.
3. **save-relay**: a build with `saveRelayDir` set (or pinned `.aar` once published), and the smoke test (`./gradlew connectedVanillaDebugAndroidTest`) on an arm64 device when upstream touched `build.gradle.kts`, the JNI CMake or `proguard-rules.pro`.
4. **A device boot**, when upstream changed `EmulationActivity.kt`, `EmulationFragment.kt`, `NativeLibrary.kt` or the emulation start and stop path, or whenever the hooks' hunks conflicted: install the APK and start and close a game. Launch must pull, close must push, and the open-elsewhere mark must be set and cleared. Use only the owner's own local dump for this and commit nothing from it (no game data, M14).
5. **Identity**: the built APK's package is `io.github.iannitram.azahar_universal` and its label is "Azahar Universal" (`aapt2 dump badging`), so it still installs beside the official Azahar app.

After the PR merges, `git rev-list --count origin/master..upstream/master` must be 0.

## Automation (optional)

A scheduled workflow could fetch upstream and open the `sync/<date>` PR itself when `master` is behind. It is not set up; the daily fork sync covers this. If one is added, it must only fetch from upstream, push to `origin`, and leave conflict resolution and the checks above to a person or agent.
