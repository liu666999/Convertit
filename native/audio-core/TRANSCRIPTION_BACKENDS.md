# Offline speech recognition backends

Convertit uses a shared Rust Recognizer interface and 16 kHz mono PCM input.
Whisper.cpp is the first optional backend. Sherpa-ONNX is the second planned
backend; it is not advertised as available until compiled and tested.

- Whisper: general multilingual file transcription.
- Sherpa-ONNX: start with offline SenseVoice or Paraformer, then evaluate
  streaming models, VAD and punctuation separately.
- Keep model weights outside the baseline APK; verify model licenses and
  checksums independently of runtime code licenses.
- Pin Sherpa-ONNX and ONNX Runtime versions, validate C API ownership and
  cancellation semantics, and test host inference before Android ARM64.
- Model capabilities determine language support, timestamps and streaming.
  Never fabricate timestamps or advertise unsupported capabilities.
- Compare accuracy, peak memory, latency and package size on the same device
  and audio fixtures before choosing a default.

## Android architecture policy

Speech recognition is ARM64 (arm64-v8a) only by product decision.
Do not add x86, x86_64 or armeabi-v7a ASR builds. Existing audio-only
ABI support remains unchanged. Require 16 KiB ELF LOAD alignment for all
packaged ASR dependencies, including ONNX Runtime and C++ runtime; APK ZIP
alignment and real-device loading remain separate release gates.
Host tests are development verification, not Android ABI support.

## Hardware acceleration (ARM64)
- Preferences: Auto, Qualcomm QNN HTP, Qualcomm QNN GPU, Vulkan, CPU. Current bridges remain CPU-only.
- Sherpa: investigate QNN-enabled ONNX Runtime build and Sherpa provider integration; validate HTP/GPU separately with actual SenseVoice model, supported operators, precision and SDK redistribution terms. Do not assume stock runtime supports QNN.
- Whisper: investigate GGML Vulkan Android build and runtime device probing; QNN is not interchangeable with GGML. No OpenCL claim until verified.
- Auto selects only successfully initialized model-compatible providers; retry CPU on recoverable initialization failure, reporting actual provider. Explicit unavailable choices report errors, never silently mislabel CPU execution.
- Probe SoC and driver availability, model compatibility, runtime initialization, actual execution, memory, thermal behavior and 16 KiB alignment. Device identity alone is not proof of acceleration.
- UI must distinguish unavailable/planned providers from tested providers; no FP16 or XNNPACK claim without evidence. Keep optional runtime packaging and ARM64-only ASR policy.

## QNN integration gate

Pinned Sherpa-ONNX v1.12.20 provider.cc does not recognize QNN; unknown providers silently fall back to CPU. Do not pass qnn to the existing C API or advertise it as active. A dedicated Sherpa session-options integration with QNN-enabled ONNX Runtime is required. Validate HTP and GPU separately, including model compatibility, backend library loading, actual graph assignment and redistribution terms. Keep QNN disabled until verified. Vulkan device enumeration alone is also not proof of GPU execution.
