#!/usr/bin/env python3
"""Prepare pinned official AARs for native Android linking. Fail on missing required files."""
import hashlib
import pathlib
import subprocess
import sys
import zipfile
import re

root = pathlib.Path(sys.argv[1])
for name in ("lib", "include", "assets"):
    (root / name).mkdir(parents=True, exist_ok=True)
base = "https://repo.maven.apache.org/maven2/"
coords = [
    ("com/microsoft/onnxruntime/onnxruntime-android-qnn/1.23.2/onnxruntime-android-qnn-1.23.2.aar", "ort"),
    ("com/qualcomm/qti/qnn-runtime/2.37.1/qnn-runtime-2.37.1.aar", "qnn"),
]
def save(path, data):
    if path.exists() and path.read_bytes() != data:
        raise SystemExit(f"Conflicting artifact entries: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
for remote, kind in coords:
    aar = root / (kind + ".aar")
    subprocess.run(["curl","-fL","--retry","5","--retry-delay","10",base+remote,"-o",str(aar)],check=True)
    checksum = subprocess.check_output(["curl","-fsSL","--retry","5",base+remote+".sha1"],text=True).strip().split()[0]
    if not re.fullmatch(r"[0-9a-fA-F]{40}",checksum) or hashlib.sha1(aar.read_bytes()).hexdigest() != checksum.lower():
        raise SystemExit("Upstream checksum mismatch")
    print(kind, "SHA256", hashlib.sha256(aar.read_bytes()).hexdigest())
    with zipfile.ZipFile(aar) as archive:
        for member in archive.namelist():
            p = pathlib.PurePosixPath(member)
            if p.name.endswith("Skel.so") and kind == "qnn":
                data = archive.read(member)
                # DSP ELF e_machine 164 (Hexagon).
                if data[:4] == b"\x7fELF" and int.from_bytes(data[18:20],"little") == 164:
                    save(root/"assets"/p.name,data)
            elif member.startswith("jni/arm64-v8a/") and p.suffix == ".so":
                data = archive.read(member)
                if data[:4] != b"\x7fELF" or int.from_bytes(data[18:20],"little") != 183:
                    raise SystemExit(f"Unexpected ELF architecture: {member}")
                if p.name not in ("libc++_shared.so","libonnxruntime4j_jni.so"):
                    save(root/"lib"/p.name,data)
            elif kind == "ort" and member.startswith("headers/") and p.suffix in (".h",".hpp"):
                save(root/"include"/p.name,archive.read(member))
            elif re.search(r"(^|/)(license|notice|thirdpartynotices)[^/]*$",member,re.I) and not member.endswith("/"):
                save(root/"assets"/(kind+"-"+p.name),archive.read(member))
for name in ("libonnxruntime.so","libQnnHtp.so","libQnnGpu.so"):
    if not (root/"lib"/name).is_file(): raise SystemExit(f"Official AAR does not contain {name}")
for name in ("onnxruntime_c_api.h","onnxruntime_cxx_api.h"):
    if not (root/"include"/name).is_file(): raise SystemExit(f"Missing ORT header: {name}")
if not list((root/"assets").glob("*Skel.so")):
    raise SystemExit("No Hexagon skeletons in QNN AAR")
(root/"assets"/"sources.txt").write_text("\n".join(base+x[0] for x in coords)+"\nQualcomm runtime license: https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf\n")
