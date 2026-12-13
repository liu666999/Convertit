import struct
import unittest
from pathlib import Path
from unittest.mock import patch
from elf_checks import check_elf_header, dynamic_exports

def header(machine, bits):
    value = bytearray(64 if bits==64 else 52)
    value[:7] = b"\x7fELF"+bytes((2 if bits==64 else 1,1,1))
    struct.pack_into("<HHI",value,16,3,machine,1)
    return value

class ElfChecksTest(unittest.TestCase):
    def test_architectures(self):
        check_elf_header(header(183,64),183,64,"arm64")
        check_elf_header(header(164,32),164,32,"hexagon")
        for data in (header(164,32),header(183,32),b"\x7fELF"):
            with self.assertRaises(ValueError):
                check_elf_header(data,183,64,"invalid")
    @patch("elf_checks.subprocess.check_output")
    def test_only_defined_dynamic_functions(self,readelf):
        readelf.return_value = """  1: 0000 0 FUNC GLOBAL DEFAULT UND missing
  2: 1234 8 FUNC GLOBAL DEFAULT 12 exported
  3: 1250 8 FUNC LOCAL DEFAULT 12 local
  4: 1260 8 OBJECT GLOBAL DEFAULT 12 data
  5: 1270 8 FUNC GLOBAL HIDDEN 12 hidden
  6: 1280 8 FUNC WEAK PROTECTED 12 versioned@@V1
"""
        self.assertEqual(dynamic_exports(Path("sample.so")),{"exported","versioned"})

if __name__ == "__main__":
    unittest.main()
