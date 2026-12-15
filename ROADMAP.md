# Roadmap

From `SPEC.md` to this fork's 1.0: save-relay save sync built into Azahar on Android, so a 3DS save moves between the owner's New 3DS XL and Azahar-Universal on the Galaxy Tab S12+. Everything else is upstream Azahar's (its milestones: https://github.com/azahar-emu/azahar/milestones). How the code is laid out: `docs/code-map.md`. This fork's 1.0 is part of save-relay's 1.0 (Must M21, save-relay#396).

Drafted at Spec on 2026-12-05; `SPEC.md` and the peers were approved the same day (owner ruling 2026-12-05), which added M10-M13 and their issues.

Updated: 2026-12-15

features:
- sync-link: save-relay's Android library linked into the app, pinned with a checksum, its licence shown (#2) (release: 1.0)
- app-identity: Installs as "Azahar Universal" with its own application id, beside the official Azahar (#15) (release: 1.0)
- save-map: Azahar's per-title save folder mapped to save-relay's save set, relay game `3ds-<title id>`, with every title's extdata always (#3, #16) (release: 1.0)
- sync-hooks: Pull on game start, push on quit, the open-elsewhere mark until quit, a checkpoint push in the background, every game on with a per-game off switch (#4, #12, #17, #26) (release: 1.0)
- sign-in: The Save sync settings screen for Dropbox, Google Drive and Nextcloud (#5, split into #27, #28, #29) (release: 1.0)
- conflict: Newest wins, the older copy kept as a backup to restore from the game's menu, 10 per game (#6) (release: 1.0)
- upstream-sync: Upstream Azahar taken by merge, never cherry-pick (#7) (release: 1.0)
- ci: The fork's Android build and tests in CI (#8) (release: 1.0)
- device-gate: The owner's round trip on the New 3DS XL and the Galaxy Tab S12+ (#9, save-relay#399) (release: 1.0)
- design-pass: The design pass on the save-sync screens, the last stage before 1.0 (#10) (release: 1.0)
- desktop-sync: Sync in desktop Azahar on Windows and Linux (#11, save-relay#397) (release: after-1.0)

One line per feature, in the pipeline's block format: `- <id>: <title> (release: 1.0|after-1.0)`. Every issue carries exactly one `feature:<id>` label and the milestone `1.0` or `After 1.0`.

## Milestones

- **1.0:** #2-#10, #12, #15-#17 and #26-#29 (#5 is the parent of #27-#29). Done when the owner's device gate (#9) passes and the design pass's issues (#10) are built. Then save-relay's gate G12 (save-relay#399) can close.
- **After 1.0:** #11 (desktop Azahar). Also after 1.0, outside this repo: other emulators and forks (save-relay#395), Nextcloud or Google Drive on the console (save-relay#398), and the save manager app (save-relay#403).
- **Not planned:** macOS and iOS (owner ruling 2026-12-15: "We'll probably never run Azahar on Maco OS or iOS"). This fork builds, checks and plans nothing for them; the macOS and iOS CI jobs run only by hand (`workflow_dispatch`).

## Stages

Each stage's issues may run in parallel; a later stage waits for the one before it (the issues' `Blocked by` lines are the exact order).

| Stage | Issues | What it gives | Waits on |
|---|---|---|---|
| 1. Fork plumbing | #7 upstream sync, #8 Android CI, #2 link save-relay, #15 own app id and name | the fork builds in CI with save-relay linked, installs beside official Azahar and is current with upstream | a save-relay release carrying the `.aar` (save-relay#375, closed) for #2's pin; #19 builds against a local save-relay until then |
| 2. Map and sign-in | #3 save map, #16 extdata always; sign-in (#5): #27 the Save sync screen with Dropbox, then #28 Google Drive and #29 Nextcloud | a title maps to its relay save set; the tablet signs in to any of the three services | save-relay#393 (layout map); sign-in waits on #19 (link) and #25 (the shared `SaveRelayLink`) |
| 3. Sync | #4 pull on start, push on quit, the mark; #26 its follow-ups; #12 background checkpoint; #17 per-game switch; #6 conflict, restore and 10 backups | M2-M6, M10 and M12 on fakes of all three services | stage 2 |
| 4. Device gate | #9 | the owner's round trip, New 3DS XL to tablet and back, on a release candidate | stage 3; save-relay#341 (the console app) |
| 5. Design pass (last, R04) | #10, then the `design-pass` issues it files | the new screens look and read right beside Azahar's own | stage 3 (a running build); re-run any gate step a design fix touches |

Peer code: the Tandem import (GPL-3.0, `PEERS.md`) is the base for #3's Azahar layout and config reading.

## Mac, PC and Linux (R04)

- **1.0 is Android only** (owner ruling 2026-12-05). Our delta touches only `src/android/`; upstream's desktop builds (Windows, Linux) and its libretro core keep building from upstream's own CI unchanged, with no sync in them; the macOS and iOS jobs run only by hand (#48).
- **After 1.0:** desktop Azahar sync (#11) in the Qt front end (`src/citra_qt/`) on Windows and Linux (including SteamOS), linking save-relay's desktop library; the user folder differs per OS and per package (native, Flatpak, AppImage), which save-relay#393's layout map lists.

## Risks

- **Upstream moves fast** (Azahar releases often). Each sync re-runs the hooks' tests (#7); a moved lifecycle call breaks #4 visibly in CI rather than silently on the tablet.
- **save-relay pieces not built yet:** the Android release asset (save-relay#375), the 3DS layout map (#393) and the console app (#341). Stage 1 and 2 issues can stub against the wrapper's documented calls until they land.
- **Force-stop:** a launcher or Android may kill the app without an "on close"; #12's checkpoint covers it.
- **App id:** the fork installs beside official Azahar with its own id (M11, #15). Each upstream merge must keep our `applicationId` lines and `app_name` (#7's conflict rule).
