"""Check 64-bit ELF LOAD alignment in an APK or AAB. Does not test runtime behavior."""
import argparse
import struct
import zipfile

PAGE = 16384


def check_elf(data):
    if data[:6] != b'\x7fELF\x02\x01':
        raise ValueError('expected little-endian ELF64')
    offset, = struct.unpack_from('<Q', data, 32)
    stride, count = struct.unpack_from('<HH', data, 54)
    alignments = []
    for index in range(count):
        kind, _, pos, addr, _, _, _, align = struct.unpack_from(
            '<II6Q', data, offset + index * stride)
        if kind == 1:  # PT_LOAD
            if (addr - pos) % PAGE:
                raise ValueError('virtual address and file offset disagree modulo 16 KiB')
            alignments.append(align)
    return min(alignments)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('artifact')
    args = parser.parse_args()
    checked = failed = 0
    with zipfile.ZipFile(args.artifact) as archive:
        for name in archive.namelist():
            if not name.endswith('.so') or name.split('/')[-2:-1] not in (['arm64-v8a'], ['x86_64']):
                continue
            checked += 1
            try:
                alignment = check_elf(archive.read(name))
                if alignment < PAGE:
                    raise ValueError(f'LOAD alignment {alignment} bytes')
                print(f'OK {name} ({alignment} bytes)')
            except (ValueError, struct.error) as error:
                print(f'FAIL {name}: {error}')
                failed += 1
    print(f'{failed} failed out of {checked} libraries')
    return int(failed > 0 or checked == 0)


if __name__ == '__main__':
    raise SystemExit(main())
