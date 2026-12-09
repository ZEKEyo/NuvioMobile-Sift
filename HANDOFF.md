# Nuvio Sift for iPhone: handoff (read this first)

Context for any developer or AI agent picking up the iPhone side of Sift. Last updated 2026-12-09.

This repo is `ZEKEyo/NuvioMobile-Sift`, a fork of NuvioMedia/NuvioMobile. **Work on branch `cmp-rewrite`, the default; `main` is legacy.**

The main project, with its features, rules and priorities, lives in **`ZEKEyo/NuvioTV-Sift` (branch `dev`)**, the Android TV app and hub for every platform. Read that repo's `HANDOFF.md` too.

## What Sift is
An unofficial Nuvio fork with three flagship features:
1. **Profanity filter.** Censors subtitles and mutes swears.
2. **Dubtitles.** Matches English subtitles to the English dub audio.
3. **Scene skipping.** Planned.

All three are on Android TV. **The iPhone app has none of them yet.** It is plain Nuvio rebranded so it can sit next to regular Nuvio.

## Working rules (from the owner)
- **Batch, then push.** Keep fixes batched and push only when the owner says "push".
- **Docs need no build.** Docs-only commits use `[skip ci]`.
- **Every push to `cmp-rewrite` without `[skip ci]` builds a new IPA,** which takes about 27 minutes.
- **The owner sideloads** with LiveContainer and SideStore on a free Apple ID, on an iPhone 17 Pro. Regular Nuvio and Nuvio Enhanced are also installed, so Sift must keep its own app id.
- **Never mention "CleanStream" or "Clean Stream".**

## Stack
- Kotlin Multiplatform with Compose Multiplatform. Shared code is in `composeApp/`; the Xcode project is in `iosApp/`.
- Playback on iOS uses mpv via MPVKit (`MPVKit/`).
- Audio-to-subtitle sync and an English speech model already exist on iOS in `composeApp/src/iosMain/kotlin/com/nuvio/app/features/audiosync/` (`IosAsrModel.kt`, `AudioSyncNative.kt` and others). Sift's muting will build on these.

## Sift changes made so far
- **`iosApp/Configuration/Config.xcconfig`:** `PRODUCT_BUNDLE_IDENTIFIER=com.nuvio.app.sift$(TEAM_ID)` and `INFOPLIST_KEY_CFBundleDisplayName=Nuvio Sift`.
- **`.github/workflows/sift-ios-build.yml`** (new) runs on push to `cmp-rewrite` and on workflow_dispatch, on the `xcode-27` runner. Its steps:
  1. Writes `local.properties` with Nuvio's public sign-in config (`NUVIO_SUPABASE_URL=https://api.nuvio.tv` plus the publishable anon key). The build fails without this file.
  2. Runs `scripts/prepare-ios-dependencies.sh`, then `scripts/build-ios-ipa.sh`.
  3. Uses the **Debug** configuration by default. A Release build took about 2 hours on Kotlin/Native. The repo variable `SIFT_IOS_CONFIGURATION` overrides this.
  4. Publishes release `ios-sift-N` with an **unsigned** `nuvio-sift.ipa` and a `sidestore.json` source. The bundle id has `$(TEAM_ID)` stripped (`com.nuvio.app.sift`), and the workflow keeps the last 5 releases.
- **`update-store-source.yml`** is gated to the upstream repo (`if: github.repository == 'NuvioMedia/NuvioMobile'`), so it doesn't run here.
- **Xcode 26.6 lacked the iOS 27 APIs this code uses.** That is why the workflow uses the `xcode-27` runner.

## Current state (2026-12-09)
- **`ios-sift-4` is the latest release**, the first IPA confirmed to build with a correct SideStore source.
  - SideStore source: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json
- **It is waiting for the owner's install test:** sign-in, addons showing up, and playback.
- **Nothing is batched or unpushed** apart from this file.

## Next priorities, in order
1. **Fix whatever the owner's install test finds.**
2. **Sift censoring:**
   - A Remove Profanity setting.
   - Censored addon subtitles fed to mpv.
   - Built-in (embedded) tracks censored line by line at first.

   Port the word list and matching from NuvioTV-Sift: `ProfanityMatcher`, `CleanCue` and `SiftEngine` under `app/src/main/java/com/nuvio/tv/ui/screens/player/sift/`. The Java/Kotlin logic should move into `commonMain` where possible.
3. **Muting:** whole-line mute first, then word-exact using the iOS speech model in `features/audiosync`.
4. **Dubtitles and Last used,** ported from NuvioTV-Sift (`dubtitle/`, `core/sift/`).
5. **Optional:** mirror iPhone releases to NuvioTV-Sift's releases page. This needs a PAT secret from the owner.

## Paused
- **Apple TV (tvOS).** The owner has no Apple TV to test on.
