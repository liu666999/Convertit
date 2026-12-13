# Experimental QNN 2.52 / Vulkan validation gates

Status: **entering build verification**. Do not infer that Device Lost or hardware execution is fixed.

## Build gate
- Unified ARM64 application now runs on qualifying pushes to feature/qnn-2.52-upgrade (Vulkan and QNN enabled), or via manual dispatch. Other experimental-branch push workflows remain suppressed.
- Confirm pinned Whisper patch applies, patched Sherpa links, Kotlin and Rust signatures match, unit tests pass, and APK is produced.
- Confirm final APK ARM64 libraries, 16 KiB LOAD alignment, zipalign, defined JNI exports, runtime dependencies and Hexagon assets.
- If compilation fails, retain exact first error and run ID; make a targeted fix before rerunning.

## Device gate (SM8850 / Xiaomi 17 Pro Max)
1. Install the new APK. Confirm model store, settings and existing transcript/report history remain usable.
2. Test CPU first on a known short speech fixture for each installed engine; check TXT, SRT, VTT and Chinese script.
3. Check hardware detection. QNN registration/dlopen success does not establish inference compatibility.
4. Test Whisper Vulkan Auto/Compatible and Standard separately, using the same model and audio; collect logcat tags ConvertItWhisper and ConvertItSpeech. Compare actual returned errors and GGML dispatch counts. Stop on Device Lost; do not automatically repeat.
5. Confirm native worker failure does not terminate the UI, the unfinished Vulkan marker survives abnormal death, and explicit retry works. Test cancellation and opt-in watchdog with a controlled slow workload.
6. For SenseVoice and Whisper-ONNX, test QNN GPU and HTP separately using compatible models; mixed and strict policies must be distinguished. Enable ORT profiling in a separate run to observe QNN/CPU execution events. No claim of exclusive accelerator time.
7. Test repeated CPU/QNN jobs with session reuse on/off, manual release, cache clear, model migration and app restart. Verify Vulkan does not reuse sessions.
8. Run the same-engine benchmark after basic stability is established. Compare new-session results, export CSV/JSON, verify history restore and partial cancellation results.

## Evidence
Record APK version/commit, OS build and SoC, engine/model, requested and reported backend, profile, audio duration, outcome, timings, PSS, relevant error and logs. No simulated performance numbers. A system GPU hang may still block the UI despite worker isolation; report that separately.
