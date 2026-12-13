#!/usr/bin/env python3
"""Prepare pinned official AARs for native Android linking. Fail on missing required files."""
import hashlib
import pathlib
import subprocess
import sys
import zipfile
import re
from elf_checks import check_elf_header

root = pathlib.Path(sys.argv[1])
for name in ("lib", "include", "assets"):
    (root / name).mkdir(parents=True, exist_ok=True)
base = "https://repo.maven.apache.org/maven2/"
mirrors = (base, "https://repo1.maven.org/maven2/")
# Exact artifacts verified against Maven Central SHA-1 and matching SHA-256
# in both successful download runs 49067849323 and 49068247007.
pinned = {
    "ort": "cc4cfd72a47703aee65d8e6ce7448fa7488e3fff6556f9d6d354ec1687347cfd",
    "qnn": "02fb79bc70368e86a27c4d26f54cb030f51575f18ee1cc9bd5f2fdf195b30f6c",
}
archives = pathlib.Path(sys.argv[2]) if len(sys.argv) > 2 else root
archives.mkdir(parents=True, exist_ok=True)

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def obtain(remote, kind):
    aar = archives / (kind + ".aar")
    if aar.is_file() and digest(aar) == pinned[kind]:
        print(kind, "verified cached SHA256", pinned[kind], flush=True)
        return aar
    aar.unlink(missing_ok=True)
    pending = archives / (kind + ".aar.part")
    for endpoint in mirrors:
        pending.unlink(missing_ok=True)
        try:
            subprocess.run(["curl", "-fL", "--retry", "3", "--retry-max-time", "180",
                "--connect-timeout", "20", "--max-time", "300", endpoint + remote,
                "-o", str(pending)], check=True)
        except subprocess.CalledProcessError:
            print("Artifact download unavailable from " + endpoint, file=sys.stderr, flush=True)
            continue
        if digest(pending) != pinned[kind]:
            pending.unlink(missing_ok=True)
            raise SystemExit("Pinned SHA256 mismatch: " + kind)
        pending.replace(aar)
        print(kind, "SHA256", pinned[kind], flush=True)
        return aar
    pending.unlink(missing_ok=True)
    raise SystemExit("Maven Central artifact unavailable after bounded retries: " + remote)

coords = [
    ("com/microsoft/onnxruntime/onnxruntime-android-qnn/1.29.0/onnxruntime-android-qnn-1.29.0.aar", "ort"),
    ("com/qualcomm/qti/qnn-runtime/2.52.0/qnn-runtime-2.52.0.aar", "qnn"),
]
def save(path, data):
    if path.exists() and path.read_bytes() != data:
        raise SystemExit(f"Conflicting artifact entries: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
for remote, kind in coords:
    aar = obtain(remote, kind)
    with zipfile.ZipFile(aar) as archive:
        for member in archive.namelist():
            p = pathlib.PurePosixPath(member)
            if p.name.endswith("Skel.so") and kind == "qnn":
                data = archive.read(member)
                # DSP ELF e_machine 164 (Hexagon).
                check_elf_header(data,164,32,member)
                save(root/"assets"/p.name,data)
            elif member.startswith("jni/arm64-v8a/") and p.suffix == ".so":
                data = archive.read(member)
                check_elf_header(data,183,64,member)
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
