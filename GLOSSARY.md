# Glossary

The project's own words, one line each. `/grill-with-docs` adds to this during the interview; code, issues and specs use these words. Words shared with save-relay mean exactly what save-relay's `GLOSSARY.md` says; they are repeated here only where this fork uses them.

| Term | Means | Not to be confused with |
|---|---|---|
| save-relay (the library) | The MIT sync library linked into this app from its Android release asset; it talks to the service and keeps the manifest, history and mark | the save manager app |
| service | Where the saves are kept, chosen once at sign-in: Dropbox, Google Drive or Nextcloud (the console app uses Dropbox only) | an Android service |
| title id | A 3DS game's 64-bit id, written as 16 lowercase hex digits; the high half `00040000` is a game, `0004000e` an update, `0004008c` DLC | the game's product code |
| relay game | save-relay's name for one game on the service; for a 3DS title it is `3ds-<title id>`, the same on the tablet and the console | Azahar's game list entry |
| user folder | Azahar's own folder on the tablet, picked by the player through Android's folder picker and reached through `DocumentsTree` | the app's private storage, where sign-in tokens live |
| save folder | A title's save files under the user folder: `sdmc/Nintendo 3DS/<32 zeros>/<32 zeros>/title/<high>/<low>/data/00000001/`, plain files | the console's save archive, which the console app opens and commits |
| extdata | A title's extra data folder (`.../extdata/00000000/<8 hex>/`); synced with every title's save, always (owner ruling 2026-12-05, M13) | shared extdata, which is never synced |
| save set | All of one title's save files on one device, synced as a unit | a single save slot or a save state |
| open-elsewhere mark (mark) | save-relay's small file on the service naming the device that has a game open; here it is set when a game starts and cleared only when it is quit | a lock: it never blocks, it only tells the other device |
| checkpoint push | A push made when the app goes to the background with a game open; it keeps the mark (owner ruling "keep the lock until quit") | the push at quit, which clears the mark |
| backup (older copy) | The losing save in a conflict, kept on the service with its time so it can be restored from the game's menu | Azahar's save states |
| conflict | Both the tablet's save and the service's save changed since the last sync; the newest wins | held (another device's mark is present) |
| console app | save-relay's 3DS homebrew Wi-Fi app on the New 3DS XL, which pushes and pulls saves straight to Dropbox (save-relay#341) | Azahar |
| save manager app | save-relay's own small standalone app for games without built-in sync; Android first, later part of Hangar; after 1.0, not in this repo | this fork |
| upstream sync | Taking Azahar's newest `master` into this fork by a real `git merge` on a `sync/<date>` branch, never a cherry-pick | posting to Azahar, which we never do |
| device gate | The owner's own check on the real New 3DS XL and Galaxy Tab S12+ (#9, save-relay#399); a green test is not one | CI |
