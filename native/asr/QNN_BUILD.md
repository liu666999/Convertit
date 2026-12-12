# Experimental QNN build (ARM64)

The ordinary unified workflow still builds CPU Sherpa and optional Whisper Vulkan. QNN is opt-in and requires an externally supplied compatible QNN-enabled ONNX Runtime, matching headers and Qualcomm libraries for the target device. No proprietary binaries are included.

1. Check out Sherpa at the revision enforced by prepare-qnn-sherpa.py.
2. Set QNN_BACKENDS to "htp", "gpu", or "htp gpu"; run build-qnn-android.sh with source, matching ORT headers, runtime library directory, NDK and output prefix.
3. Set SHERPA_PREFIX to this output, FFMPEG_PREFIX, SILK_SDK_DIR and WHISPER_PREFIX to their existing ARM64 prefixes.
4. From native/audio-core, build with cargo ndk -t arm64-v8a --platform 24 build --release --features silk,ffmpeg,whisper-vulkan,sherpa-qnn (or whisper instead of whisper-vulkan).
5. Stage the resulting core and matching Sherpa/ORT/QNN ARM64 shared libraries in app/src/main/jniLibs/arm64-v8a; preserve all runtime dependencies and verify package alignment. Hexagon DSP skeletons are not ARM64 libraries and require separate device-specific runtime configuration. Do not place them in the ARM64 library directory.
6. Build with ./gradlew :app:assembleDebug -PconvertitUnifiedArm64=true -PconvertitVulkan=true.

QNN detection checks ORT provider registration and dynamic library loading, not actual execution of every model operator. The SenseVoice INT8 preset is a CPU model, not a guarantee of QNN compatibility; HTP in particular may require a target-specific quantized graph with supported operators and static dimensions. Explicit QNN selection disables ORT CPU fallback. Auto remains CPU for Sherpa until model-specific validation is available. A QNN runtime can still fail or abort in upstream native code. Validate on the actual device before distribution. Never mix a patched QNN adapter with unpatched Sherpa libraries.

## Automated experimental APK
The unified workflow now accepts qnn=true (default on integration pushes). It obtains Microsoft onnxruntime-android-qnn 1.23.2 and the exact POM dependency Qualcomm qnn-runtime 2.37.1 from Maven Central. Both HTP and GPU libraries are required, with DSP skeletons separated from Android ELF libraries. It rebuilds the pinned Sherpa adapter against that ORT; ordinary qnn=false uses the prior prebuilt CPU Sherpa. This is a build experiment, not validated on Snapdragon 8 Elite Gen 5. Public artifact availability does not establish redistribution rights; retain vendor notices and review the vendor license before any public release. Model support and firmware compatibility must be tested separately.

## Reference implementation and first QNN compile fix
Reference: https://github.com/liu666999/GPT-SoVITS-Studio-for-Android (app/build.gradle.kts, TtsEngine.kt, docs/DEVELOPMENT.md). The reference uses ORT QNN 1.29.0 and QNN runtime 2.52.0 with extracted native libraries, FastRPC search paths, model-specific HTP/GPU options and compiled context caching. Adopt the extracted library directory and search paths for the experimental APK. Keep the already-built ORT 1.23.2/QNN 2.37.1 pair for this compile retry: the first QNN build reached the C++ bridge and failed only because C++ requires explicit conversion of opaque void pointers to SherpaOnnxOfflineRecognizer pointers. Reference TTS V73 context binaries are not compatible ASR models and must not be copied. Evaluate the newer reference runtime pair if the current pair fails device/model compatibility checks. No runtime acceleration or APK validation claim yet.
