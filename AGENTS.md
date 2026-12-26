# Rules for agents in this repo

Everything you need to work here is in this repo. The full pipeline and rules live in the pipeline repo (private): `PIPELINE.md`, `RULES.md`, `RUBRIC.md`, `roles/`; this is the short copy.

1. **Find the stage** in `PIPELINE.md`. The spec is `SPEC.md`, the plan `ROADMAP.md`, the code map `docs/code-map.md`.
2. **Work from an issue.** Take one that is not `in-progress` and not blocked; add `in-progress` before you start. Its body is your brief; an Easy issue has a "Qwen brief" section with the expected results and the code map snippet.
3. **Your own platform's issues first.** Mac, Windows and Linux all matter: say which you built on.
4. **Prove it**: build it, run the issue's tests and lint, then open the PR with that output in its body (R40; the reviewer checks the expected results).
5. **Label the PR** `by:<machine>` and `model:<model>`, and write `Closes #N` (a PR that meets only part of the issue writes `Refs #N` and a `Still owed:` entry naming what is left).
6. **A failed job** gets a comment on the issue saying what happened, and the issue moves up one size (Easy -> Medium -> Hard).
7. **Upstream and peers** are in `PEERS.md`: "upstream" means the repo in its Upstream section. Reuse a peer's code only as that file says.
8. **Use the project's words** from `GLOSSARY.md` and the decisions in `docs/adr/`.
9. **No private details** in code, commits or PR text: no names, e-mail addresses, home paths or machine names. Commit as the no-reply identity.

## This fork

10. **Our delta only.** This is a fork of `azahar-emu/azahar` (upstream, see `PEERS.md`). Our issues and code cover only what we add: save-relay save sync in the Android app. Everything else is upstream's; take it by the upstream sync (a real `git merge` of upstream's `master`, never a cherry-pick or rebase); the steps and the conflict rule are in `docs/upstream-sync.md`.
11. **Post nothing upstream.** Azahar's `AI-POLICY.md` forbids agent-made issues, pull requests and comments, and LLM-written descriptions. No agent opens, comments on or files anything at `azahar-emu/azahar`. The `upstream` remote has push disabled.
12. **Licences.** The fork stays GPL-3.0 (`LICENSE.txt`). save-relay is MIT, which GPL-3.0 allows us to link: the combined Android app ships under GPL-3.0 and keeps save-relay's MIT notice with its NOTICE and licence files.
13. **No game data, ever (M14).** No game files, ROMs, decrypted titles, CIAs or 3DS files, saves from real games, `boot9.bin`, `movable.sed`, `seeddb.bin`, `aes_keys.txt`, seeds or any other keys or dumps go into this repo, a PR, CI, a release, a log or an issue. Tests use synthetic fixtures only. The owner's own 3DS dump is for local device testing by the owner only; nothing read from it is committed or pasted.
14. **Upstream's whitespace rules hold** in `src/` and `CMakeLists.txt` (`hooks/pre-commit`, clang-format in CI): no tabs, no trailing spaces.

## Shared Foundations (`save-relay`, `universal-libs`, pipeline repo)

Before designing or writing Android save-sync, thin-asset, or packaging code for our delta, pull and check our shared repos first:

1. **`iannitram/save-relay`** (`<dev root>/save-relay`, public):
   - Canonical sync engine and Android AAR (`README.md`, `docs/assets.md`, `docs/hub.md`, `docs/android.md` — pin `save-relay-<ver>-aarch64-linux-android.aar` or `-java.aar`, never both; keep MIT `NOTICE` alongside GPL-3.0). File shared-core defects back in `iannitram/save-relay`.
2. **`universal-libs`** (`<dev root>/universal-libs`, private — tag `v0.5.0+`):
   - Read `docs/platforms/android.md` and `docs/play-tests.md` for Android packaging, 16 KiB ELF alignment, and device test discipline; upstream game-neutral Android packaging fixes back to `universal-libs`. (Do not pull unrelated console recomp crates into this delta-only emulator fork.)
3. **Pipeline repo (private):**
   - Factory rules (`RULES.md`), local merge (`tools/merge-pr/merge_pr.py`), release gate (`tools/releasecheck.py`), and interactive dev-build overlay (`reference/dev-overlay-loop.md`).
