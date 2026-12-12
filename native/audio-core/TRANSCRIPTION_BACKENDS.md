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
