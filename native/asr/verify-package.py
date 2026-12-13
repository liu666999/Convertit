"""Check native staging before packaging; no inference is performed."""
import os, pathlib, re, subprocess, sys, tempfile, zipfile
from elf_checks import check_arm64, check_elf_header, dynamic_exports
root = pathlib.Path(sys.argv[1])
_temp = None
if root.is_file():
    _temp = tempfile.TemporaryDirectory()
    with zipfile.ZipFile(root) as apk:
        entries = [n for n in apk.namelist() if n.startswith('lib/') and n.endswith('.so')]
        if not entries or any(n.split('/')[1] != 'arm64-v8a' for n in entries):
            raise SystemExit('Expected ARM64-only APK native libraries')
        for n in entries:
            dest = pathlib.Path(_temp.name) / pathlib.PurePosixPath(n).name
            if dest.exists(): raise SystemExit('Duplicate library: '+n)
            dest.write_bytes(apk.read(n))
    root = pathlib.Path(_temp.name)
libs = {p.name: p for p in root.glob("*.so")}
core = libs["libconvertit_audio_core.so"]
if os.environ.get("ENABLE_QNN") == "true":
    for required in ("libonnxruntime.so","libQnnHtp.so","libQnnGpu.so"):
        if required not in libs: raise SystemExit("QNN runtime missing: "+required)
    if _temp is not None:
        with zipfile.ZipFile(sys.argv[1]) as apk:
            skeletons = [n for n in apk.namelist() if n.startswith("assets/qnn/") and n.endswith("Skel.so")]
            if not skeletons or len(set(skeletons)) != len(skeletons):
                raise SystemExit("Missing or duplicate Hexagon DSP payload")
            for name in skeletons:
                with apk.open(name) as stream:
                    check_elf_header(stream.read(64),164,32,name)
system = {"libc.so","libm.so","libdl.so","liblog.so","libandroid.so","libz.so","libatomic.so","libstdc++.so","libjnigraphics.so","libOpenSLES.so","libEGL.so","libGLESv2.so","libGLESv3.so","libvulkan.so","libmediandk.so"}
if os.environ.get("ENABLE_QNN") == "true":
    # Android vendor FastRPC libraries are provided on compatible devices, not redistributed.
    system.update({"libcdsprpc.so","libadsprpc.so"})
for name, path in libs.items():
    check_arm64(path)
    needed = re.findall(r"Shared library: \[(.*?)\]",subprocess.check_output(["readelf","-d",str(path)],text=True))
    missing = set(needed)-set(libs)-system
    if missing:
        raise SystemExit(f"{name}: missing dependencies {missing}")
symbols = dynamic_exports(core)
if os.environ.get("ENABLE_QNN") == "true" and "Java_com_nasahacker_convertit_nativecore_SpeechCore_configureQnnNative" not in symbols:
    raise SystemExit("Missing QNN configuration JNI export")
if os.environ.get("ENABLE_VULKAN") == "true":
    needed = subprocess.check_output(["readelf","-d",str(core)],text=True)
    if "[libvulkan.so]" not in needed:
        raise SystemExit("Vulkan requested but core has no Vulkan dependency")
    for entry in ("Java_com_convertit_asr_NativeSmoke_transcribeVulkan","Java_com_convertit_asr_NativeSmoke_vulkanDeviceCount"):
        if entry not in symbols:
            raise SystemExit("Missing Vulkan JNI export: "+entry)
for symbol in ["Java_com_nasahacker_convertit_nativecore_AudioCore_concatenateNative","Java_com_nasahacker_convertit_nativecore_SpeechCore_transcribeNative","Java_com_nasahacker_convertit_nativecore_AudioCore_decodeSilkNative","Java_com_nasahacker_convertit_nativecore_AudioCore_convertNative","Java_com_nasahacker_convertit_nativecore_SpeechCore_capabilitiesNative","Java_com_nasahacker_convertit_nativecore_SpeechCore_releaseSessionNative","Java_com_nasahacker_convertit_nativecore_AudioCore_inspectNative","Java_com_nasahacker_convertit_nativecore_AudioCore_detectHeader"]:
    if symbol not in symbols:
        raise SystemExit(f"Missing JNI symbol: {symbol}")
print("Unified native staging verified")
