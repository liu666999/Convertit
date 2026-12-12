"""Check native staging before packaging; no inference is performed."""
import pathlib, re, subprocess, sys
root = pathlib.Path(sys.argv[1])
libs = {p.name: p for p in root.glob("*.so")}
core = libs["libconvertit_audio_core.so"]
system = {"libc.so","libm.so","libdl.so","liblog.so","libandroid.so","libz.so","libatomic.so","libstdc++.so","libjnigraphics.so","libOpenSLES.so","libEGL.so","libGLESv2.so","libGLESv3.so","libvulkan.so","libmediandk.so"}
for name, path in libs.items():
    header = subprocess.check_output(["readelf","-h",str(path)],text=True)
    if "AArch64" not in header:
        raise SystemExit(f"{name}: wrong architecture")
    loads = [line.split() for line in subprocess.check_output(["readelf","-lW",str(path)],text=True).splitlines() if line.strip().startswith("LOAD ")]
    if not loads or any(int(x[-1],16)<16384 or (int(x[2],16)-int(x[1],16))%16384 for x in loads):
        raise SystemExit(f"{name}: invalid 16 KiB alignment")
    needed = re.findall(r"Shared library: \[(.*?)\]",subprocess.check_output(["readelf","-d",str(path)],text=True))
    missing = set(needed)-set(libs)-system
    if missing:
        raise SystemExit(f"{name}: missing dependencies {missing}")
symbols = subprocess.check_output(["readelf","-Ws",str(core)],text=True)
for symbol in ["Java_com_nasahacker_convertit_nativecore_AudioCore_concatenateNative","Java_com_nasahacker_convertit_nativecore_SpeechCore_transcribeNative","Java_com_nasahacker_convertit_nativecore_AudioCore_decodeSilkNative","Java_com_nasahacker_convertit_nativecore_AudioCore_convertNative","Java_com_nasahacker_convertit_nativecore_SpeechCore_capabilitiesNative"]:
    if symbol not in symbols:
        raise SystemExit(f"Missing JNI symbol: {symbol}")
print("Unified native staging verified")
