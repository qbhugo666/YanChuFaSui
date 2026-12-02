"""Check native-library ZIP and ELF layout before an APK can be delivered."""
import argparse
import struct
import sys
import unittest
import zipfile
from pathlib import Path

PAGE = 16384


def elf_errors(data, name):
    errors = []
    if data[:6] != b'\x7fELF\x02\x01':
        return [f'{name}: expected little-endian ELF64']
    phoff = struct.unpack_from('<Q', data, 32)[0]
    entry_size, count = struct.unpack_from('<HH', data, 54)
    if entry_size < 56 or count == 0 or phoff + entry_size * count > len(data):
        return [f'{name}: invalid program headers']
    headers = [struct.unpack_from('<IIQQQQQQ', data, phoff + i * entry_size) for i in range(count)]
    loads = [h for h in headers if h[0] == 1]
    if not loads:
        errors.append(f'{name}: no LOAD segments')
    for _, _, offset, vaddr, _, _, _, align in loads:
        if align < PAGE or align % PAGE or (vaddr - offset) % PAGE:
            errors.append(f'{name}: LOAD segment not 16KB aligned')
    for h in headers:
        if h[0] != 0x6474e552:
            continue
        end = h[3] + h[6]
        for load in loads:
            if load[1] & 2 and load[3] <= h[3] < load[3] + load[6]:
                if end % PAGE and end < load[3] + load[6]:
                    errors.append(f'{name}: RELRO ends inside a writable 16KB page')
    return errors


def check_apk(path):
    errors, checked = [], 0
    with zipfile.ZipFile(path) as archive, open(path, 'rb') as raw:
        for info in archive.infolist():
            if not info.filename.startswith(('lib/arm64-v8a/', 'lib/x86_64/')) or not info.filename.endswith('.so'):
                continue
            checked += 1
            raw.seek(info.header_offset)
            header = raw.read(30)
            name_len, extra_len = struct.unpack_from('<HH', header, 26)
            offset = info.header_offset + 30 + name_len + extra_len
            if info.compress_type == zipfile.ZIP_STORED and offset % PAGE:
                errors.append(f'{info.filename}: uncompressed ZIP offset not 16KB aligned')
            elif info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                errors.append(f'{info.filename}: unsupported compression')
            try:
                errors.extend(elf_errors(archive.read(info), info.filename))
            except (ValueError, struct.error, IndexError) as ex:
                errors.append(f'{info.filename}: invalid ELF ({ex})')
    if checked == 0:
        errors.append('No 64-bit native libraries checked')
    return checked, errors


class CheckerTests(unittest.TestCase):
    def elf(self, alignment=PAGE, relro=False):
        b = bytearray(176)
        b[:6] = b'\x7fELF\x02\x01'
        struct.pack_into('<Q', b, 32, 64)
        struct.pack_into('<HH', b, 54, 56, 2 if relro else 1)
        struct.pack_into('<IIQQQQQQ', b, 64, 1, 6, 0, 0, 0, 176, 32768, alignment)
        if relro:
            struct.pack_into('<IIQQQQQQ', b, 120, 0x6474e552, 4, 0, 0, 0, 4096, 4096, 1)
        return b

    def test_valid_16kb_elf(self):
        self.assertEqual([], elf_errors(self.elf(), 'test'))

    def test_4kb_elf_rejected(self):
        self.assertTrue(elf_errors(self.elf(4096), 'test'))

    def test_unsafe_relro_rejected(self):
        self.assertTrue(elf_errors(self.elf(relro=True), 'test'))

    def test_zip_layout_and_compressed_alternative(self):
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'test.apk'
            for compression, should_fail in [(zipfile.ZIP_STORED, True), (zipfile.ZIP_DEFLATED, False)]:
                with zipfile.ZipFile(p, 'w', compression=compression) as z:
                    z.writestr('lib/arm64-v8a/test.so', self.elf())
                count, errors = check_apk(p)
                self.assertEqual(1, count)
                self.assertEqual(should_fail, bool(errors))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('apk', nargs='?')
    parser.add_argument('--self-test', action='store_true')
    args = parser.parse_args()
    if args.self_test:
        unittest.main(argv=[sys.argv[0]])
    elif args.apk:
        count, errors = check_apk(args.apk)
        print('\n'.join(errors) if errors else f'PASS: {count} native libraries meet 16KB ZIP/ELF layout checks')
        sys.exit(1 if errors else 0)
    else:
        parser.error('Provide an APK or --self-test')
