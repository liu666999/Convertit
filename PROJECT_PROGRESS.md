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


## Implementation checkpoint (2026-12-12)
Status labels: implemented = source committed, not necessarily tested; verified = observed successful applicable test.
- Implemented: content-based SILK/AMR detection, SILK SDK streaming WAV decode, FFmpeg probe/decode, Float64 PCM, LAME MP3 CBR/VBR/ABR, WAV six depths and RF64, FLAC capability checks, AAC/M4A and Ogg/Opus encoding.
- Implemented: sample-rate and channel-layout options, resampling quality, TPDF/automatic dither, WAV size estimation and storage checks.
- Implemented: metadata/cover reading and format-specific writing, metadata policies, unified conversion engine, progress/cancellation, task manager, batch queue, retry and staged unique output.
- Implemented but not connected to UI: Kotlin URI import/export, session cache and SQLite conversion history.
- Tests committed: WAV six-depth, FLAC integer-depth, MP3 rate-mode, AAC/M4A and Ogg/Opus roundtrips. Results pending; Ogg/Opus tests currently permit explicit unsupported capability.
- Previously verified: host SILK tests and three-ABI native build before Xiph integration (run 48930289130). This does not establish full runtime coverage or 16 KB compatibility.
- Latest dependency integration: libogg 1.3.5, libvorbis 1.3.7, libopus 1.5.2, explicit encoder selection. Build/test pending.
- Current CI: Android host SILK checks passed (48931495145); full host tests (48931495092) and native build (48931495132) in progress at checkpoint.
- APK build remains manual by agreement. Legacy MobileFFmpeg dependency replacement in application layer remains incomplete.
- Next gate: allow current CI to finish, inspect logs and fix failures; require Ogg/Opus encoding, add actual SILK/AMR fixtures and metadata tests, expose unified engine through JNI, migrate existing app callers, then Compose/M3 Expressive and APK/device validation.
- Outstanding: enforce dependency checksum verification, ELF 16 KB alignment checks, licensing review, original feature parity and real-device tests. No release readiness claim.
