#!/usr/bin/env python3
"""Verify native notices and reject source archives in Android APKs."""
import argparse
import hashlib
from pathlib import Path
import sys
from zipfile import BadZipFile, ZIP_STORED, ZipFile


THIRD_PARTY = Path(__file__).resolve().parents[1] / 'third-party'
NOTICES = {
    'libraw': ('COPYRIGHT', 'LICENSE.CDDL', 'NOTICE.txt'),
    'libjpeg-turbo': ('LICENSE.md', 'README.ijg', 'NOTICE-libjpeg-turbo.txt'),
}
BIRD_MODEL = 'assets/efficientdet_lite0.tflite'
BIRD_SHA256 = '2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b'
BIRD_LICENSE = 'assets/licenses/efficientdet-litert.txt'
NATIVE_LIBRARY = 'lib/arm64-v8a/libloupe_raw.so'
TARBALL_EXTENSIONS = ('.tar', '.tar.gz', '.tgz', '.tar.bz2', '.tar.xz', '.tar.zst')


def check_apk(path, gallery=False):
    with ZipFile(path) as apk:
        entries = apk.namelist()
        tarballs = sorted(name for name in entries if name.startswith('assets/')
                          and name.casefold().endswith(TARBALL_EXTENSIONS))
        if tarballs:
            raise ValueError('unexpected assets tarballs: ' + ', '.join(tarballs))
        if gallery:
            retired = [name for name in entries if name != BIRD_MODEL and name.endswith(
                ('/libloupe_raw.so', '/libmediapipe_tasks_jni.so', '/libmediapipe_tasks_vision_jni.so', '.tflite'))]
            if retired:
                raise ValueError('retired gallery assets: ' + ', '.join(retired))
            if (entries.count(BIRD_MODEL) != 1 or apk.getinfo(BIRD_MODEL).compress_type != ZIP_STORED
                    or hashlib.sha256(apk.read(BIRD_MODEL)).hexdigest() != BIRD_SHA256):
                raise ValueError('missing, compressed, duplicate or changed ' + BIRD_MODEL)
            license_source = THIRD_PARTY.parent / 'app/src/main' / BIRD_LICENSE
            if entries.count(BIRD_LICENSE) != 1 or apk.read(BIRD_LICENSE) != license_source.read_bytes():
                raise ValueError('missing, duplicate or changed ' + BIRD_LICENSE)
            for abi in ('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'):
                runtime = f'lib/{abi}/libtensorflowlite_jni.so'
                if entries.count(runtime) != 1 or apk.getinfo(runtime).file_size == 0:
                    raise ValueError('missing, empty or duplicate ' + runtime)
            return
        if entries.count(NATIVE_LIBRARY) != 1 or apk.getinfo(NATIVE_LIBRARY).file_size == 0:
            raise ValueError('missing, empty or duplicate ' + NATIVE_LIBRARY)
        for library, notices in NOTICES.items():
            for notice in notices:
                entry = 'assets/' + notice
                source = THIRD_PARTY / library / notice
                if entries.count(entry) != 1 or apk.read(entry) != source.read_bytes():
                    raise ValueError('missing, duplicate or changed ' + entry)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--gallery', action='store_true', help='Verify the offline review detector and exclude retired gallery assets')
    parser.add_argument('apk', type=Path, nargs='+')
    args = parser.parse_args()
    for path in args.apk:
        try:
            check_apk(path, gallery=args.gallery)
        except (BadZipFile, OSError, ValueError) as error:
            print(f'{path}: {error}', file=sys.stderr)
            return 1
        print(f'{path}: {"gallery assets" if args.gallery else "native licenses and notices"} verified, no assets tarballs')
    return 0


if __name__ == '__main__':
    sys.exit(main())
