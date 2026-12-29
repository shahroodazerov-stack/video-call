"""Emit only allowlisted device capability and crash fields to Actions."""
from pathlib import Path
import re
import sys


def summary(root):
    for item in sorted(root.glob("emulator-*/tombstones/tombstone_*")):
        if not re.fullmatch(r"tombstone_\d+", item.name):
            continue
        data = item.read_text(errors="replace")
        if "com.aether.messenger.debug" not in data:
            continue
        match = re.search(r"signal \d+ \((SIG[A-Z]{2,8})\)", data)
        print("app tombstone", match[1] if match else "unknown signal")
        hits = re.findall(r"#\d+ +pc ([0-9a-f]{6,16}) +.*?/(libaether_h3|libart|libc|libandroid_runtime)\.so", data)
        for offset, lib in hits[:8]:
            print(lib, offset)


if __name__ == "__main__":
    if sys.argv[1] == "--cpu":
        required = set("aes ssse3 avx avx2 adx bmi2 pclmulqdq".split())
        sets = [set(line.partition(":")[2].split()) for line in sys.stdin if line.startswith("flags")]
        print("missing x86 features", sorted(required - set.intersection(*sets)) if sets else "unknown")
    else:
        summary(Path(sys.argv[1]))
