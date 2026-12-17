# Nuvio Sift for iPhone: handoff (read this first)

Context for any developer or AI agent picking up the iPhone side of Sift. Last updated 2026-12-17.

This repo is `ZEKEyo/NuvioMobile-Sift`, a fork of NuvioMedia/NuvioMobile. **Work on branch `cmp-rewrite`, the default; `main` is legacy.**

The main project, with its features, rules and priorities, lives in **`ZEKEyo/NuvioTV-Sift` (branch `dev`)**, the Android TV app and hub for every platform. Read that repo's `HANDOFF.md` too.

## What Sift is
An unofficial Nuvio fork with three flagship features:
1. **Profanity filter.** Censors subtitles and mutes profanity.
2. **Dubtitles.** Matches English subtitles to the English dub audio (plus built-in MKV scoring, AI Auto-Dubtitle, and shared Vercel cache).
3. **Scene skipping.** Planned.

All three are on Android TV (with Scene skipping planned). **The iPhone app has full feature parity with Android TV live in `ios-sift-15`** (profanity censoring, word-exact muting, dubtitles with corner meter + zero-overhead embedded MKV scoring + AI Auto-Dubtitle `.srt` export & shared Vercel cache, anime dub & quality ordering, Last used badge & memory, in-app diagnostics, Sift version stamp, and full Sift settings).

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

## Current state (2026-12-17)
- **Shipped in `ios-sift-22` (100% parity with TV `sift-25`):**
  - **Apple Intelligence On-Device 3B AI Dubtitle Proofreader (`FoundationModels` / `SystemLanguageModel(guardrails: .permissiveContentTransformations)`):** 100% free, zero-API-key, zero-download on-device LLM proofreader on iOS 26/27 (`AudioSyncNativeBridge.swift`, `SiftAiProofreader.kt`, `SiftPlaybackSettings.kt`). Weak-linked via `-weak_framework FoundationModels` so iOS 16–25 never crashes on launch; serialized IO worker with timeout task cancellation; word-level LCS alignment + phonetic/glossary verification + atomic session-epoch cue updates; live Apple Intelligence status refresh on resume/model-ready.
  - **Anime `"Sensei"` & frequency-ranked episode jargon engine + SRT polish (`SiftSentenceRefiner.kt`, `AutoDubtitle.kt`):** extracts frequency-ranked lowercase non-common episode jargon (`sensei`, `chunin`, `genin`, `jutsu`, `chakra`, etc.) from verified reference subtitles (including secondary tracks), repairs `"Sensei"` / `"Guy Sensei"` / `"Chunin exams"` / `"Genin"` / `"bushier eyebrows"` / `"good eye"` / `"super bowl haircut"`, fixes double trailing punctuation (`drops,.`, `Wait,.`, `turtle,…`), and collapses unpunctuated/clipped stutters (`rule rule`, `Kakai Kakashi`) while preserving natural repeats (`Now, now`, `There, there`, `Sasuke, Sasuke`) and plurals/possessives (`Hokage Hokages`, `Naruto Naruto's`).
- **`ios-sift-21` is the latest live release** (commit `b4d028ba`, run #21 attempt #11 `49785049721`), mirrored to `ZEKEyo/NuvioTV-Sift` Releases (`ios-sift-21` + `ios-latest`).
- **Shipped in `ios-sift-21` (100% parity with TV `sift-24`):**
  - **Common-word shield + Contextual "read-back" refiner (`SiftSentenceRefiner.kt`, `AutoDubtitle.kt`):** stops anime cast glossaries from overwriting ordinary English words (`got`≠`Gon`, `going`≠`Ging`, `amount`≠`Aunt`, `slowly`≠`Silva`, `matter`≠`Master`), fixes genuine misheard anime names (`kilo`→`Killua`, `netaro`→`Netero`), repairs clear grammar/homophone slips (`You're never get`→`You'll never get`, `We're only used`→`We've only used`, combat `fainting`→`feinting`), and strips stray mid-sentence caps.
  - **Verified-only reference SFX seeding (`SiftDubtitleCoordinator.kt`, `AutoDubtitle.kt`):** stops seeding `AutoDubtitle` SFX/signs from unscored addon subtitles (eliminates wrong-episode cues like `( Ikalgo stammering )`); only seeds from verified `>= 45%` matching subtitles for the playing episode.
  - **Fixed stuck `"Finding dubtitle…"` meter + spot pass retry (`SiftDubtitleCoordinator.kt`, `DubtitleMeter.kt`, `SiftAudioListener.kt`):** immediately hides the corner meter when AI Auto-Dubtitle activates, backfills duplicate subtitle scores so coverage completes cleanly (no `101/102` hang), adds 35 s hunt deadline + 25 s UI safety fade, and retries the 4-spot pass if a startup resume-seek interrupts it before any PCM arrives.
  - **Updated default settings:** Simultaneous chunk downloads ON (16 MB), Audio Sampling = High, Show hero section OFF, Plugins disabled by default, Buffer & Cache = 160 MB forward / 80 MB back / 80 s readahead.
- **`ios-sift-20` is the latest live release** (commit `59877801`, run #20 `49760794795`), mirrored to `ZEKEyo/NuvioTV-Sift` Releases (`ios-sift-20` + `ios-latest`). Verified on iPhone 17 Pro: Parakeet Pro ran at `6–7% RT` (15x real-time) with `95%` Word Accuracy against a 92% dubtitle match!
- **Shipped in `ios-sift-20` (100% parity with TV `sift-23`):**
  - **Parakeet TDT 0.6B v2 INT8 Pro speech model (631 MB, single unified model):** pinned commit `84b478d541cdbf0c296a7ab5f1e20a6f8f998114` (`nemo_transducer`), native punctuation & capitalization, 4-thread inference, quiet-speech gain normalization (`k2-fsa/sherpa-onnx#4024`). Completely replaces the 74 MB Zipformer Compact model when installed (Compact kept only as an optional lightweight fallback).
  - **Fixed `.srt` left-edge shrinking-cue bug + transparent AI Auto-Dubtitle background:** append-only `committedCues` / `committedUntilUs` in `AutoDubtitle.kt` eliminates overlapping shrinking cues as `posUs - 20 s` slides forward, and removes the black/grey bubble behind AI dubtitle text.
  - **Acoustic speaker-change splitting + hysteresis VAD + "listen-back" anti-hallucination filter (`SiftVoiceProfile.kt`, `SpeechSegmenter.kt`, `SiftAudioListener.kt`):** autocorrelation pitch/timbre fingerprinting splits Person A vs Person B into separate lines, hysteresis onset (`0.55`) + acoustic listen-back re-check + `<420 ms` grunt suppression eliminate `"A."`, `"Us."`, `"Me."`, `"fish"` hallucinations.
  - **Full English subtitle coverage confirmation + CPU focus mode (`SiftDubtitleCoordinator.kt`, `DubtitleStatus.kt`):** removes the 12-subtitle cap by sweeping ALL unique English subtitles in waves (Wave 1 top 12, then waves of 16), dedupes identical bodies, displays `"Checked all X/Y English subs (Z non-English/dups)"`, and immediately pauses external subtitle scoring when AI Auto-Dubtitle is selected so 100% CPU goes to AI Dubtitle.
  - **100% free AniList cast glossary + 90–100% dubtitle self-learner (`SiftShowKnowledge.kt`):** fetches character cast names per anime show (zero API keys) and learns recurring `(misheard -> trueWord)` corrections + Word Accuracy % benchmarks whenever a 90–100% dubtitle match is found.
  - **Organized Sift Storage & Cache manager (`SiftPlatform*.kt`, `SiftPlaybackSettings.kt`, `SiftDiagnostics.kt`):** shows exact disk usage for Parakeet Pro, Zipformer Compact, temp subtitles, anime cast/learned glossaries, and dubtitle/last-used history with granular Delete/Clear buttons + **"Clear all Sift cache (keeps speech model)"**.
- **`ios-sift-18` is the latest live release** (commit `dabe4978`, run #18 `49565520744`), automatically mirrored to `ZEKEyo/NuvioTV-Sift/releases` (`ios-sift-18` + rolling `ios-latest` SideStore tag).
- **Shipped in `ios-sift-18` (100% parity with `sift-22`):**
  - **Whole-line AI Auto-Dubtitle look-ahead (zero word-by-word pop-in):** 50 s look-ahead in `SiftAudioListener` (18 s first chunk, 30 s rolling chunks), full look-ahead feed to `AutoDubtitle.update(..., coveredUntilUs)` instead of `+3 s`, cached cue builder, completeness gate, and anti-mutation display lock.
  - **DubTitlerr-inspired AI Dubtitle accuracy & formatting:** dialogue-tuned Silero VAD (`SpeechSegmenter` 0.38 threshold, 192 ms pre-roll/tail, 448 ms hangover, 128 ms min speech), reference-to-dub offset estimation, 1-word & 2-word phonetic episode glossary, high-overlap reference snapping, internal commas, multi-speaker `- ` dashes, sound effects (`[sighs]`, `♪`) & ASS on-screen sign preservation, and hallucination/overlap-word filtering.
  - **100% decoupled Dubtitles from Profanity Filter + clear Settings UI:** `PlayerEngine.ios.kt` now feeds reference subtitles to `AutoDubtitle` even with Profanity Filter OFF (or `Disable profanity filter for anime` ON), and `SiftPlaybackSettings.kt` adds a **Dubtitle status & requirements** row making clear only the English speech model is needed.
  - **Cleanup & optimization pass:** O(1) heard-word pruning when profanity muting is off (`pruneHeardBefore`), skip burst/edge-snap work when profanity filter is off, leaner `DubtitleScorer` map (skipping stop words), retry-safe `SiftDubtitleCacheUploader`, and expanded `SiftDiagnostics`.
  - **Single-repo GitHub release mirroring ready:** `.github/workflows/sift-ios-build.yml` mirrors `ios-sift-N` + rolling `ios-latest` SideStore source to `ZEKEyo/NuvioTV-Sift` once `HUB_RELEASE_TOKEN` secret is added (never hijacking Android TV's `/releases/latest` for Obtainium).
- **`ios-sift-15` is the latest live release** (published 2026-12-11 10:48 UTC; run #15 `48763683458`, commit `8d1686db`).
  - SideStore source: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json
  - Direct latest IPA URL: https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/nuvio-sift.ipa
  - **Live Sift Addon & Dubtitle Hub (`https://sift-nuvio.vercel.app` v1.2.0):** deployed to production on Vercel with Vercel Blob store `sift-dubtitles` (`store_JBmLmc4xd8VEyLeT`), ARM v2 Kitsu→IMDb/TMDB mapping, CC/HI/Dubtitle ranking, optional SubDL & Wyzie API key support, raw dubtitle routes, and shared `POST/GET /dubtitle` AI Dubtitle Cache.
- **Shipped in `ios-sift-15` (Parts 2 & 3 — 100% parity with TV `sift-21`):**
  - **Zero-overhead Embedded MKV English subtitle scoring (`AudioSyncNativeBridge.swift`, `AudioSyncNative.kt`, `EmbeddedMkvSubtitleStore.kt`, `SiftDubtitleCoordinator.kt`, `PlayerEngine.ios.kt`, `PlayerRuntimeAutoSync.kt`):** captures English/untagged text subtitle packets (`ASS`/`SSA`/`SRT`/`WebVTT`) opportunistically during FFmpeg audio spot reads with zero extra bandwidth, scores built-in MKV tracks (`embedded:<sid>`) alongside addon subtitles, auto-switches to built-in `English [CC]`/`Dub` tracks at 80–100%, and seeds `AutoDubtitle` with character names & punctuation even with no external addons.
  - **AI Dubtitle `.srt` export & shared Vercel cache upload (`AutoDubtitle.kt`, `SiftDubtitleCacheUploader.kt`, `SiftPreferencesRepository.kt`, `SiftPlaybackSettings.kt`):** records formatted AI dubtitle cues into a full `.srt` transcript, automatically shares completed transcripts (`>= 25` cues) to `https://sift-nuvio.vercel.app/dubtitle` (controlled by **Settings → Nuvio Sift → Save & share AI dubtitles**, ON by default), and adds **Copy last AI dubtitle (.srt)** under Diagnostics.
- **Shipped in `ios-sift-14`:**
  - **AI Auto-generated dubtitle with look-ahead & original-subtitle alignment (`AutoDubtitle.kt`, `SiftDubtitleCoordinator.kt`, `SiftAudioListener.kt`, `PlayerEngine.ios.kt`, `PlayerScreenRuntimeUi.kt`):** real-time formatted 2-line captions transcribed 20–30 s ahead of playback; aligns character names/proper nouns and `?`/`!`/`...` punctuation from the original episode subtitle track; works even when "Disable profanity filter for anime" is ON; floats right below Built-in and Best Match Dubtitle.
  - **Dubtitle 100% stuck meter, 80–100% auto-switch, & stale cross-show fix (`DubtitleStatus.kt`, `DubtitleMeter.kt`, `SiftDubtitleCoordinator.kt`, `PlayerRuntimeAutoSync.kt`):** lowers `AUTO_SWITCH_PERCENT` to 80%, locks immediately at 92–100% (14+ words) or 80%+ (18+ words) even when multiple addons tie at 100%, auto-fades meter after 4 s, and reactively resets `SiftDubtitleCoordinator` on `contentKey` change so previous show scores (e.g. Naruto 17%) never carry over to another show (Hunter x Hunter).
  - **Subtitle sort order (`SubtitleModal.kt`):** Built-in tracks at top → Best match dubtitle → Auto-generated dubtitle (AI) → Sift subtitles (when profanity filter active) → Last used → Other dubtitles → Rest.
  - **Last Used source updates on switch (`SiftLastUsed.kt`, `StreamsScreen.kt`, `PlayerSourcesPanel.kt`, `PlayerScreenRuntimeSourceActions.kt`):** adds reactive `SiftLastUsed.revision` and calls `rememberSource` on every in-player source/episode switch so the `LAST USED` badge moves immediately when picking a different source.
  - **±10 s skip pause fix (`PlayerEngine.ios.kt`, `SiftAudioListener.kt`):** never pauses for short `±10 s` skips (or when audio is already covered), and on large seeks captures `wasPlaying` before pausing so playback always resumes cleanly.
  - **Non-Sift subtitle precision & 90 GB remux seeking (`SiftEngine.kt`, `SiftAudioListener.kt`, `AudioSyncNativeBridge.swift`):** raises skip cap `32 MB → 96 MB` for high-bitrate 90 GB files, starts continuous reading with a snappy 12 s first chunk, tightens fallback word-estimation windows (`900 ms` short-line / `320 ms` half-window) when listening with noisy-safe off, and logs exact FFmpeg errors when a spot yields 0 frames.
  - **Hide raw timestamp chapter titles (`PlayerTimeline.kt`):** suppresses Blu-ray remux timestamp-only chapter names like `01:19:49.868` in the player controls.
  - **Default testing settings (`SiftPreferencesRepository.kt`, `AudioSyncSettings.kt`):** defaults Remove Profanity, Mute Profanity, Listen to audio, Listen to everything, Head start, Disable profanity for anime, Find dubtitles, Anime-only dubtitles, Auto-switch (80%+), Prefer dub sources, Last used, and Sync subtitles to audio to ON; Noisy-scene whole-line OFF; Subtitles per addon = `All` (`0`).
  - **iOS main-thread UIKit guards (`MPVPlayerBridge.swift`):** guards `setPictureInPicturePlaceholderVisible` and `refreshImmersiveSystemUI` onto `DispatchQueue.main`.
- **Shipped in `ios-sift-12` (pushed as "ios-sift-11"):**
  - **Fixed iOS `"stream cannot seek"` + ISO-639 `"en"`/`"eng"` mismatch (`AudioSyncNativeBridge.swift`):** temporarily re-enables non-audio streams during `av_seek_frame` (fixes Matroska/MKV seek failure caused by `AVDISCARD_ALL`), adds multi-strategy seek fallback + HTTP reconnect flags + early-seek fast-skip up to 3 min + exact FFmpeg diagnostic reasons, and normalizes ISO-639-1/ISO-639-2 codes (`eng`→`en`, `jpn`→`ja`, etc.) so Dual Audio MKVs pick the English track instead of Japanese. Unlocks both Dubtitles AND word-exact muting on all non-Sift subtitle addons!
  - **Fixed profanity mute onset latency (`MPVPlayerBridge.swift`, `SiftEngine.kt`, `SiftPreferencesRepository.kt`):** compensates for `ao=audiounit` + `audio-buffer` + live `AVAudioSession.outputLatency` (adapts automatically to iPhone speakers & AirPods), raises default un-snapped lead pad to 120 ms (matching TV) and `EXACT_PAD_US` to 25 ms so the start of profanity doesn't slip through.
  - **Anime classifier + Anime-only Dubtitles + "Disable profanity filter for anime" (`SiftContentClassifier.kt`, `SiftDubtitleCoordinator.kt`, `PlayerEngine.ios.kt`, `PlayerRuntimeAutoSync.kt`):** skips dubtitle hunting and the corner `DubtitleMeter` on live-action movies (like *Wolf of Wall Street*), clears the meter cleanly if audio is unreadable (never stuck at 6%), and adds **"Disable profanity filter for anime"** (turns off profanity censoring/muting on anime while keeping AudioSync & Dubtitles running).
  - **Subtitle accuracy, sorting, cap, & badges (`SubtitleModal.kt`, `SubtitleSelectionModel.kt`, `SubtitleAudioModels.kt`):**
    - Defaults **"Show only preferred languages"** to **ON**.
    - Floats **Sift subtitles** to the top whenever profanity filtering is enabled.
    - Filters out presumed-incorrect episode/season subtitles (e.g. Naruto S08E200 on Ep 48) with a one-tap **"Show presumed incorrect (N)"** toggle in the subtitle rail, and excludes them from dubtitle candidate slots.
    - Adds **"Subtitles per addon"** cap (1/2/3/5/10/All, default 3) + **`"25/50"` (shown/total)** count badges.
    - Moves Dubtitle `%` match line prominently directly below the source chip so it's never cut off.
  - **Unified top-level `"Nuvio Sift"` Settings tab + `"swears"` → `"profanity"` (`SettingsModels.kt`, `SettingsRootPage.kt`, `SettingsScreen.kt`, `SiftPlaybackSettings.kt`, `SubtitleStylePanel.kt`):** moved all Sift settings into one top-level **Nuvio Sift** tab divided into 5 subcategories (Quick Setup, Profanity Filter, Dubtitles & Subtitles, Sources & Memory, Diagnostics) and replaced all user-facing `"swear"`/`"swears"` text with `"profanity"`.
  - **UX & polish:** added **ZEKEyo** creator credit in About, **Copy URL** button on every installed addon card and Fusion badge URL (plus `SelectionContainer`), rolling marquee (`basicMarquee`) on long settings/menu/subtitle titles, and expanded `SiftDiagnostics` (180 lines, anime/track/word counts).
  - **Network & Buffer parity on iOS & Android (`PlaybackBufferSettings.kt`, `IosParallelRangeProxy.swift`, `MPVPlayerBridge.swift`, `ParallelRangeDataSource.kt`):**
    - Unlocked **Settings → Playback → Buffer** on iOS with live libmpv controls (`cache`, `demuxer-max-bytes` 32–512 MB, `demuxer-max-back-bytes` 16–256 MB, `demuxer-readahead-secs` 10–300 s).
    - Added **Simultaneous chunk downloads** (2–12 connections, 512 KB–16 MB chunks) working on **BOTH iOS** (via token-authenticated local loopback HTTP Range proxy `IosParallelRangeProxy.swift` feeding libmpv, with automatic `206` probe and instant fallback for HLS/DASH/non-range streams) **AND Android Mobile** (via OkHttp `ParallelRangeDataSource.kt` in ExoPlayer).
  - **README & GitHub tidy-up (`README.md`, `assets/brand/nuvio-sift.png`, `.github/`, `CONTRIBUTING.md`):** replaced upstream `NuvioMedia` README, removed 11 unused upstream workflows and stale `store.json`/`store-beta.json`, and tailored issue/PR templates for Nuvio Mobile Sift.
- **Included in `ios-sift-6` and `ios-sift-7` (verified on iPhone 17 Pro):**
  - **Stream crash fix:** `StreamRegex` (`commonMain` / `androidMain` / `iosMain`) uses native `NSRegularExpression` (ICU) on iOS to prevent Kotlin/Native recursive regex stack overflows; `StreamBadgeMatcher` uses zero-regex whitespace normalization.
  - **Step 1 (profanity censoring):** `ProfanityMatcher`, `CleanCue`, `SiftSubtitleCensor`, `SiftPreferencesRepository` + `SiftPreferencesIos`/`Android`, pre-censored addon subtitles, and line-by-line censored built-in tracks (including ASS/SSA).
  - **Step 2a (whole-line swear muting):** `SiftMute.kt`, `Mute Swears (Nuvio Sift)` toggle, and separate `userMuted || siftMuted` muting in `MPVPlayerBridge.swift`.
  - **Bundle ID & CI caching:** target `PRODUCT_BUNDLE_IDENTIFIER` set to `com.nuvio.app.sift$(TEAM_ID)` and SwiftPM + native dep caching added to `.github/workflows/sift-ios-build.yml`.
- **Newly shipped in `ios-sift-9` (full TV parity):**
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

- **Newly shipped in `ios-sift-10` (fixes & polish on top of `ios-sift-9`):**
  - **Dubtitles overhaul (speed, accuracy & corner progress meter):**
    - Added on-screen corner `DubtitleMeter` overlay in `PlayerScreenRuntimeUi.kt` (`"Finding dubtitle… XX%"` progress bar -> result for 6 s -> fades out).
    - Added fast scattered 4-spot audio sampling across the episode (16%, 36%, 56%, 74%) in `SiftAudioListener.kt` so anime opening songs (0:00–1:30) no longer stall dubtitle detection.
    - Fixed untagged `"und"` / `"unknown"` audio tracks being rejected as non-English (`isEnglishOrUnknownAudio`).
    - Switched addon subtitle downloads in `SiftDubtitleCoordinator.kt` to parallel (up to 5 concurrent, 6 s per-request timeout) with progressive live `%` publishing as each subtitle finishes.
  - **Last Used badge + Anime Dub & Quality ordering:**
    - Fixed invisible `"LAST USED"` badge in `SiftStreamOrdering.kt` by setting `tagStyle = USENET_BADGE_STYLE_LABEL` (`"label"`) required by `StreamCard.kt`, and added `bingeGroup` matching (`+6`) in `LastUsedMatcher.kt` / `SiftLastUsed.kt`.
    - Filtered out non-English-only foreign dubs (Spanish/Latino, French/VF, German, Italian, Russian, Hindi, Portuguese, etc.) so they sink to the bottom instead of floating as English dubs.
    - Added `qualityScore` tie-breaker (4K/1080p/720p, Remux/BluRay/WEB-DL, HDR/DV, cached debrid) right below Last Used and English Dual Audio / Dub tiers.
  - **Word-exact muting precision & gap fixes:**
    - Reduced mpv `audio-buffer` to `0.05` (50 ms) in `MPVPlayerBridge.swift`, switched mute timer to 10 ms polling against mpv's `audio-pts` clock, and tightened default un-snapped lead padding from 120 ms to 85 ms.
    - Closed listener gaps by advancing `coveredUntilUs` only to actual decoded PCM timestamps (with 2 s window overlap), waiting for mpv file-open before opening FFmpeg spots, resetting listener on Dual Audio track switches, syncing `sub-delay` into `SiftEngine`, and resolving cues as soon as `c.startUs <= last`.
  - **In-app diagnostics & Sift version stamp:**
    - Added `SiftDiagnostics` ring buffer + **"Copy Sift diagnostics"** button in **Settings → Playback → Subtitles** so iPhone runtime logs can be copied in one tap.
    - Added `SIFT_BUILD` and `SIFT_COMMIT` to `AppVersionConfig` (stamped in `.github/workflows/sift-ios-build.yml` via `local.properties` + env vars), shown in **Settings → About** (matching Android TV: `Nuvio Sift fork of Nuvio ...` + `Sift version: build N · <sha>`) and stamped at the top of copied diagnostics.
  - **Verification:** All new & existing unit tests pass via `.\gradlew.bat :composeApp:testAndroidHostTest`, and `git diff composeApp/src/iosMain/ iosApp/` audited line-by-line with zero new C/Swift interop symbols.

## Next priorities, in order
1. **Test `ios-sift-15` on iPhone 17 Pro:** verify zero-overhead built-in MKV subtitle scoring & 80–100% auto-switch (with 4 s meter fade-out), AI Auto-Dubtitle live look-ahead & `.srt` export/shared Vercel cache upload, updated `sift-nuvio.vercel.app/configure` (optional free SubDL & Wyzie API keys), reactive `LAST USED` badge updates, `±10 s` skip behavior, hidden timestamp chapter titles, and default settings.
2. **Deeper cleanup & optimization pass** across both `NuvioMobile-Sift` and `NuvioTV-Sift`.
3. **Optional:** mirror iPhone releases to NuvioTV-Sift's releases page (needs a PAT secret from the owner).

## Paused
- **Apple TV (tvOS).** The owner has no Apple TV to test on.
