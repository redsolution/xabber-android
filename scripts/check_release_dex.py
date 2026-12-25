"""Measure uncompressed release DEX bytes per APK or AAB, without adding ABI splits."""
import argparse
import re
import sys
import zipfile
from pathlib import Path


def dex_bytes(path):
    with zipfile.ZipFile(path) as archive:
        return sum(entry.file_size for entry in archive.infolist()
                   if re.fullmatch(r'(?:[^/]+/dex/)?classes[0-9]*\.dex', entry.filename))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('artifacts', nargs='+', type=Path)
    parser.add_argument('--budget', type=int, default=9_500_000,
                        help='local target in bytes, independent of Play Console coverage')
    args = parser.parse_args()
    failed = False
    for path in args.artifacts:
        size = dex_bytes(path)
        ok = 0 < size < args.budget
        print(f'{path.name}: {size:,} bytes ({"OK" if ok else "check DEX budget"})')
        failed |= not ok
    return int(failed)


if __name__ == '__main__':
    sys.exit(main())
