# AGENTS.md — NuvioMobile-Sift

Technical instructions for AI coding agents working on `ZEKEyo/NuvioMobile-Sift` (branch `cmp-rewrite`).

## Start Here
1. **Read `HANDOFF.md` first** — it holds the current live release state, KMP/Compose Multiplatform + iOS Swift (`iosApp/`, `MPVKit/`) architecture, CI workflow (`.github/workflows/sift-ios-build.yml`), and priorities.
2. **Work on branch `cmp-rewrite`** (`main` is legacy). Also check `ZEKEyo/NuvioTV-Sift` (branch `dev`) and its `HANDOFF.md` for shared TV/Mobile parity.

## Core Working Rules
- **Batch, then push:** Keep fixes batched locally; commit and push only when the owner asks to push.
- **Keep `HANDOFF.md` & `AGENTS.md` updated:** Update `HANDOFF.md` whenever release state, architecture, or priorities change, and update `AGENTS.md` whenever a major new feature, folder, or build/release rule is added (skip for small bugfixes or routine version bumps).
- **Docs need no build:** Always include `[skip ci]` in commit messages for docs-only commits (every push to `cmp-rewrite` without `[skip ci]` triggers a long `xcode-27` IPA build).
- **Bundle ID:** Preserve the separate `com.nuvio.app.sift` bundle identifier so Sift installs cleanly alongside regular Nuvio on iOS.
- **Naming rule:** Always call the project **Nuvio Sift** / **Sift** — never use the old legacy name in code, UI, or docs.
- **Communication:** Plain English and concise summaries.
