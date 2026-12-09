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
- **Always keep `HANDOFF.md` updated in GitHub** whenever state, rules, or priorities change.
- **Docs need no build.** Docs-only commits use `[skip ci]`.
- **Every push to `cmp-rewrite` without `[skip ci]` builds a new IPA.** First cold build took ~27 min; warm-cache builds take ~15 min (and SwiftPM + native dep caching is batched to cut that further).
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
- **`ios-sift-6` is the latest release.** The owner tested it 2026-12-09: playback works. Some instability while browsing settings went away after the owner disabled their plugins globally.
  - SideStore source: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json
  - Direct latest IPA URL: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/nuvio-sift.ipa
- **Included in `ios-sift-6`:**
  - **Stream crash fix:** `StreamRegex` (`commonMain` / `androidMain` / `iosMain`) uses native `NSRegularExpression` (ICU) on iOS for `StreamBadgeRules`, `StreamAutoPlaySelector`, and `StreamAutoPlayPolicy` to prevent Kotlin/Native recursive regex stack overflows; `StreamBadgeMatcher` also uses fast-path zero-regex whitespace normalization.
  - **iPhone Sift step 1 (profanity censoring):**
    - Ported `ProfanityMatcher` (linear O(n) scanner), `CleanCue`, `SiftSubtitleCensor`, and `SiftPreferencesRepository` into `commonMain/features/sift/`, with per-profile persistence (`SiftPreferencesIos` / `SiftPreferencesAndroid`).
    - Added **"Remove Profanity (Nuvio Sift)"** toggle in **Settings → Playback → Subtitles** (`SiftPlaybackSettings.kt`) and in the **in-player subtitle style panel** (`SubtitleStylePanel.kt`).
    - Wired iOS subtitle censoring in `PlayerEngine.ios.kt`, `MPVPlayerBridge.swift`, and `AutoSyncMpvPlatform.ios.kt`: addon subtitles are pre-censored and fed to mpv (and AutoSync retimed files are censored on write), and built-in/embedded tracks (including ASS/SSA) plus live overlay lines are censored line by line with zero uncensored flash.
  - **Bundle ID fix:** `iosApp/iosApp.xcodeproj/project.pbxproj` target `PRODUCT_BUNDLE_IDENTIFIER` values updated to `com.nuvio.app.sift$(TEAM_ID)` (and `.DownloadsWidgetExtension`).
  - **Faster iOS CI builds:** `.github/workflows/sift-ios-build.yml` now caches SwiftPM `SourcePackages` / `SwiftPMModuleCache.noindex` and `../nuvio-engine` + `../nuvio-usenet-engine`.
- **Batched locally, NOT pushed yet: iPhone Sift step 2a, whole-line muting**
  - `SiftMute.kt` (commonMain) decides per subtitle line. It strips ASS tags `{...}`, HTML tags `<...>` and the line breaks `\N` / `\n` / `\h` before matching. Already-censored lines (`****`, `f**k`) count as swears, so pre-censored addon subtitles still mute. Tests are in `commonTest/.../SiftMuteTest.kt`.
  - **New setting:** "Mute Swears (Nuvio Sift)", on by default. It is in Settings → Playback → Subtitles and in the in-player subtitle panel. It only works while Remove Profanity is on.
  - `SiftPreferencesRepository` now uses generic key-based `load`/`save` (`sift_clean_swears`, `sift_mute_swears`). It is persisted by `SiftPreferencesIos` / `SiftPreferencesAndroid`.
  - **iOS wiring:**
    - `PlayerEngine.ios.kt` calls `bridge.setSiftMuted(...)` whenever the on-screen line (`subtitleText`) changes.
    - `NuvioPlayerBridge.setSiftMuted` leads to `MPVPlayerViewController.setSiftMuted`, which sets mpv `mute = userMuted || siftMuted`. That way Sift never unmutes something the user muted.
  - **Limits:**
    - It needs a text subtitle selected and visible. Bitmap subtitles (PGS) can't be read.
    - Muting starts when the line appears, not exactly on the word. Word-exact muting is step 2b.

## Next priorities, in order
1. **Push step 2a (whole-line mute)** when the owner says "push". It builds as `ios-sift-7`; then test that swears go silent and that the user's own mute still works.
2. **Muting step 2b:** word-exact muting with the iOS speech model in `features/audiosync`, and muting even when subtitles are hidden.
3. **Dubtitles and Last used (iPhone Sift step 3):** ported from NuvioTV-Sift (`dubtitle/`, `core/sift/`).
4. **Deeper cleanup & optimization pass** across both `NuvioMobile-Sift` and `NuvioTV-Sift`.
5. **Optional:** mirror iPhone releases to NuvioTV-Sift's releases page. This needs a PAT secret from the owner.

## Paused
- **Apple TV (tvOS).** The owner has no Apple TV to test on.
