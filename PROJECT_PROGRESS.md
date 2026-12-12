# ConvertIt integration roadmap / 项目进度

## Scope
Preserve existing functionality and upstream attribution. Kotlin + Jetpack Compose / Material 3 Expressive -> JNI-rs -> Rust Audio Core -> SILK V3 SDK or FFmpeg -> PCM processing -> FFmpeg + LAME. Use cargo-ndk, cc-rs and bindgen as appropriate; Kotlin Coroutines and AndroidX Media3. Offline, no ads.

## Baseline audit
- [x] Confirm main repository and SILK fork (liu666999/silk-v3-decoder).
- [x] Read app/build.gradle.kts and gradle/libs.versions.toml.
- Existing fork uses XML/ViewBinding, minSdk 21, compile/target SDK 34, AGP 8.5.2, Kotlin 2.0.21, mobile-ffmpeg-full-gpl 4.4.LTS.
- Compose migration is required; preserve existing screens and behavior during migration.
- Legacy FFmpeg dependency must be audited/replaced with maintained reproducible native build for 16 KB alignment. Audit GPL and SILK SDK terms before distribution.
- No build or device tests have been performed.

## V1.0 acceptance checklist
All items pending verification; existing functionality is not counted as verified.
### Core
- [ ] 01 Content-based codec detection, independent of extension.
- [ ] 02 WeChat SILK V3 decoding.
- [ ] 03 QQ SILK V3 decoding.
- [ ] 04 Standard AMR-NB and AMR-WB decoding.
- [ ] 05 MP3, WAV, FLAC, AAC, OGG conversion; preserve existing formats.
- [ ] 06 Batch conversion.
- [ ] 07 Sample rate, bitrate and channel controls.
### UI
- [ ] 08 Material 3 Expressive.
- [ ] 09 Dynamic color and dark mode.
- [ ] 10 Simplified Chinese and English.
- [ ] 11 Audio preview.
- [ ] 12 Progress and cancellation.
- [ ] 13 System file picker.
- [ ] 14 Android share import.
- [ ] 15 Conversion history.
### Engineering
- [ ] 16 Rust + JNI native core.
- [ ] 17 GitHub Actions APK build.
- [ ] 18 arm64-v8a, armeabi-v7a, x86_64.
- [ ] 19 16 KB page compatibility (all native libraries and APK packaging).
- [ ] 20 Fully offline, ad-free.
- [ ] 21 Open-source license and third-party notices.

## Implementation order
1. Audit source and establish reproducible baseline build.
2. Implement codec detection and SILK decoder integration, with synthetic or consented test fixtures.
3. Integrate FFmpeg/LAME, PCM processing and conversion pipeline; test malformed inputs and cancellation.
4. Migrate UI incrementally to Compose and Material 3 Expressive.
5. Complete localization, preview, sharing, history and batch features.
6. CI, ABI and page alignment checks, regression tests and real-device verification.

## Known blockers
Legacy FFmpeg dependency availability, native licensing, supported SDK/toolchain versions and actual WeChat/QQ test fixtures remain unverified. Do not publish or mark features complete until applicable checks pass.
