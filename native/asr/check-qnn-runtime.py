#!/usr/bin/env python3
"""Inspect externally supplied Android QNN runtime libraries; no redistribution."""
import pathlib
import subprocess
import sys

root = pathlib.Path(sys.argv[1])
backend = sys.argv[2]
if backend not in ("htp", "gpu"):
    raise SystemExit("Expected htp or gpu")
required = ["libonnxruntime.so", "libQnnHtp.so" if backend == "htp" else "libQnnGpu.so"]
for name in required:
    if not (root / name).is_file():
        raise SystemExit(f"Missing required runtime: {name}")
for lib in sorted(root.glob("*.so")):
    header = subprocess.check_output(["readelf", "-h", str(lib)], text=True)
    # DSP skeletons are not Android ELF libraries; validate separately.
    if "Hexagon" in header and "Skel" in lib.name:
        print(f"DSP skeleton (separate device compatibility check): {lib.name}")
        continue
    if "AArch64" not in header:
        raise SystemExit(f"Not AArch64: {lib.name}")
    lines = subprocess.check_output(["readelf", "-lW", str(lib)], text=True).splitlines()
    loads = [line.split() for line in lines if line.strip().startswith("LOAD ")]
    if not loads or any(int(x[-1],16)<16384 or (int(x[2],16)-int(x[1],16))%16384 for x in loads):
        raise SystemExit(f"Invalid 16 KiB LOAD alignment: {lib.name}")
    print(lib.name)
    print(subprocess.check_output(["readelf", "-d", str(lib)], text=True))
print("ELF checks passed; QNN provider registration and inference remain unverified")
