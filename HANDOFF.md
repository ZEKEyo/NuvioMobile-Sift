# Nuvio Sift for iPhone: handoff (read this first)

Context for any developer or AI agent picking up the iPhone side of Sift. Last updated 2026-12-10.

This repo is `ZEKEyo/NuvioMobile-Sift`, a fork of NuvioMedia/NuvioMobile. **Work on branch `cmp-rewrite`, the default; `main` is legacy.**

The main project, with its features, rules and priorities, lives in **`ZEKEyo/NuvioTV-Sift` (branch `dev`)**, the Android TV app and hub for every platform. Read that repo's `HANDOFF.md` too.

## What Sift is
An unofficial Nuvio fork with three flagship features:
1. **Profanity filter.** Censors subtitles and mutes swears.
2. **Dubtitles.** Matches English subtitles to the English dub audio.
3. **Scene skipping.** Planned.

All three are on Android TV (with Scene skipping planned). **The iPhone app now has full feature parity with Android TV batched locally for `ios-sift-8`** (profanity censoring, word-exact muting, dubtitles, anime dub source ordering, Last used memory, and full Sift settings).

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

## Current state (2026-12-10)
- **`ios-sift-7` is the latest release** (built & verified on iPhone 17 Pro in LiveContainer: playback, profanity censoring, and whole-line swear muting all work cleanly).
  - SideStore source: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json
  - Direct latest IPA URL: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/nuvio-sift.ipa
- **Included in `ios-sift-6` and `ios-sift-7`:**
  - **Stream crash fix:** `StreamRegex` (`commonMain` / `androidMain` / `iosMain`) uses native `NSRegularExpression` (ICU) on iOS to prevent Kotlin/Native recursive regex stack overflows; `StreamBadgeMatcher` uses zero-regex whitespace normalization.
  - **Step 1 (profanity censoring):** `ProfanityMatcher`, `CleanCue`, `SiftSubtitleCensor`, `SiftPreferencesRepository` + `SiftPreferencesIos`/`Android`, pre-censored addon subtitles, and line-by-line censored built-in tracks (including ASS/SSA).
  - **Step 2a (whole-line swear muting):** `SiftMute.kt`, `Mute Swears (Nuvio Sift)` toggle, and separate `userMuted || siftMuted` muting in `MPVPlayerBridge.swift`.
  - **Bundle ID & CI caching:** target `PRODUCT_BUNDLE_IDENTIFIER` set to `com.nuvio.app.sift$(TEAM_ID)` and SwiftPM + native dep caching added to `.github/workflows/sift-ios-build.yml`.
- **Batched locally, NOT pushed yet (ready for `ios-sift-8` when the owner says "push"):**
  - **Step 2b (word-exact swear muting & precision iOS muter):**
    - Ported `SiftEngine`, `MuteSchedule` (lock-free binary search), `WordLocator`, `HeardWord`, `SpeechBursts`, `EdgeSnapper`, `SiftWordTiming`, and `SiftAudioListener` into pure KMP `commonMain/features/sift/`.
    - Reuses Nuvio's existing iOS FFmpeg spot decoder (`AudioSyncNativeBridge.swift`), Silero VAD (`SileroVadBundle`), and shared on-device sherpa-onnx speech model (`IosSharedRecognizer` / `IosAsrModel`). Supports guided mode (only decodes coalesced windows around upcoming swears), listen-to-everything mode (works with subtitles off), noisy-scene whole-line safety, and optional Head Start pause on seek.
    - Added high-precision 15 ms `DispatchSourceTimer` mute schedule polling inside `MPVPlayerBridge.swift` (`setSiftMuteSchedule(rangesMs:)`) combining `userMuted || siftMuted || siftScheduleMuted`.
  - **Step 3a (Dubtitles):**
    - Ported `DubtitleScorer`, `DubtitleStatus`, `DubtitleMemory`, and `SiftDubtitleCoordinator` into `commonMain/features/sift/dubtitle/`.
    - Shares speech recognition with `SiftAudioListener`, scores English addon subtitles via offset voting, displays `"Dubtitle XX%"` / `"Match XX%"` badges and a live progress line in `SubtitleModal`, remembers scores per episode, and auto-switches at 85%+ match (with timing offset applied + toast).
  - **Step 3b (Last Used & Anime Dub Source Ordering):**
    - Ported `LastUsedMatcher`, `SourceEpisodeMatcher`, `SiftLastUsed`, and `SiftStreamOrdering` (all linear zero-regex scanners, safe on iOS worker threads).
    - `StreamsScreen` floats `"Last used"` releases first with a `"Last used"` badge and sorts anime Dual Audio / Dub / captioned web-rip sources first within each addon (never floating wrong episodes or sequels like Shippuden).
    - `SubtitleModal` remembers picked addon subtitles per show and floats `"Last used"` first.
  - **Full Sift Settings UI:**
    - `SiftPlaybackSettings.kt` now includes **"Use recommended settings (Nuvio Sift)"**, direct **English speech model** Download/Delete row, and all toggles matching `NuvioTV-Sift` (`Remove Profanity`, `Mute Swears`, `Listen to the audio`, `Listen to everything`, `Play it safe in noisy scenes`, `Give Sift a head start`, `Find dubtitles`, `Auto-switch to best dubtitle`, `Prefer English dub sources for anime`, `Remember last used source and subtitle`).
    - `SubtitleStylePanel.kt` includes in-player quick toggles for Remove Profanity, Mute Swears, and Listen to the audio.
  - **Verification:** `SiftEngineTest`, `DubtitleScorerTest`, `LastUsedAndEpisodeMatcherTest`, `SiftMuteTest`, `ProfanityMatcherTest`, and `StreamBadge*` all compiled and passed locally via `.\gradlew.bat :composeApp:testAndroidHostTest`. All modified `iosMain` and Swift files audited line-by-line (iOS Kotlin/Native compilation runs on GitHub Actions `xcode-27`).

## Next priorities, in order
1. **Push batched parity work** when the owner says `"push"` -> builds `ios-sift-8`.
2. **Test `ios-sift-8` on iPhone:** download the English speech model in Settings → Playback → Subtitles, tap **Use recommended settings (Nuvio Sift)**, and test word-exact muting, dubtitles, anime dub ordering, and Last used.
3. **Deeper cleanup & optimization pass** across both `NuvioMobile-Sift` and `NuvioTV-Sift`.
4. **Optional:** mirror iPhone releases to NuvioTV-Sift's releases page (needs a PAT secret from the owner).

## Paused
- **Apple TV (tvOS).** The owner has no Apple TV to test on.
