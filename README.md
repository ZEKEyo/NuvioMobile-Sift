<div align="center">

  <img src="assets/brand/nuvio-sift.png" alt="Nuvio Sift" width="480" />

  <p>
    <a href="https://nuvio.tv">Nuvio Mobile</a> with a built-in family profanity filter, Dubtitles, and parallel streaming — by <strong>ZEKEyo</strong>.
    <br />
    Censors profanity in any subtitle and mutes only the profanity word in the audio on-device,
    <br />
    and automatically finds the English subtitle that matches what an anime dub actually says.
  </p>

  **[Install on iPhone](#install-on-iphone-sidestore--livecontainer) · [Flagship Features](#flagship-features) · [Nuvio Sift Settings](#nuvio-sift-settings) · [Buffer & Network](#buffer--network)**

  [Latest IPA Release](https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest) · [Android TV Hub (`NuvioTV-Sift`)](https://github.com/ZEKEyo/NuvioTV-Sift) · [Sift Website](https://sift-nuvio.vercel.app) · [Sift Subtitles Addon](https://sift-nuvio.vercel.app/configure) · [Original Nuvio](https://nuvio.tv)

</div>

> **Unofficial community fork by ZEKEyo.** Nuvio Sift is not made or supported by the official Nuvio team. Please report Nuvio Sift issues [here](https://github.com/ZEKEyo/NuvioMobile-Sift/issues), not to upstream Nuvio.

## Get Nuvio Sift

| Platform | Status | Download | Updates | Repo |
|---|---|---|---|---|
| **iPhone / iPad** | Available (full parity with TV) | [`nuvio-sift.ipa`](https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/nuvio-sift.ipa) | SideStore / AltStore source: `https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json` | This repository (`cmp-rewrite`) |
| **Android TV / Google TV** | Available | [`nuvio-sift.apk`](https://github.com/ZEKEyo/NuvioTV-Sift/releases/latest) | Obtainium (`https://github.com/ZEKEyo/NuvioTV-Sift`) | [NuvioTV-Sift](https://github.com/ZEKEyo/NuvioTV-Sift) |
| **Any Nuvio or Stremio app** | Available | [Sift subtitles addon](https://sift-nuvio.vercel.app/configure) | Automatic | [`NuvioTV-Sift/sift-addon`](https://github.com/ZEKEyo/NuvioTV-Sift/tree/dev/sift-addon) |
| **Apple TV** | Planned | — | — | — |

## Install on iPhone (SideStore / LiveContainer)

Nuvio Sift uses its own bundle ID (`com.nuvio.app.sift`) so it installs cleanly alongside official Nuvio and Nuvio Enhanced.

### Option 1: SideStore / AltStore Source (Recommended — Easy Updates)
1. Open **SideStore** (or **AltStore**) → **Sources** → **`+`**.
2. Add this source URL:
   ```text
   https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/sidestore.json
   ```
3. Install **Nuvio Sift** from the source (or import it into **LiveContainer**).

### Option 2: Direct IPA URL (LiveContainer / Sideloadly)
Use the permanent latest IPA link:
```text
https://github.com/ZEKEyo/NuvioMobile-Sift/releases/latest/download/nuvio-sift.ipa
```

### First-Time Setup
1. Sign in with your normal **Nuvio** account (syncs your addons, profile pictures, library, and watch progress).
2. Open **Settings → Nuvio Sift**:
   - Tap **Use recommended settings**.
   - Tap **English speech model → Download** (~74 MB, one-time download, runs 100% on-device).
3. Optional: add the [Sift subtitles addon](https://sift-nuvio.vercel.app/configure) under **Settings → Addons**.

## Flagship Features

### 1. Profanity Filter
- **Works with any subtitle:** censors profanity as `****` in built-in tracks (including ASS/SSA), third-party subtitle addons, and the Sift addon.
- **Word-exact audio muting:** listens ahead on-device with Silero VAD + sherpa-onnx speech recognition and silences only the profanity word (with live CoreAudio/Bluetooth output-latency compensation on iOS so the start of a word doesn't slip through).
- **Noisy-scene fallback:** when music or crowds mask a word's exact edges, mutes the short line safely so nothing leaks.
- **Listen to everything (optional):** catches profanity omitted from subtitles and works even with subtitles turned off.
- **Disable profanity filter for anime (optional):** automatically turns off profanity censoring and muting while watching anime while keeping AudioSync and Dubtitles active.
- **100% private:** speech recognition runs locally on your device. No audio ever leaves your phone.

### 2. Dubtitles
- **Automatic anime detection:** runs only on anime / dubbed releases (never gets stuck on live-action movies).
- **Live `%` match scoring:** samples scattered dialogue spots across the episode (skipping opening songs) and scores English subtitles in parallel, showing `★ Dubtitle: 92% · best match` right at the top of each subtitle row.
- **Auto-switch & sync:** automatically switches to an 85%+ match and aligns its timing, remembering scores per episode.
- **Anime dub source ordering & Last Used memory:** floats your **LAST USED** release (matching addon, release group, quality, and binge group) and English **Dual Audio / Dub** sources to the top, sinks non-English-only foreign dubs, and sorts high-quality releases underneath.

### 3. Subtitle & UX Polish
- **Sift subtitles sort to the top** whenever profanity filtering is active.
- **Wrong-episode filtering:** hides presumed-incorrect episode/season subtitles (e.g. Season 8 Ep 200 on Ep 48) with a one-tap **Show presumed incorrect (N)** toggle right in the subtitle rail.
- **Preferred languages on by default** + **Subtitles per addon cap** with `shown/total` (`25/50`) badges.
- **Copy URL buttons** on every installed addon and Fusion badge URL, plus rolling marquee text so long menu/option labels are never permanently clipped.
- **In-app diagnostics:** tap **Settings → Nuvio Sift → Copy Sift diagnostics** to copy recent audio tracks, anime detection, dubtitle scores, and mute timings for quick troubleshooting.

### 4. Scene Skipping *(Planned)*
Skip or black out nudity and sex scenes using community skip files and subtitle/visual cues.

## Nuvio Sift Settings

All Sift controls live in one unified **Settings → Nuvio Sift** tab divided into 5 sections:

| Section | Settings |
|---|---|
| **Quick Setup** | Use recommended settings, English speech model Download / Delete |
| **Profanity Filter** | Remove Profanity, Mute Profanity, Listen to the audio, Listen to everything, Play it safe in noisy scenes, Give Sift a head start, Disable profanity filter for anime |
| **Dubtitles & Subtitles** | Find dubtitles, Only match dubtitles on anime, Auto-switch to best dubtitle, Subtitles per addon (`1–10` or `All`), Show presumed incorrect subtitles |
| **Sources & Memory** | Prefer English dub sources for anime, Remember last used source and subtitle |
| **Diagnostics** | Copy Sift diagnostics |

## Buffer & Network

Available under **Settings → Playback → Buffer** on both **iOS** and **Android**:

- **iOS (libmpv):** configure `cache`, max forward cache (`demuxer-max-bytes`, 32–512 MB), max back cache (`demuxer-max-back-bytes`, 16–256 MB), and readahead duration (`demuxer-readahead-secs`, 10–300 s).
- **Simultaneous chunk downloads (iOS & Android):** downloads upcoming byte ranges in parallel across **2–12 connections** (`512 KB – 16 MB` chunks) — via a token-authenticated local loopback HTTP Range proxy feeding libmpv on iOS, and via OkHttp `ParallelRangeDataSource` in ExoPlayer on Android. Automatically falls back for HLS/DASH or servers without byte-range support.

## Building From Source

The app uses **Kotlin Multiplatform** + **Compose Multiplatform** (`composeApp/` shared code, `iosApp/` Xcode project).

- **GitHub Actions (recommended):** pushes to `cmp-rewrite` automatically build an unsigned `nuvio-sift.ipa` and update `sidestore.json` via [`.github/workflows/sift-ios-build.yml`](./.github/workflows/sift-ios-build.yml) (add `[skip ci]` to docs-only commits).
- **Local unit tests (Windows/macOS/Linux):**
  ```bash
  ./gradlew :composeApp:testAndroidHostTest
  ```

## License

[GNU General Public License v3.0](./LICENSE)
