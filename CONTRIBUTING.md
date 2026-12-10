# Contributing to Nuvio Mobile Sift

Thanks for your interest in contributing to **Nuvio Mobile Sift**!

## Scope

This repository is the mobile (iPhone, iPad, and Android) fork of [NuvioMobile](https://github.com/NuvioMedia/NuvioMobile) maintained by **ZEKEyo** with the **Nuvio Sift** feature set:

- Subtitle profanity filtering and word-exact on-device audio muting
- Automatic anime dubtitle matching and subtitle auto-sync
- Parallel HTTP Range chunk downloads and libmpv/ExoPlayer buffer controls
- Last-used source memory, dual-audio floating, and Fusion badge helpers
- Full feature parity with [NuvioTV-Sift](https://github.com/ZEKEyo/NuvioTV-Sift)

For general bugs unrelated to Nuvio Sift features, consider checking upstream [NuvioMedia/NuvioMobile](https://github.com/NuvioMedia/NuvioMobile) as well.

## Development Workflow

1. Fork and branch from `cmp-rewrite`.
2. Keep changes focused and run unit tests before opening a PR:
   ```bash
   ./gradlew :composeApp:testAndroidHostTest
   ```
3. Use formal **profanity** terminology in all user-facing strings (avoid informal synonyms).
4. If your change touches Sift features or settings, note whether a matching update is needed in [NuvioTV-Sift](https://github.com/ZEKEyo/NuvioTV-Sift).
5. Use `[skip ci]` in commit messages for documentation-only changes so GitHub Actions does not run a full macOS iOS build unnecessarily.
