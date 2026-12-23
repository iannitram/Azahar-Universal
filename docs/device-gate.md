# Device Gate Checklist (#9, save-relay#399, save-relay#735)

Hardware verification checklist for Azahar-Universal 1.0 on the owner's **New 3DS XL** and **Galaxy Tab S12+** (running a release-candidate linked build). Never commit or paste real saves, keys, or dumps into logs or issues (`SPEC.md` M8/M14/W6).

## Pre-flight Setup

- [ ] **CI & `.aar` pin (#2, #8, #72):** Confirm the `#72` CI patch is applied, `save-relay.properties` has a non-empty `sha256=` pinned to a published release `.aar` (not a local checkout), and `android-linked` CI is green.
- [x] **Settings wiring (#71):** Applied Wave 12 `#71` `SettingsFragmentPresenter.kt` + `strings.xml` patch (`f515cb596` on `wave13/release-gate-and-aar-pin`, PR `#82`); **Game library**, mirror re-auth, `isAnySaveSyncBusy`, and detached-fragment guards are live in **Settings -> Save sync**.
- [x] **Build & M8 licences (#2, #8):** Linked arm64 APKs (`assembleVanillaDebug` 108M, `assembleVanillaRelWithDebInfo` 59M, built with local `-PsaveRelayDir` pending published `.aar` release) verified with `lib/arm64-v8a/libsave_relay.so`, `assets/licenses/save-relay/LICENSE`, and `assets/licenses/save-relay/NOTICE` inside both APKs.
- [ ] **Minified/R8 reflection & JNI check (#8, #72):** `assembleVanillaRelWithDebInfo` builds cleanly; on-device minified smoke check owed alongside published `.aar` pin.
- [x] **Design pass & accessibility (#10):** Verified Save sync settings, Nextcloud dialog, Game library dialog, and About -> Licenses on Galaxy Tab S12+ (`2800x1752`) and phone-width (`1080x2400`, restored via `wm size reset`): 48–77dp touch targets, TalkBack labels, zero clipping/overflow (`#10` closed 2026-12-18).
- [x] **Side-by-side install (M11, #15):** Installed **Azahar Universal** next to official Azahar on the Galaxy Tab S12+; both icons appear and official Azahar's data is untouched.
- [x] **Licences screen (M8, #2):** Verified **About -> Licences** lists **save-relay** (MIT) and its NOTICE cleanly.
- [x] **Smoke test (#2):** `SaveRelaySmokeTest` passed all 3 tests on SM-X840 (`OK (3 tests)`).

## 1. Sign-in & Providers (M1, #5, #27, #28, #29, #36, #45)

- [x] **Firefox-default Custom Tab (#45):** Confirmed Firefox is default browser on SM-X840; **Settings -> Save sync -> Dropbox** launched Chrome Custom Tab directly, completed Dropbox sign-in with no 404, and returned cleanly to Save sync (`#45` closed 2026-12-18).
- [x] **Dropbox sign-in / sign-out (#27):** Verified on SM-X840 (`#27` closed); Dropbox signed in and ready for real-game round trip.
- [ ] **Google Drive sign-in / sign-out (#28):** Local `-PsaveRelayDir` build lacks baked Google Drive OAuth secrets (shows plain notice `Google Drive is not available in this build.`); re-verify once published `save-relay` `.aar` ships with Google OAuth credentials.
- [x] **Nextcloud sign-in / sign-out (#29):** Live `nextcloud:33.0.10-apache` container on port `8099` (`adb reverse`) passed UI sign-in, synthetic `SaveRelayLink` push/pull (`PROPFIND`/`MKCOL`/`PUT`/`MOVE`/`GET`, byte-for-byte match), UI sign-out, and zero secrets in `logcat`; `#29` and parent `#5` closed 2026-12-18.
- [x] **Sign in again re-auth (#36):** Rotated Nextcloud password + `needs_sign_in = true`; Save sync displayed `Sign in again (testuser)`; tapping provider row directly without signing out re-authenticated cleanly and cleared `needs_sign_in` (`#36` closed 2026-12-18).
- [ ] **Activity recreation & URL safety (#27, #45):** With "Don't keep activities" enabled, complete a browser sign-in and confirm `SignInReturnActivity` returns to the Save sync submenu via `SettingsActivity.ARG_MENU_TAG`; confirm blocked/unavailable browsers fail with a plain notice rather than crashing.

## 2. Save Sync Lifecycle & Console Round Trip (M2, M3, M4, M6, M7, M10, M13, S1, S2, #4, #12, #17, #32, #38, #55, #61)

- [ ] **Console -> Tablet (M2, M7):** Save a 3DS title on the New 3DS XL and push via the console Wi-Fi app (`save-relay#341`). Start the same title in Azahar-Universal on the Galaxy Tab S12+ and confirm it loads the exact console save.
- [ ] **Open-elsewhere mark (M4):** While the title is open on the tablet, check from the console/second device that the title reports open on the tablet.
- [ ] **Background checkpoint, KeepAlive & real flush (M4, #12, #32):** Make an in-game save (real gameplay, not `adb`), press Home to background Azahar-Universal, wait ~5 s, and verify the **"Saving your game to the cloud…"** `dataSync` notification appears and clears automatically once the checkpoint pushes while keeping the open-elsewhere mark. Force-stop Azahar-Universal and confirm the saved progress is present on the server.
- [ ] **Failed checkpoint & torn-save guard (#12, #38, #55):** Trigger a background checkpoint while offline; confirm next launch displays the plain failed-checkpoint notice (or uploaded notice once synced) and clears the flag. Return immediately to the game after backgrounding and confirm any torn copy is discarded cleanly.
- [ ] **Interrupted-write recovery (`SaveSet` & `TitleSyncPrefs`):** Sanity-check force-stop during an active sync; confirm `SaveMap.recover()` / `rollbackSwaps()` leaves local save + extdata consistent and atomic `TitleSyncPrefs` writes keep per-game sync settings intact.
- [ ] **Tablet -> Console (M3, M7):** Make a new in-game save on the tablet, quit via the in-game menu, confirm quit push completes and clears the open-elsewhere mark, and load that save on the New 3DS XL.
- [ ] **Extdata parity & pending-extdata preservation (M13, #16, #61):** Repeat round trip with a title that stores progress in extdata; confirm both save and extdata move together, no shared extdata is touched, and pulling extdata before the game has created its local extdata folder preserves pending extdata until the folder exists and then applies it cleanly.
- [ ] **Offline start (M6):** Turn on Airplane mode, launch a synced game, confirm plain-word offline notice appears and the game boots on the local save untouched.
- [ ] **Per-game switch (M10, #17):** Long-press a game -> toggle **"Sync this game"** OFF, launch and quit, confirm zero pull/push/mark; restart app and confirm switch stays OFF; toggle back ON and confirm next launch syncs.
- [ ] **Unsafe-title skip list (S1):** Verify any listed unsafe title shows a plain-word skip reason in its game menu and on launch, without pulling, pushing, or setting an open-elsewhere mark.
- [ ] **Per-game "Sync now" (S2):** Long-press a synced game -> tap **"Sync now"**; confirm it pulls/pushes cleanly without launching the game, clears the open-elsewhere mark, and shows a plain-word completion notice.

## 3. Conflicts & Backups (M5, M12, #6)

- [ ] **Newer remote & newer local (#6, save-relay#673):** With a game already synced on both devices, change its save on both with distinct timestamps, once with each device's copy newer; confirm the newest wins and the losing copy appears in **Game menu -> Save backups**. When the tablet's copy wins, the notice is `"Both changed: <game>'s save from this device is newer, so it is kept. The save from the service is kept as a backup."`; when the service's copy wins, it is `"Both changed: <game>'s save from the service is kept, as the one on this device is not newer. The save from this device is kept as a backup."`.
- [ ] **Tie case wording (#6, save-relay#673):** On identical timestamps, confirm the service copy is kept with the same notice as a newer service copy (`"... is kept, as the one on this device is not newer. ..."`); it never says the service's copy is newer.
- [ ] **Unreadable time asks the player (save-relay#673):** With a synthetic test save in conflict whose recorded time cannot be read, confirm both a game start and **"Sync now"** ask with **Keep synced save**, **Keep this device's** and **Cancel**. Each keep answer keeps that copy, and the other appears in **Save backups**. **Cancel** changes neither copy: the game does not start, and **"Sync now"** says nothing was changed. Leaving the game list (another app, a rotation) while **"Sync now"** asks counts as **Cancel**.
- [ ] **Backup labels (#6):** In **Game menu -> Save backups**, confirm timestamps render as `<device>, YYYY-MM-DD HH:mm:ss UTC` (never raw `T...Z` or offset strings).
- [ ] **Restore (#6):** Restore the older backup from **Save backups**; confirm the game loads the restored save and the replaced copy is kept as a backup.
- [ ] **10-backup cap (M12, #6):** Confirm **Save backups** never displays more than 10 entries (`BackupList.parse` client cap; per owner ruling 2026-12-18, server-side `save-relay` conflict-loser pruning is deferred to after 1.0).

## 4. Mirrored Clouds & 3DS Game Library (X24 / save-relay#732, X25 / save-relay#733, X27 / save-relay#735)

- [ ] **Second-cloud mirror (X24):** Add a second cloud in **Settings -> Save sync**, verify plain-word mirror status, test concurrent **Sync now** double-tap busy-guard, verify pending catch-up notice when mirror falls behind, verify mirror **Sign in again** re-auth when the second cloud token expires, and test **Remove** (confirming primary saves stay untouched).
- [ ] **3DS Game Library (X25):** Install a published 3DS title over mirrored clouds, verify live progress bar + **Cancel** mid-download + **Resume** from checkpoint, verify mid-download screen rotation or dialog close does not crash or leak the poller/showing lock, verify insufficient free-space refusal (`NO_SPACE` plain notice), verify primary-to-secondary failover (including live progress from the fallback cloud), verify app-private `games/` auto-scan lists and launches the installed title in Azahar without an extra SAF grant, and verify **Remove** deletes only the game directory without touching `sdmc/` save folders.
- [ ] **Game Library list with one cloud missing (X25, save-relay#733):** With two clouds, open **Game library** while one cannot be reached, then while one needs a new sign-in; confirm the other cloud's games are listed and a plain notice names the missing cloud (`"<cloud> did not answer, so games that are only there are not listed."` or `"Sign in to <cloud> again in Save sync. Games that are only there are not listed."`). With neither cloud reachable, confirm the notice says so and an installed game is still listed and **Remove** works.

## Sign-off Record

| Date | Build / Commit | Device(s) | Result | Notes |
|---|---|---|---|---|
| 2026-12-18 | `60887808d` (`wave13/release-gate-and-aar-pin`, local `-PsaveRelayDir` `save-relay` `1.0.0-rc.4`) | Galaxy Tab S12+ (SM-X840, Android 17) | Partial Pass (Pre-3DS XL) | Closed `#29` (live Nextcloud container + synthetic push/pull + 0 logcat secrets), `#5`, `#10` (tablet + phone-width a11y/layout), `#45` (Firefox default -> Chrome Custom Tab Dropbox sign-in), `#36` (direct re-auth after password rotation). Linked Debug (108M) & RelWithDebInfo (59M) APKs passed M8 check. Remaining: published `.aar` pin (`#2`, `#8`), Google Drive sign-in with baked OAuth secrets, and physical New 3DS XL round trip (`#9`). |
