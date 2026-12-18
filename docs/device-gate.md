# Device Gate Checklist (#9, save-relay#399, save-relay#735)

Hardware verification checklist for Azahar-Universal 1.0 on the owner's **New 3DS XL** and **Galaxy Tab S12+** (running a release-candidate linked build). Never commit or paste real saves, keys, or dumps into logs or issues (`SPEC.md` M8/W6).

## Pre-flight Setup

- [ ] **Build:** Linked arm64 APK (`assembleVanillaRelWithDebInfo` or `assembleVanillaRelease`) with `libsave_relay.so`, `assets/licenses/save-relay/LICENSE`, and `assets/licenses/save-relay/NOTICE` verified inside the APK.
- [ ] **Side-by-side install (M11, #15):** Install **Azahar Universal** next to official Azahar on the Galaxy Tab S12+; confirm both icons appear and official Azahar's data is untouched.
- [ ] **Licences screen (M8, #2):** Open **About -> Licences** and confirm **save-relay** (MIT) and its NOTICE appear.
- [ ] **Smoke test (#2):** Run `SaveRelaySmokeTest` on arm64 device (passes all 3 tests).

## 1. Sign-in & Providers (M1, #5, #27, #28, #29, #36, #45)

- [ ] **Firefox-default Custom Tab (#45):** Set Firefox as the tablet's default browser. Open **Settings -> Save sync -> Dropbox**; confirm sign-in opens in Chrome Custom Tab, completes, and returns cleanly to Save sync without leaving a stale browser tab on Back.
- [ ] **Dropbox sign-in / sign-out (#27):** Confirm service name and account appear after sign-in; tap Sign out and confirm screen returns to "not signed in"; check `logcat` for zero tokens or credentials.
- [ ] **Google Drive sign-in / sign-out (#28):** Sign in, verify account display, sign out.
- [ ] **Nextcloud sign-in / sign-out (#29):** Sign in against Nextcloud (WebDAV `PROPFIND`/`MKCOL`/`MOVE`/`COPY`), verify account display, sign out.
- [ ] **Sign in again re-auth (#36):** Revoke/expire token on provider; launch a synced game and confirm the **"Sign in again"** notice action opens Save sync and starts re-authentication; also confirm tapping the provider row directly re-authenticates without signing out first.
- [ ] **Activity recreation (#27):** With "Don't keep activities" enabled, complete a browser sign-in and confirm `SignInReturnActivity` returns to the Save sync submenu (not a blank settings menu).

## 2. Save Sync Lifecycle & Console Round Trip (M2, M3, M4, M6, M7, M10, M13, #4, #12, #17)

- [ ] **Console -> Tablet (M2, M7):** Save a 3DS title on the New 3DS XL and push via the console Wi-Fi app (`save-relay#341`). Start the same title in Azahar-Universal on the Galaxy Tab S12+ and confirm it loads the exact console save.
- [ ] **Open-elsewhere mark (M4):** While the title is open on the tablet, check from the console/second device that the title reports open on the tablet.
- [ ] **Background checkpoint & real flush (M4, #12):** Make an in-game save (real gameplay, not `adb`), press Home to background Azahar-Universal, wait ~5 s, and verify the checkpoint pushed while keeping the open-elsewhere mark. Force-stop Azahar-Universal and confirm the saved progress is present on the server.
- [ ] **Tablet -> Console (M3, M7):** Make a new in-game save on the tablet, quit via the in-game menu, confirm quit push completes and clears the open-elsewhere mark, and load that save on the New 3DS XL.
- [ ] **Extdata parity (M13, #16, #61):** Repeat round trip with a title that stores progress in extdata; confirm both save and extdata move together and no shared extdata is touched.
- [ ] **Offline start (M6):** Turn on Airplane mode, launch a synced game, confirm plain-word offline notice appears and the game boots on the local save untouched.
- [ ] **Per-game switch (M10, #17):** Long-press a game -> toggle **"Sync this game"** OFF, launch and quit, confirm zero pull/push/mark; restart app and confirm switch stays OFF; toggle back ON and confirm next launch syncs.

## 3. Conflicts & Backups (M5, M12, #6)

- [ ] **Newer remote / newer local / tie:** Modify save on both devices; confirm newest wins, a plain notice appears, and the losing copy appears in **Game menu -> Save backups**.
- [ ] **Restore:** Restore the older backup from **Save backups**; confirm the game loads the restored save and the replaced copy is kept as a backup.
- [ ] **10-backup cap (M12):** Confirm **Save backups** never displays more than 10 entries.

## 4. Mirrored Clouds & 3DS Game Library (X24 / save-relay#732, X25 / save-relay#733, X27 / save-relay#735)

- [ ] **Second-cloud mirror (X24):** Add a second cloud in **Settings -> Save sync**, verify plain-word mirror status, trigger **Sync now**, verify pending catch-up notice when mirror falls behind, and test **Remove**.
- [ ] **3DS Game Library (X25):** Install a published 3DS title over mirrored clouds, test Cancel mid-download, verify primary-to-secondary failover, verify installed title launches in Azahar, and verify Remove deletes only the game directory without touching `sdmc/` save folders.

## Sign-off Record

| Date | Build / Commit | Device(s) | Result | Notes |
|---|---|---|---|---|
| _YYYY-MM-DD_ | _commit / APK_ | New 3DS XL + Galaxy Tab S12+ | _Pass / Fail_ | _Record any findings here (no real save/key data)_ |
