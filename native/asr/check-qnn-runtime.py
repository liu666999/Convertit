#!/usr/bin/env python3
"""Inspect externally supplied Android QNN runtime libraries; no redistribution."""
import pathlib
import subprocess
import sys
from elf_checks import check_arm64

root = pathlib.Path(sys.argv[1])
backend = sys.argv[2]
if backend not in ("htp", "gpu"):
    raise SystemExit("Expected htp or gpu")
required = ["libonnxruntime.so", "libQnnHtp.so" if backend == "htp" else "libQnnGpu.so"]
for name in required:
    if not (root / name).is_file():
        raise SystemExit(f"Missing required runtime: {name}")
for lib in sorted(root.glob("*.so")):
    check_arm64(lib)
    print(lib.name)
    print(subprocess.check_output(["readelf", "-d", str(lib)], text=True))
print("ELF checks passed; QNN provider registration and inference remain unverified")
