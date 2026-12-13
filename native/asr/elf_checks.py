"""Shared ELF validation; no device inference."""
import struct
import subprocess

def check_elf_header(data, machine, bits, label):
    expected_class = {32: 1, 64: 2}[bits]
    if len(data) < (64 if bits == 64 else 52) or data[:4] != b"\x7fELF" or data[4:7] != bytes((expected_class, 1, 1)):
        raise ValueError(f"{label}: invalid ELF class, endianness or version")
    kind, actual_machine, version = struct.unpack_from("<HHI", data, 16)
    if kind != 3 or actual_machine != machine or version != 1:
        raise ValueError(f"{label}: expected ELF shared object for machine {machine}")

def check_arm64(path):
    with path.open("rb") as stream:
        check_elf_header(stream.read(64), 183, 64, path)
    lines = subprocess.check_output(["readelf", "-lW", str(path)], text=True).splitlines()
    loads = [line.split() for line in lines if line.strip().startswith("LOAD ")]
    if not loads:
        raise ValueError(f"{path}: no LOAD segments")
    for fields in loads:
        offset, address, alignment = int(fields[1],16), int(fields[2],16), int(fields[-1],16)
        if alignment < 16384 or alignment & (alignment-1) or (address-offset)%alignment:
            raise ValueError(f"{path}: invalid 16 KiB-compatible LOAD alignment")

def dynamic_exports(path):
    result = set()
    for line in subprocess.check_output(["readelf","--dyn-syms","--wide",str(path)],text=True).splitlines():
        fields = line.split()
        if len(fields) >= 8 and fields[0].endswith(":") and fields[0][:-1].isdigit():
            if fields[3] == "FUNC" and fields[4] in ("GLOBAL","WEAK") and fields[5] in ("DEFAULT","PROTECTED") and fields[6] != "UND":
                result.add(fields[7].split("@",1)[0])
    return result
