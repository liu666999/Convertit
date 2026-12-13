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

## Updated verification checkpoint (2026-12-12)
- Host full suite: 43/43 passed with OpenCORE AMR and corrected SILK NSQ array bounds (48935543656). Four SILK stringop-overread diagnostics eliminated. FFmpeg API migration verified in host and three-ABI builds (48935309427, 48935309522); remaining upstream PCM deprecation retained.
- Corrected SILK SDK pinned at 80756b1abeaa5e7db8c88db7a929ebc20f8143ca. Android validation of this pin and bit-exact before/after comparison remain pending.
- APK build remains manual until licensing and native integration gates are satisfied.

## New feature roadmap: audio concatenation and speech-to-text
### Audio concatenation (planned)
- [ ] Ordered multi-file import, reorder/remove, preview, optional silence between clips.
- [ ] Decode each input by content; normalize to user-selected sample rate and channel layout; stream PCM to a single output encoder. No byte concatenation of compressed containers.
- [ ] Reuse Float64 processing and existing output format controls; quantize/dither once at final output. Preserve RF64 support, cancellation, staged output and storage checks.
- [ ] Test mixed codecs/rates/channels, exact frame counts, clip order, cancellation, malformed input and output cleanup.
- [ ] JNI and Compose tool screen, localized labels and export.
### Offline speech-to-text (planned)
- [ ] Evaluate whisper.cpp as initial local backend; verify Android ABI support, license, model redistribution terms and 16 KB alignment before adoption.
- [ ] Optional model download/import with checksums, explicit storage and memory requirements; no audio upload or mandatory network at inference.
- [ ] Reuse audio decoder/resampler for 16 kHz mono PCM; bounded chunk processing, timestamped segments, progress and cancellation.
- [ ] Chinese/English and automatic language selection; editable transcript, TXT/SRT/VTT export. No promise of speaker diarization or perfect accuracy.
- [ ] Test synthetic/consented speech fixtures, silence, long recordings, multilingual input, model errors and device performance; arm64 first, other ABIs subject to verification.
- [ ] Keep ASR optional and isolated from existing conversion builds. Do not bundle model weights in baseline APK.

### Delivery order
Finish current regression/licensing gates; implement streaming concatenation core and tests; expose through JNI/UI; prototype optional ASR backend and model management; verify device behavior before release. Both new features are planned, not implemented.

## Feature integration checkpoint (2026-12-12)
Source implementation, not a release certification. Latest code integrates conversion and concatenation, metadata and artwork editing, offline Whisper/SenseVoice, persistent FIFO jobs, model downloads, optional Vulkan and experimental externally supplied QNN, and Material Expressive navigation. Legacy UI conversion now calls Rust; MobileFFmpeg dependency removed. ARM64 unified build is the delivery target; CPU/Vulkan variants remain manual. Android share import and external playback/share of results added. Old Android requires a selected SAF output folder in Compose. Remaining: compile and regression tests, model digest verification against upstream, device inference, English localization, licenses, legacy compatibility and QNN runtime. Do not distribute until verified.

## Unified verification gate
The unified workflow now runs once on changes to its own definition on the integration branch, or manually. Kotlin/Compose compilation and JVM tests run in parallel with the native ARM64 APK build. Push-triggered verification uses Vulkan; manual dispatch may disable it. Native dependency caching and final APK ELF/ZIP checks are enabled. No successful build or device test is implied by this configuration.

## Verification checkpoint: de89e25
Host audio, Android CI, Sherpa host, Whisper host, ARM64 ASR and native FFmpeg workflows passed. Unified native linking and staging verification passed; Android compile/JVM tests passed separately. APK assembly failed because Maven Central returned HTTP 429 for Gradle/Kotlin dependencies, not a diagnosed source error. Split unified verification into native artifact and APK jobs so a failed packaging job can be retried independently; save verified native dependency caches immediately; retry transient network errors only. Final APK and device tests remain pending.

## QNN baseline and isolated upgrade
Commit de48b2d: all 8 workflows passed; unified QNN APK artifact 16610728866 (run 48960625344). This is build validation, not device inference verification. New branch feature/qnn-2.52-upgrade uses the reference ORT 1.29.0 / QNN 2.52.0 pair and independent DSP/cache versions. Original integration branch unchanged. Preserve Whisper and SenseVoice and all existing audio functionality. Upgrade build and on-device tests pending.

## Device conversion permission fix (QNN 2.52 branch)
On-device MP3 conversion reported native EACCES (13). Source inspection identified hard-link based output publication as a likely Android SELinux incompatibility; exact failing syscall has not been observed. Replace Android hard links with exclusive reservation and same-filesystem rename in private staging, retaining no-overwrite behavior and cleanup. Add host regression test for reservation and failure cleanup, distinguish import/native/export error phases, show SAF display names. Build and phone retest pending. No broader storage permissions requested.

## 1.0.5 UI and hardware visibility
Whisper only implements CPU/Vulkan; SenseVoice uses CPU and experimental QNN. Previous backend picker filtered by engine and hid unavailable backends. Show all five hardware choices in a dedicated hardware card with SoC info, engine requirements, runtime detection status, explicit engine switching on a supported selection, and re-probe. Do not claim model execution from runtime flags. QNN initialization also performed at recognition job start. Restructure recognition, conversion/merge and task pages into Material-themed sections; remove fixed empty source area, use display names and full-width actions. Existing models, runtime pair and native paths retained. Build and device UI/runtime verification pending.

## 1.0.6 reference-layout implementation
Use the user's two earlier UI design screenshots as the actual layout basis: large outlined audio-import area with document/waveform icon, compact file rows and real playback/property/reorder/delete icons, full-width primary actions, two-column engine tiles, divider-separated parameter rows. Keep all advanced audio options and model operations. Hardware details open in a dedicated dialog with all five existing engine-aware options, rather than occupying the entire main screen. Keep Material 3 Expressive, dynamic colors and four bottom destinations (the original sketch predates task center). No model or runtime replacement. Compile and device layout verification pending.

## 1.0.7 Whisper-ONNX integration
Third engine uses pinned Sherpa offline Whisper API with encoder, decoder and tokens; original Whisper.cpp/SenseVoice remain. CPU and experimental strict QNN HTP/GPU provider paths share existing runtime. Explicit QNN from Whisper.cpp switches to Whisper-ONNX, not SenseVoice. ONNX models must match Sherpa export metadata; arbitrary Qualcomm AI Hub graphs or GGML files are not interchangeable. New models can be manually imported or downloaded using three verified file descriptors; no unverified preset hashes added. Host fixture tests added using upstream tiny.en INT8; chunk-level timestamps only. Strict QNN may reject dynamic shapes/operators in the encoder/decoder; actual QNN graph support and device inference not established. Build and phone tests pending.

## Feature-only phase (QNN upgrade branch)
User requested suspending build/test runs until features are complete. Exclude feature/qnn-2.52-upgrade from automatic push workflows; retain other branches and manual dispatch definitions. Add per-request QNN strategy (mixed default, strict optional), HTP precision policy (runtime default, FP16, disable FP16 relaxation for quantized graphs), GPU precision unchanged. Options propagate UI → SpeechRequest → JNI → Rust → C++ → ORT session options. Preserve explicit manual backend selection and model storage. Report elapsed time and processed-audio/end-to-end speed during recognition; provider name is session configuration, not measured device utilization. No model requantization. Context caching, actual per-provider profiling and verified device inference remain pending. Resume automatic build triggers when feature phase ends. No new compile/test runs initiated.

## Feature-only batch: performance and model handling
Add HTP default/balanced/burst/sustained high performance/power saver selection wired into QNN provider options. Local import optionally verifies trusted digest/size, otherwise computes and stores SHA-256 during copy; remote integrity requirements unchanged. Display model size/private directory and stream selected model backup ZIP to SAF, holding a model lease. Automatic ZIP restoration and configurable storage remain pending. Persist completion duration and audio real-time ratio in task history; these are end-to-end timings, not per-provider utilization. Graph context caching is deferred until separate encoder/decoder cache identity and metadata preservation are implemented. No new build or test initiated.

## Feature-only batch: model restore, storage migration and one-click ONNX download
Restore model-only ZIP with strict entry allowlist, bounded extraction, no overwrite, selected engine validation and checksum verification when present (legacy backups receive new SHA-256 fingerprints, not authenticity proof). Add internal/app-specific external model storage switch with copy/verify before preference commit, original directory removal only after success and lease protection. Neither app-specific location survives uninstall; use SAF ZIP export. Add pinned upstream Sherpa multilingual Tiny INT8 one-click preset at 65176e2deb88badc814a94058666cadccc29b61c, resolving official HF tree metadata at runtime, using LFS SHA-256 for model files and Git blob SHA-1 for non-LFS token files (SHA-256 recorded locally). No fake hashes. Custom HTTPS downloads still require SHA-256. Display last completed model download result. No compilation or test initiated. Cache work remains pending.

## Feature-only batch: model tiers, multilingual ASR and configurable segmentation
Add pinned upstream Whisper-ONNX Base, Small, Medium, Large-v3 INT8 plus Base/Small FP32 presets alongside Tiny. Full-size Medium/Large FP32 not offered; external-weight graphs not yet supported. The official upstream trees provide filenames/sizes, but device/provider compatibility and actual download remain untested. Extend language identifiers without changing existing ordinals, filter options to SenseVoice's supported languages and common Whisper languages. Add 5–30 second recognition windows and opt-in near-silence whole-window filter (-60 dBFS peak), retain absolute timing and progress. ONNX timestamps remain chunk-level, not word-level. No new builds or tests initiated. QNN graph context caching and provider profiling remain pending.

## Feature-only batch: persistent settings and batch recognition
Persist engine, acceleration, language, format, thread count, QNN policy and recognition options; remember selected models per engine. Add selection of up to 100 audio files and independent queued recognition jobs, with batch cancellation. No build or test initiated.

## Feature-only batch: public folder model import and subtitle export
SAF public-folder discovery/import of matching GGML or Sherpa model sets into managed storage; public files remain unchanged and native models are not directly mapped from content URIs. Add SRT/VTT conversion, text extraction, signed millisecond export offset (clips zero-crossing cues), and result copy. No invented timestamps for TXT, original history stays unchanged. Add subtitle unit tests without running them. QNN compiled context cache and cross-job native session reuse remain deferred pending ownership/metadata and eviction design. No new compilation/test triggered.

## Feature-only batch: native session reuse and bounded memory
Opt-in one-entry native recognizer cache, keyed by engine/language/threads/backend/policy and model/token/decoder file identity (device/inode/size/mtime/ctime), successful inference only. All production JNI recognition and release calls use a single scheduled worker; no unsafe Send implementation or cross-thread transfer. 30-second idle eviction, explicit release, and eviction before migration/deletion when safe. The caller retains its model lease until native work finishes even if interrupted. Persist the reuse switch, default off. Report actual cache hit and session initialization latency (includes JNI scheduling), not NPU utilization. Failed sessions are discarded. Compiled graph cache and provider profiling remain pending; no build or tests initiated.

## Feature-only batch: experimental QNN persistent graph context and execution profiling
Patch pinned Sherpa file constructors to generate embedded HTP EPContext ONNX files with distinct encoder/decoder/SenseVoice roles. Cache identity includes actual model/token hashes, device build, runtime version, app version and policy. Compare cached custom metadata and I/O names against original-session marker before use; incompatible artifacts fall back to original graph. Cache optional/default off, explicit clear, limited generation retention. Opt-in ORT JSON profiling with per-session files, explicit finalization and per-provider kernel-event count/time summaries (not NPU utilization percentages). Profiling disables memory session reuse; temporary traces removed after processing. No compilation or tests initiated. Exact ONNX timestamp support remains pending.

## Feature-only batch: native SenseVoice timestamps and explicit inference errors
Extend Sherpa C/Rust callback to carry token starts, optional durations, and full normalized text. SenseVoice uses validated model timestamps, splits on measured gaps/punctuation only when token text matches normalized result; preserves ITN text in a single cue otherwise. Unknown final token duration uses window end (not fabricated word-level accuracy). Invalid or absent timings fall back to window timestamps. Pinned Whisper greedy decoder explicitly inserts NoTimeStampsToken and returns no timestamps, so Whisper-ONNX remains window-level until a timestamp-aware decoder is available. QNN Sherpa patch propagates upstream swallowed ORT decode exceptions so the bridge reports failure rather than successful blank text. Add regression test source without running. Build/testing remains paused.

## Feature-only batch: experimental Whisper timestamp decoding and native error detail
Patch pinned Sherpa Whisper greedy decoder in QNN build with opt-in timestamp-token selection (20ms token grid, bounded monotonic pairs, control-token suppression, timestamp probability mass). Parse completed timestamp pairs into cue text/start/duration; incomplete or invalid timing preserves decoded text with window-level fallback. This is not word-level alignment, and decoding accuracy/provider compatibility remain unverified. Expose switch only when patched library capability is present, default off, persist preference, include it in native cache key. Limit Whisper-ONNX windows to 29 seconds to avoid upstream 2950-frame truncation. Preserve actual C++ exception details across C/Rust bridge; replace invalid Whisper language exit with exception in patched decoder. Add cue duration regression source. No compilation/test triggered.

## Static review batch 1 (builds remain paused)
Fixed model migration preference-write failure to preserve both copies and attempt preference rollback; fail on directory enumeration errors and reject missing/empty model files. Synchronize store reads against migration. Atomic cancellation/completion transition for transcript tasks, without rolling back already-published model/audio outputs. Protect QNN artifact lifecycle against manual clear during inference; stream ORT JSON traces and merge only complete traces; separate cache preparation from session initialization timing. Require successful DSP preparation for HTP, preserve explicit hardware selection if unavailable, distinguish model storage read failures, show batch history titles rather than UUIDs. Catch QNN bridge errors at the C ABI and explicitly include pinned Sherpa helper dependencies. Source review only: no compile/test run. Remaining checks include upstream model metadata and dynamic shape compatibility, context serialization/restore, profile accuracy, native fatal-exit containment, and device inference.

## Device report: SM8850 Vulkan hang/crash (older installed build)
User reported Vulkan GPU selected with Whisper.cpp causes hang and app exit. Root cause not established without device crash/logcat. Harden native Vulkan/Whisper C ABI with exception handling, detailed errors, Android logcat stage tracing, and owner-thread guard on borrowed callback state. Auto uses CPU for all engines pending device validation; explicit Vulkan remains selectable. Disable Vulkan session reuse until stable and persist unfinished-task marker across process death, requiring explicit retry if previous task did not return. This mitigates repeated crashes, not native aborts, driver hangs or OS OOM; separate process isolation remains pending. No compilation/test triggered.

## Device feedback: CPU recognition works, output uses Traditional Chinese
Add independent Chinese script setting (default Simplified when supported, Traditional or original), persist selection, normalize generated Chinese/Cantonese/Auto results after inference and before history storage, all three engines. Explicit other languages remain untouched; Auto may normalize Japanese Han, UI explains. Use Android 10+ system ICU Transliterator, available IDs probed, no added model/network dependency; older/missing ICU preserves original. Manual result conversion buttons update editable text without rerunning inference. Preserve subtitle timing lines, headers, and line endings. Add instrumentation test source. No compilation or device test initiated. Vulkan root cause still open.

## Device log triage: Vulkan (2026-12-13)
User-provided crash and main logs show three SIGABRT crashes in the installed older build (Dec 12 21:33:52; Dec 13 09:58:43 and 11:06:41). All show Rust foreign-exception cleanup/abort; the two latest ARM64 register dumps contain the little-endian ASCII bytes `ErrorDeviceLost\0` in x12/x13, strongly consistent with a Vulkan device-lost exception, although the original exception text and throwing API are not captured. The main-thread hang immediately preceding the latest crash is at HardwareRenderer.nSyncAndDrawFrame; MIUIScout records APP_SCOUT_HANG. No direct evidence establishes GPU memory exhaustion or a specific shader/driver defect. Existing 798aeee C++ exception guards address the observed foreign unwind mechanism; add full error log and distinguish device-lost diagnostic without reusing or silently switching a requested GPU session. CPU already works per user. Further root-cause verification requires rebuilding and actual GPU inference with the new logs. Do not claim device loss itself is fixed. No build/test initiated; no raw device logs committed.


## Feature batch: private speech inference process (2026-12-13)
Move all three speech engines and hardware probes to a non-exported same-UID bound :speech service. Messenger IPC carries small control/progress messages and shared private file paths; large transcripts return through a per-task temporary file rather than Binder. Keep imports, model leases, artifact lock, history, Chinese script normalization and durable Vulkan marker in the main process. Guard Application startup against secondary-process cache deletion. Probe and explicit session release now run remotely. Native process death reports a task error, retains the Vulkan unfinished marker, and allows explicit retry without silently changing the backend. Cancellation is cooperative, then requests termination of the private process after 10 seconds; no automatic timeout for long recognition. Native session reuse is best effort while the bound service process survives; no guarantee between bindings. UI or system-wide GPU driver hangs are not eliminated. Source-only change; no build or device test initiated.


## Vulkan compatibility and process recovery batch (2026-12-13)
Verified environment keys and device-description/heap API against pinned whisper.cpp a8d002cfd879315632a579e73f0148d06959de36. On SM8850 only, set conservative defaults before any speech JNI probe: disable cooperative matrix variants, integer dot-product and BF16 paths; use 256 MiB suballocation blocks. Keep FP16 enabled and existing explicit environment overrides. Other SoCs keep upstream defaults. This is an experimental compatibility profile, not a proven device-loss fix. Log device name and nominal local heap capacity (pinned API does not report live free memory), inference samples and thread count; preserve enumeration errors. Vulkan RUN errors request a fresh worker process, acknowledge error then retire worker, with delayed retirement if acknowledgement never arrives; no automatic CPU fallback or task retry. Add profile regression test source. Native abort during cleanup is still covered only by process death detection. System GPU hangs remain possible. No compilation or device test initiated.


## Manual Vulkan profiles and explicit GPU initialization (2026-12-13)
Expose persisted Auto, Standard and Compatible Vulkan profiles. Auto retains SM8850-specific conservative defaults; Standard keeps upstream environment defaults; Compatible opts in on any device. The bound worker stores its configured profile in process-static state, rejects mismatching requests before native work and retires itself; the client retries that handshake once, never retries inference failures. Profile switches re-probe capabilities. Release commands do not change the active profile. Pass profile with the recognition task and record it in unfinished Vulkan markers. Add pinned-source build transform rejecting silent CPU-only initialization when GPU was requested; apply to unified and Vulkan-specific builds, invalidate old Whisper build cache. This verifies GPU backend initialization, not per-operator execution; CPU assistance is still possible. Preserve Vulkan enumeration error detail by allowing the bridge to validate the device index. No compile or device test initiated.


## Speech progress watchdog and memory diagnostics (2026-12-13)
Add stage updates and a two-second worker heartbeat with process PSS (not GPU VRAM). Display current stage/no-progress duration in task status; persist Vulkan stage markers. Opt-in no-progress timeout (off by default; 2/5/10/20 minutes) measures only distinct stage transitions and increasing completed audio duration, not heartbeats. Cancellation is cooperative, then a separate scheduled monitor kills an unresponsive private worker after ten seconds once the service has accepted cancellation; client still waits for completion/death before releasing files. Slow legitimate inference can trigger timeout. Extend pinned Vulkan build transform to query VK_EXT_memory_budget on the actual selected physical device if exposed, log first local heap driver-estimated usage/budget before/after model initialization and at most every 30s after successful inference windows. No inference failure on absent extension or query exception; no post-error queries; not real-time continuous VRAM monitoring. Invalidate unified build cache. Add watchdog regression test source. Model reuse remains best effort across service lifetimes. No compilation or device test initiated.

Follow-up static review: late informational heartbeats do not kill a reused worker on reply failure; synchronize completion and cancellation-deadline termination, cancel the deadline on completion, and suppress stale progress/backend status during cancellation. No compile/test run.


## Reusable worker binding and backend dispatch diagnostics (2026-12-13)
Retain a passive bound-service connection after successful reusable CPU/QNN recognition, bounded to 30 seconds and generation-guarded against stale idle tasks. Release on failed/non-reusable operations, explicit release, or expiry. Keep no task callback, reply thread or audio workspace in the idle binding. Native cache reuse remains keyed by files/options and can be lost to process death. Enforce no Vulkan or profiling session reuse in Kotlin and Rust, release on failure, and flush final throttled audio progress. Patch pinned ggml scheduler to count accepted non-metadata graph-node submissions by CPU/GPU/other backend on the scheduler owner thread, without forcing synchronization. Reset before Whisper recognition and return aggregate counts to task diagnostics in Vulkan-enabled builds (including CPU selection for comparison). Counts include repeats, do not represent hardware kernel counts, time, utilization or proof that all submitted GPU work physically executed. No additional timing instrumentation or benchmarks yet. Bump unified Whisper prefix cache key. No compilation or device test initiated.


## Structured recognition performance and comparable history (2026-12-13)
Measure native model/session initialization (including metadata and cache lookup), decode+recognition and transcript rendering separately using Rust Instant; worker measures result-file write and elapsed time, and records sampled peak process PSS (not GPU memory). Transfer metrics as small IPC values, calculate recognition and end-to-end real-time ratios, and persist structured metrics alongside successful transcripts. Speech import hashes audio bytes during its existing copy, so history comparison matches exact source content, engine/model ID, model file size/mtime identity (not cryptographic model verification), main recognition settings, device fingerprint and app version. UI compares up to eight matching successful results with the same processed audio duration, preserving backend and actual session reuse labels. No automatic benchmark run or backend switch; users select another backend manually. Wall-clock metrics are not per-device kernel timings; sampled PSS may miss peaks, and new sessions do not imply cold OS caches. No compilation or device test initiated.


## Multi-backend benchmark suite and report export (2026-12-13)
Add one task for a sequential single-audio/single-engine benchmark, selecting 2–3 detected compatible backends and 1–5 repeats each. Rotate the order by round to reduce fixed order bias, hold a model lease for the entire suite, disable session reuse, graph caching, QNN profiling and silence filtering; keep other chosen recognition settings. New sessions are not guaranteed cold process/OS caches. Verify requested vs reported session backend and matching comparison key/audio duration; stop on input drift. Skip subsequent repeats of a failed backend, respect unfinished Vulkan marker, never automatically switch backend within a run. Preserve completed measurements on cancellation and discard benchmark transcripts. Persist bounded report JSON in task history, aggregate successful decode+recognition wall times (mean/median/min/max/population standard deviation), and export raw CSV/JSON through SAF. CSV quotes fields and guards leading formula characters. Add source-level statistics/order tests. No compilation or device test initiated. Actual hardware kernel timing and true process-cold benchmarking remain out of scope for this batch.


## Backend call timing and diagnostic retention (2026-12-13)
Extend the pinned GGML scheduler counters with monotonic elapsed time around successful graph backend calls; no extra synchronization or GPU fences. Aggregate CPU/GPU/other call durations in native diagnostics and persist in recognition history and benchmark CSV/JSON. These are host-observed backend call durations, which can include submission/waiting and may exclude asynchronous completion, not exclusive device/kernel time. The pinned upstream GPU timestamp profiler uses extra submissions, fence waits and query pool resets; do not enable it during Device Lost stabilization until supported queue timestamp bits, host query reset and driver behavior have been validated on-device. No additional performance parameter changes or builds initiated.


## Source audit batch 1 (2026-12-13)
Distinguish service disconnection from Binder death after connection; request cancellation on disconnection instead of immediately dropping task resources. Honor interrupted callers through cooperative cancellation; suppress stale reuse status. Separate hard cancellation scheduling from PSS sampling. Unexpected fatal worker exceptions terminate the private process rather than leave a live Binder with no result. Explicit RELEASE loads the native library and waits through interruption. Retire the dedicated process on service destruction to avoid lingering native caches and Vulkan globals after final unbind; normal reuse remains protected by the existing idle binding. Reconstruct all recognition options from IPC, protect Vulkan marker ownership and profile cleanup if marker creation fails, and reject zero-duration benchmark measurements. Use upstream Vulkan extension-name comparison idiom and invalidate cache. Static review only: no compile/device test, and Binder/service death ordering and actual resource release still require instrumentation. System-level GPU hangs may still affect both processes.

Audit follow-up: supersedes the unconditional idle-service process termination above. Preserve the existing 30-second native idle cleanup and explicitly retire only on active destruction, Vulkan failures or profile changes; normal unbind must not race a subsequent bind in a healthy process. Synchronize cancellation-deadline registration with completion and drain already queued terminal messages before classifying a dead Binder. No compile/test run.


## Source audit batch 2: packaging and build cache (2026-12-13)
Centralize ELF header and LOAD alignment validation; verify defined dynamic JNI exports, Vulkan linkage and DSP asset headers. Verify QNN prefixes on cache hits. Tie Whisper prefix cache to patch content and QNN prefix cache to validation scripts; make Cargo relink on native library changes. Add synthetic-header and dynamic-export parser tests. No runtime replacement, compilation or device verification initiated.


## Source audit batch 3: QNN runtime and cleanup (2026-12-13)
Contain Sherpa C++ destructor/stream/result cleanup exceptions before the Rust boundary; on uncertain native cleanup state explicitly abort the isolated worker rather than reuse it. The unpatched prebuilt CPU C bridge remains protected by process isolation, not C++ catch. Log ORT QNN provider absence and dlopen failures and DSP asset configuration. Graph cache key v2 incorporates app installation update time to avoid reuse across same-version APK updates; release retained native sessions before evicting graph directories. ORT profile summary distinguishes observed QNN/CPU events and incomplete/no evidence, and ordinary QNN results explicitly state that session selection does not establish hardware execution. Keep mixed/strict policies and model files unchanged. No compile or device test initiated.


## Source audit batch 4: settings, UI and task history (2026-12-13)
Persist requested recognition options independently of a transient hardware probe; retain timestamp preference even when unavailable. Gate inference on model list matching current engine and refresh revision, gate transcript actions on the loaded record, and serialize save actions with UI busy state. Store benchmark report payloads in existing atomic private task files rather than SharedPreferences; migrate old inline reports on restore and export by record ID. Catch task assertion failures without silently stopping the FIFO consumer. Include app update time in comparison keys to avoid cross-build comparisons under unchanged version names. Add manual build and SM8850 device validation checklist. This closes the planned source audit batches, not a guarantee of compile or runtime correctness. No compilation or device testing initiated.


## Build verification begins (2026-12-13)
Resume unified ARM64 push builds on feature/qnn-2.52-upgrade after the planned source audit. Enable Vulkan and QNN using the existing push defaults; retain other workflow branch exclusions. Run the synthetic ELF helper tests before native compilation. This commit requests a build, not proof that a runner has completed or that an APK exists. Device verification remains pending.


## Build retry 1 (2026-12-13)
Run 49067849323 passed Whisper Vulkan compilation, QNN AAR extraction and ELF checks, then failed in the SenseVoice source transform (one-space continuation indentation mismatch). Match exactly one pinned session initialization with whitespace-tolerant continuation indentation. Checked the remaining source anchors against the pinned Sherpa revision: the two Whisper constructor anchors occur twice by design, in the ordinary recognition and language-identification constructors respectively; the existing first-match transform targets ordinary recognition. No provider, model or runtime change. Push requests the unified build retry. APK and device verification pending.


## Build retry 2 (2026-12-13)
Run 49068247007 passed the source transforms and reached Sherpa C++ compilation at approximately 43%. Five errors in generated convertit-qnn-artifacts.h share one cause: SHERPA_ONNX_TO_ORT_PATH was undeclared because the generated helper was included before the upstream text-utils.h. Include text-utils.h explicitly in the helper, verified against the pinned Sherpa revision. No runtime, model, or inference-policy change. Push requests the next unified build; further compiler and device checks remain pending.


## Build retry 3 (2026-12-13)
Run 49068537041 failed before Sherpa compilation: Maven Central returned HTTP 429 for the ORT QNN AAR after six attempts. Prior two downloads produced identical SHA-256 values after upstream SHA-1 verification. Pin those exact AAR digests, verify downloads and cached bytes, use bounded retry and the alternative Maven Central hostname, and save the verified AAR cache separately before compiling Sherpa so source changes no longer force downloads. No runtime downgrade, unverified mirror, or model change. Further compile checks pending.


## SM8850 device feedback (2026-12-13)
Device screenshot confirms CPU inference and vk::Queue::submit ErrorDeviceLost in Whisper.cpp on the Auto profile, with a recoverable UI error rather than the previously observed process-wide native abort. User reports implicit switching back to Whisper.cpp when choosing Vulkan and missing native QNN HTP in Whisper.cpp. Decouple engine and backend choices: only current-engine supported backends can be selected, save per-engine backend choices, and explain unsupported combinations without implicit switching. Preserve the Vulkan recovery marker on explicit failed/reset responses, not only worker death. Add an opt-in FP32 diagnostic profile using the verified pinned GGML_VK_DISABLE_F16 setting; Auto and Compatible are unchanged. FP32 is a diagnostic experiment, not a proven fix and may use more memory. Native Whisper.cpp QNN HTP and ONNX Vulkan remain unsupported: they need real native execution backend integration, not a UI mapping or model substitution. Do not report them as implemented. Build and test on device before claiming success.


## Long audio recognition regression (2026-12-13)
User reports output stops at 30 seconds. Existing source loops through all PCM windows; prior screenshot shows 50.6s processed but does not establish which windows produced text. Root cause of this device result is not yet proven. Add bounded per-window outcome counters, empty time ranges, actual decoded duration, last subtitle end and a container-duration mismatch warning. Preserve nonblank backend output when unusable timestamps would otherwise discard it, using a single conservative window cue. Add synthetic 65s FFmpeg-to-recognizer-to-TXT/SRT tests for all three engine window policies plus timestamp fallback regression. No fake model text is exposed in production. Actual speech fixture/device verification remains required.


## Full audio and explicit recognition interval (2026-12-13)
Replace user-visible fixed-window selection with full audio by default and optional exact start/end seconds (millisecond resolution). Single-file interval retains original timestamps, progress measures selected duration; end beyond EOF clips to actual end, empty ranges fail. Whisper.cpp collects selected PCM and passes it to one native whisper_full call, retaining native context; explicit 30-minute mobile input safety limit errors without truncation or hidden fallback. ONNX engines retain internal bounded windows (Whisper-ONNX 29s, SenseVoice 30s), covering the entire selected range. Silence filtering disabled for UI full/interval jobs. JNI/IPC and comparison key include interval; tests cover 65s one-call and 35–62s selection. Native progress during full Whisper call still needs intermediate progress integration; opt-in watchdog may interrupt lengthy whole-audio inference. No claim of runtime success before build and device test.

Full-input follow-up: restore upstream no_context=true to reset prior-call prompt state (pinned whisper_full still accumulates prompt_past within a call); expose native percent progress via the existing owner-thread C++/Rust callback, converting to selected-duration milliseconds. Initial decode/mel preparation may still have no inference progress; default watchdog remains disabled. All changes require compile and device verification.
