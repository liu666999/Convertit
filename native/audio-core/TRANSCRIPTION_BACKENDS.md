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
