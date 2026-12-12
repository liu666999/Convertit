# SILK SDK audit

Pinned upstream: liu666999/silk-v3-decoder at 507be6bca8ce1fb977a061481f1d79e8c610e309.

Host run 48931495092 passed 40 tests. GCC reported array-parameter diagnostics at SKP_Silk_encode_frame_FIX.c:128 (SKP_Silk_NSQ call) and unused parameter SS in SKP_Silk_resampler_private_copy.c:42. These diagnostics do not establish an actual out-of-bounds access or prove its absence.

build.rs currently compiles every C source in silk/src. The application uses decoding only. Before reducing the source set, establish decoder dependency closure, preserve shared tables/resampler/API functions, and validate actual standard and Tencent-framed SILK fixtures. Keep encoder available for test fixture generation if needed. Do not globally suppress array or memory diagnostics or change upstream DSP arithmetic without regression evidence.

Acceptance: real encoded fixture decoded with expected sample count and nonzero PCM, malformed/truncated input rejected, cancellation checked, host sanitizer run where feasible, all Android ABIs linked. Current status: pending; no SDK source changes.
