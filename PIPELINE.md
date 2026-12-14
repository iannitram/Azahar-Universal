Stage: Dev Loop
Since: 2026-12-07
Kind: fork (upstream: azahar-emu/azahar)
Spec: SPEC.md   Roadmap: ROADMAP.md   Code map: docs/code-map.md
Platforms: android (our delta); mac, windows, linux as upstream builds them
Peers reviewed: never   (the list is in PEERS.md; the upstream is filled, peers come from a peer search at Spec)
Notes: SPEC.md and PEERS.md approved by the owner 2026-12-05 (owner ruling 2026-12-05). Dev Loop since 2026-12-07 (worked as Dev Loop since 2026-12-06): ROADMAP.md and the code map are on master, and the skeleton is the `saverelay` package with its first module and its test folder; the delta's other modules are built straight by their issues' PRs (#19-#25) rather than as stubs, which would only have collided with them. Public GitHub fork of a GPL-3.0 project; our delta is save-relay sync on Android only (save-relay M21). Upstream's AI policy forbids agent-made issues, PRs and comments there: post nothing upstream (AI-POLICY.md).

## The idea, in the owner's words

Owner rulings of 2026-12-05 (relayed by the Project Manager, grilling session for save-relay 1.0):

- On whether the Project Manager creates the fork now: "Yes, PM creates it now"
- On what to build: "Fork Azahar 1.0"

Purpose, as the ruling set it: build save-relay's save sync directly into Azahar on Android, so a 3DS game's saves sync between Azahar on the owner's Galaxy Tab S12+ and their real New 3DS XL (whose homebrew app talks to Dropbox), through save-relay with any of Dropbox, Google Drive or Nextcloud. This is part of save-relay 1.0 (Must M21, iannitram/save-relay#396; ADR 0006 added by save-relay PR #400; save-relay#341, #399).

## Why it starts at Spec

The Project Manager picked it up the day it was made, so Proposal is done. For a fork the spec is upstream's roadmap plus our delta (R18): `SPEC.md` links Azahar's own plans and lists only what we add, each item marked "keep on our fork" (Azahar's AI policy rules out sending agent-made work upstream). The delta is already shaped by the rulings above and save-relay's ADR 0006; the Project Manager still confirms it with the owner (R02) and fills `PEERS.md` before Roadmap.

Stages: Proposal -> Spec -> Roadmap -> Dev Loop -> Prototype / Beta.
What each stage means and who moves a project: `PIPELINE.md` in the pipeline repo (private).
The Project Manager updates this file when the stage changes and adds a CHANGELOG line.
