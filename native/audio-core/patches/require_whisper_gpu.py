"""Patch only the pinned whisper.cpp backend initialization; fail closed on upstream drift."""
from pathlib import Path
import sys

source = Path(sys.argv[1]) / "src" / "whisper.cpp"
text = source.read_text(encoding="utf-8")
old = """    if (backend_gpu) {
        result.push_back(backend_gpu);
    }

    // ACCEL backends"""
new = """    if (backend_gpu) {
        result.push_back(backend_gpu);
    } else if (params.use_gpu) {
        throw std::runtime_error("Requested GPU backend failed to initialize; refusing silent CPU fallback");
    }

    // ACCEL backends"""
if text.count(old) != 1:
    raise SystemExit("Pinned Whisper GPU-init anchor missing or ambiguous")
source.write_text(text.replace(old, new), encoding="utf-8")
