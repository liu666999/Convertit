# Native FFmpeg migration

FFmpeg 7.1.6 / LAME 3.100 / NDK r29. Build static libraries per ABI with build-android.sh.
The independent Native FFmpeg workflow verifies archive existence, not runtime behavior.
probe.c provides an audio stream probe (sample rate, channel count, duration in microseconds; -1 for unknown duration).
It is not yet linked into the Rust core.

Migration gates:
1. Verify all three static builds and pin independently verified source hashes.
2. Link probe and test against generated audio fixtures.
3. Implement decode/resample/encode/mux with error handling and cancellation.
4. Preserve metadata and cover-art editing, including format-specific capabilities.
5. Replace legacy MobileFFmpeg calls and dependency only after replacement interfaces exist.
6. Verify APK packaging, native ELF alignment, licenses and real-device behavior.

Do not treat static archive existence as 16 KB compliance. Audit final shared objects and APK alignment.
