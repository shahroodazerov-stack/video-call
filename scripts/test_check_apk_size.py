#!/usr/bin/env python3
import struct
import unittest

from check_apk_size import load_alignment


def elf(*aligns: int) -> bytes:
    header = bytearray(64)
    header[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<Q", header, 0x20, 64)
    struct.pack_into("<HH", header, 0x36, 56, len(aligns))
    segments = (struct.pack("<I44xQ", 1, align) for align in aligns)
    return bytes(header) + b"".join(segments)


class LoadAlignmentTest(unittest.TestCase):
    def test_reports_the_weakest_load_segment(self):
        self.assertEqual(load_alignment(elf(0x4000, 0x1000)), 0x1000)
        self.assertEqual(load_alignment(elf(0x4000, 0x4000)), 0x4000)

    def test_rejects_other_files(self):
        with self.assertRaises(ValueError):
            load_alignment(b"PK\x03\x04" + bytes(60))


if __name__ == "__main__":
    unittest.main()
