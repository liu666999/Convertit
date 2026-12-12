# Experimental QNN build (ARM64)

The ordinary unified workflow still builds CPU Sherpa and optional Whisper Vulkan. QNN is opt-in and requires an externally supplied compatible QNN-enabled ONNX Runtime, matching headers and Qualcomm libraries for the target device. No proprietary binaries are included.

1. Check out Sherpa at the revision enforced by prepare-qnn-sherpa.py.
2. Set QNN_BACKENDS to "htp", "gpu", or "htp gpu"; run build-qnn-android.sh with source, matching ORT headers, runtime library directory, NDK and output prefix.
3. Set SHERPA_PREFIX to this output, FFMPEG_PREFIX, SILK_SDK_DIR and WHISPER_PREFIX to their existing ARM64 prefixes.
4. From native/audio-core, build with cargo ndk -t arm64-v8a --platform 24 build --release --features silk,ffmpeg,whisper-vulkan,sherpa-qnn (or whisper instead of whisper-vulkan).
5. Stage the resulting core and matching Sherpa/ORT/QNN ARM64 shared libraries in app/src/main/jniLibs/arm64-v8a; preserve all runtime dependencies and verify package alignment. Hexagon DSP skeletons are not ARM64 libraries and require separate device-specific runtime configuration. Do not place them in the ARM64 library directory.
6. Build with ./gradlew :app:assembleDebug -PconvertitUnifiedArm64=true -PconvertitVulkan=true.

QNN detection checks ORT provider registration and dynamic library loading, not actual execution of every model operator. The SenseVoice INT8 preset is a CPU model, not a guarantee of QNN compatibility; HTP in particular may require a target-specific quantized graph with supported operators and static dimensions. Explicit QNN selection disables ORT CPU fallback. Auto remains CPU for Sherpa until model-specific validation is available. A QNN runtime can still fail or abort in upstream native code. Validate on the actual device before distribution. Never mix a patched QNN adapter with unpatched Sherpa libraries.
