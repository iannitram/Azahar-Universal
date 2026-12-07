# Spec

**1.0 means:** I save a 3DS game on my New 3DS XL, start the same game in Azahar-Universal on my Galaxy Tab S12+, and it loads that save with no file copying by hand; when I quit it there, my console gets the newer save next time; if both changed, the newer one wins and I can bring back the older one from the game's menu. The tablet syncs through whichever of Dropbox, Google Drive or Nextcloud I signed in to (the console uses Dropbox).

**Approved by me:** 2026-12-05, owner ruling 2026-12-05 to the Project Manager, in the question tool, relayed on PR #13: "Approve (Recommended)" for this spec. In the same round: "Approve all (Recommended)" (the peers in `PEERS.md`), "Yes, all on (Recommended)" (M10), "Next to it (Recommended)" (M11), "10 (Recommended)" (M12) and "Always" (M13, which replaced the recommended "only where needed"). M10-M13 were added from those answers the same day.

A project is Spec'd only when the line above has a date and a link. Change a Must or a Won't after approval and the approval line goes back to "not yet" until I approve again.

## This is a fork: upstream's roadmap plus our delta (R18)

Everything Azahar itself does and plans is upstream's. Its public roadmap is its GitHub milestones: https://github.com/azahar-emu/azahar/milestones (open on 2026-12-05: 2127.1, 2128.0, 2129.0). We take all of it by merging upstream (#7) and plan none of it here.

Our delta is save sync in the Android app, through save-relay (iannitram/save-relay, MIT, linked in). It is part of save-relay's 1.0: Must M21 there (save-relay#396 is its working issue; ADR 0006 there, added by save-relay PR #400; save-relay#399 the shared device gate). Every item below is marked **keep on our fork**: Azahar's `AI-POLICY.md` forbids agent-made issues, pull requests and comments, so nothing goes upstream.

Owner rulings behind this spec, 2026-12-05: "Fork Azahar 1.0"; Azahar on Android only for 1.0 (desktop Azahar and other emulators after 1.0); conflicts: newest wins and the older copy is kept as a restorable backup; "keep the lock until quit" (a background push is a checkpoint that keeps the open-elsewhere mark); iOS after 1.0; the save manager app after 1.0; no game data, saves, keys or dumps in any repo.

## Musts

Each Must is something a person can do and see. Each one gets its own issue, and each issue names the check that proves it. All are **keep on our fork**.

| # | Must | Done looks like | Check |
|---|---|---|---|
| M1 | WHEN I open the app's settings and choose Save sync, THE APP SHALL let me sign in to one of Dropbox, Google Drive or Nextcloud, show which one and the account name, and let me sign out. | A Save sync screen in Azahar's settings style; after sign-in it names the service and account; sign-out returns it to "not signed in". | sign-in, sign-out and refresh on each service's fake; no token in logcat (#5) |
| M2 | WHEN I start a game, THE APP SHALL fetch that title's newest save from the service before the game reads it. | The game opens on the save I last made on another device. | synthetic round trip on fakes of all three services (#4) |
| M3 | WHEN I quit the game, THE APP SHALL upload its save. | The other device gets this save at its next start. | same test, close side (#4) |
| M4 | WHILE a game is open, THE APP SHALL keep the title's open-elsewhere mark on the service until I quit; WHEN the app goes to the background, it SHALL push a checkpoint and keep the mark. | Another device starting the game is told it is open on the tablet; a save made before switching apps is not lost if the app is then killed. | mark set at launch, kept through a background checkpoint, cleared at quit; a force-quit leaves it for the next start (#4, #12) |
| M5 | IF the tablet's save and the service's save both changed, THE APP SHALL keep the newest and keep the older copy as a backup I can restore from the game's menu. | A notice says a conflict happened; the game's menu lists the backup; restoring it keeps the replaced copy as a backup in turn. | unit tests on synthetic saves; equal content is not a conflict (#6) |
| M6 | IF a fetch or upload fails or is cut off, THE APP SHALL leave the local save as it was and tell me in plain words; with no network the game SHALL still start on the local save. | No half-written save, ever; a short notice instead of an error code. | kill during push and pull; offline start (#4) |
| M7 | WHEN the console's Wi-Fi app (save-relay#341) has pushed a title's save, THE APP SHALL find it under the same title, file for file. | A save made on the New 3DS XL is the one Azahar loads. | synthetic console snapshot in #341's format maps onto a synthetic Azahar tree (#3) |
| M8 | THE APP SHALL show save-relay's licence and notice on its licences screen and stay GPL-3.0; no game files, saves, keys or dumps SHALL be in the repo, CI, a release or a log. | save-relay appears in About, Licences. | build check in CI; repo checks (#2, #8) |
| M9 | WHEN Azahar releases a new version, the fork SHALL take it by merging upstream, with the sync hooks checked after each merge. | The fork is never far behind official Azahar. | sync PR by a real merge; the hooks' tests run in it (#7) |
| M10 | ONCE I am signed in, THE APP SHALL sync every game with no setup, and each game's menu SHALL have a switch to turn sync off (and on) for that game. | A new game syncs at once; a switched-off game is never fetched, uploaded or marked. | switch state survives a restart; switched-off game on a fake service (#17) |
| M11 | THE APP SHALL install as its own app, named "Azahar Universal", with its own application id, beside the official Azahar app. | Both apps on the tablet at once; the launcher shows "Azahar Universal". | debug and release installs next to official Azahar; the APK's id for both flavors (#15) |
| M12 | WHEN a conflict keeps an older copy, THE APP SHALL keep up to 10 older copies per game, dropping the oldest first. | The game's backups list never shows more than 10. | an 11th backup drops the oldest (#6) |
| M13 | THE APP SHALL sync every game's extdata together with its save, always (never shared extdata). | A game that keeps progress in extdata carries it across too. | save set holds save and extdata; shared id refused (#16) |

The shared device gate is #9 (save-relay#399): the owner runs M2-M7, M10, M11 and M13 on the New 3DS XL and the Galaxy Tab S12+.

## Shoulds

- S1: The skip list of titles whose saves cannot safely move (Cloudpoint keeps one, e.g. titles tied to online services); a skipped title says why.
- S2: A "Sync now" item in the game's menu.

## Won'ts

Things 1.0 will not do, so nobody builds them by accident.

- W1: Desktop Azahar (Windows, macOS, Linux) sync: after 1.0 (#11; save-relay#397).
- W2: iOS: after 1.0 (there is no official Azahar iOS app to fork today).
- W3: Other 3DS emulators or forks: after 1.0 (save-relay#395).
- W4: The save manager app (save-relay's own small standalone app, later inside Hangar): after 1.0 and not in this repo (save-relay#403).
- W5: Save states, cheats, mods, textures, shaders, settings or system files: only the game's own save and its extdata (M13); shared extdata never.
- W6: Game files, ROMs, decrypted titles, `boot9.bin`, `movable.sed`, `seeddb.bin`, `aes_keys.txt`, seeds or any key or dump, anywhere (M14 in save-relay).
- W7: Cartridge saves and the console's secure value (save-relay ruling of 2026-11-25, #330 there).
- W8: An SD-card route between console and tablet ("Wi-Fi app only").
- W9: Anything posted to azahar-emu: no issues, pull requests or comments (its `AI-POLICY.md`).
- W10: Changes to Azahar outside the Android front end's sync hooks, settings and game menu.

## Prior art

The upstream and the peer list are in `PEERS.md` at the repo root, filled during Spec and approved by me. Tandem (GPL-3.0) is the one peer whose code fits this delta (Azahar's Android save layout); the rest are ideas.

## Problem

A 3DS game I play on my New 3DS XL and in Azahar on my tablet has two separate saves. Moving one means copying files by hand between the console's SD card and the tablet, and it is easy to overwrite the newer save with the older one.

## Solution

The fork of Azahar on my tablet syncs each game's save by itself: it fetches the newest save when I start a game and uploads it when I quit, through the service I chose. The console's Wi-Fi app does the same on Dropbox. If both changed, the newest wins and the older one stays as a backup I can bring back.

## User stories

1. As a player, I want the tablet to load the save I just made on my console, so that I can carry on where I stopped.
2. As a player, I want the console to get the save I made on the tablet, so that I can switch back.
3. As a player, I want to see that a game is still open on another device, so that I don't play two copies at once.
4. As a player, I want the older save kept when both changed, so that I never lose progress by mistake.
5. As a player with no network, I want the game to start anyway, so that sync never stops me playing.
6. As the owner, I want the fork to stay current with Azahar, so that I get its fixes without waiting.

## Implementation decisions

- **Inside the emulator, not beside it.** The hooks sit in the Android front end, where a title starts and stops (ADR 0006 in save-relay). No second app, no folder grant, no "is Azahar running" guess.
- **save-relay does the syncing.** The fork links save-relay's Android library (C interface plus Kotlin wrapper, its `.aar` release asset, save-relay#375) pinned to a release tag and checksum. The fork supplies only what save-relay asks a host app for (HTTP, credential storage, folders) and the Azahar-specific parts: the title-to-folder map, the hooks, the sign-in screen and the backup list.
- **Relay game id** `3ds-<title id>` (16 lowercase hex digits), shared with the console app; the map follows save-relay's `threeds::layout` (save-relay#393).
- **Save folder:** under Azahar's user folder, `sdmc/Nintendo 3DS/<32 zeros>/<32 zeros>/title/<title id high>/<title id low>/data/00000001/`, plain extracted files, read and written through Azahar's Storage Access Framework tree. Extdata (`.../extdata/00000000/<8 hex>/`) for every title, always (M13), in the same relay game; shared extdata never.
- **Conflict rule:** newest by save-relay's manifest time wins; the loser is kept as a backup on the service, up to 10 per game (M12); equal content is not a conflict. This rule is for the 3DS route only (save-relay Q9).
- **Open-elsewhere mark** set at launch, kept through background checkpoint pushes, cleared on quit (owner ruling "keep the lock until quit").
- **App identity:** its own application id for both flavors and the name "Azahar Universal" (M11); the Kotlin namespace stays upstream's, so merges stay easy.
- **Which games:** all, once signed in; a per-title off switch kept in the app's own settings (M10).
- **Licences:** the fork stays GPL-3.0; save-relay's MIT notice ships in the app. Imported peer code keeps its own header and is listed in `PEERS.md`.

## Testing decisions

- Kotlin unit tests (JVM) for the map, the conflict choice and the hook ordering, over a synthetic Azahar tree with invented title ids; fakes of the three services from save-relay's Android library.
- No real save, key or dump in any fixture. The owner's own 3DS dump (a mirror of the console's current saves, kept on the owner's own drive) is the baseline for the owner's local tests only: tests run on a copy, never on the original, and nothing read from it is committed or pasted.
- Device proof is #9 (with save-relay#399); a green test is not device proof.

## Further notes

- The six open questions of the drafting PR (#13) were answered by the owner on 2026-12-05; the answers are the approval line and M10-M13.
- Upstream's own CI (desktop builds, libretro) keeps running on the fork as upstream ships it; our checks are the Android job (#8).
