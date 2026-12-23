#!/usr/bin/env python3
"""Prove the qaRelease APK carries the narrow QA receiver and no DEVCTL.

Companion to tools/devctl/check_release.py, which proves DEVCTL is absent
from prodRelease. This script proves the positive and the negative for the
signed capture-QA build at the artifact level (actual DEX class definitions
and binary manifest strings, not source-set intent):

  positive: QaCaptureReceiver and LoveCardQa classes present; manifest names
            the receiver, android.permission.DUMP, and the ARM_CAPTURE /
            PAIR_ONKISS / PAIR / QUEUE36 / LIST_LIBRARY / LOVE_CARD /
            LOVE_CARD_RESTORE actions.
  positive: the QA-only RT probe (RtProbeQa/RtProbeNative classes, the
            RT_PROBE_START / RT_PROBE_STOP manifest actions, and the JNI
            symbol inside libbitchord_exclusive.so) is present.
  negative: no devctl class, manifest entry, or R8 mapping entry anywhere.
            check_release.py proves the RT probe is absent from prod/dev.

Identity (package, versionCode 170, versionName, signer certificate,
non-debuggable) is proven separately by tools/audit-apk.sh with
AUDIT_EXPECTED_* overrides plus an apksigner digest comparison against the
prodRelease APK built in the same job (see android-ci.yml QA steps).
"""
import argparse
import json
import struct
import zipfile
from pathlib import Path


def u32(data, offset):
    return struct.unpack_from('<I', data, offset)[0]


def dex_classes(data):
    # Mirrors tools/devctl/check_release.py: walk one DEX class-def table.
    if not data.startswith(b'dex\n'):
        raise ValueError('Not a DEX file')
    strings_count, strings_offset = u32(data, 56), u32(data, 60)
    types_count, types_offset = u32(data, 64), u32(data, 68)
    classes_count, classes_offset = u32(data, 96), u32(data, 100)
    for index in range(classes_count):
        type_index = u32(data, classes_offset + index * 32)
        if type_index >= types_count:
            raise ValueError("DEX class has an invalid type index")
        string_index = u32(data, types_offset + type_index * 4)
        if string_index >= strings_count:
            raise ValueError("DEX type has an invalid string index")
        offset = u32(data, strings_offset + string_index * 4)
        while data[offset] & 0x80:
            offset += 1
        offset += 1  # skip uleb128 UTF-16 length
        yield data[offset:data.index(b'\0', offset)].decode('utf-8')


def contains(blob: bytes, text: str) -> bool:
    return text.encode() in blob or text.encode('utf-16le') in blob


RT_PROBE_SYMBOL = b'Java_com_music_bitchord_qa_RtProbeNative_start'
EXCLUSIVE_SO = 'lib/arm64-v8a/libbitchord_exclusive.so'


def check(apk_path: Path, mapping_path: Path | None) -> dict:
    errors = []
    with zipfile.ZipFile(apk_path) as apk:
        names = [n for n in apk.namelist() if n.startswith('classes') and n.endswith('.dex')]
        if not names:
            raise ValueError('No DEX entries')
        classes = [c for name in names for c in dex_classes(apk.read(name))]
        manifest = apk.read('AndroidManifest.xml')
        try:
            exclusive_so = apk.read(EXCLUSIVE_SO)
        except KeyError:
            exclusive_so = b''

    devctl_classes = sorted(c for c in classes if 'devctl' in c.lower())
    if devctl_classes:
        errors.append(f'DEVCTL classes in QA APK: {devctl_classes}')
    if not any(c == 'Lcom/music/bitchord/qa/QaCaptureReceiver;' for c in classes):
        errors.append('QaCaptureReceiver class missing from QA DEX')
    if not any(c == 'Lcom/music/bitchord/qa/LoveCardQa;' for c in classes):
        errors.append('LoveCardQa class missing from QA DEX')
    # Positive RT-probe proof: classes, native symbol, and (below) actions.
    # The probe is compiled into libbitchord_exclusive only under
    # BITCHORD_RT_PROBE (qa flavor); absence here means a flavor/CMake mixup.
    for cls, why in [
        ('Lcom/music/bitchord/qa/RtProbeNative;', 'RtProbeNative class'),
        ('Lcom/music/bitchord/qa/RtProbeQa;', 'RtProbeQa class'),
    ]:
        if cls not in classes:
            errors.append(f'{why} missing from QA DEX')
    if RT_PROBE_SYMBOL not in exclusive_so:
        errors.append(f'RT probe JNI symbol {RT_PROBE_SYMBOL.decode()} missing from {EXCLUSIVE_SO}')
    if contains(manifest, 'devctl'):
        errors.append('DEVCTL component/authority in QA APK manifest')
    for needle, why in [
        ('QaCaptureReceiver', 'receiver class name'),
        ('android.permission.DUMP', 'DUMP permission'),
        ('com.music.bitchord.qa.ARM_CAPTURE', 'ARM_CAPTURE action'),
        ('com.music.bitchord.qa.PAIR_ONKISS', 'PAIR_ONKISS action'),
        ('com.music.bitchord.qa.QUEUE36', 'QUEUE36 action'),
        ('com.music.bitchord.qa.LIST_LIBRARY', 'LIST_LIBRARY action'),
        ('com.music.bitchord.qa.LOVE_CARD_RESTORE', 'LOVE_CARD_RESTORE action'),
        ('com.music.bitchord.qa.RT_PROBE_START', 'RT_PROBE_START action'),
        ('com.music.bitchord.qa.RT_PROBE_STOP', 'RT_PROBE_STOP action'),
    ]:
        if not contains(manifest, needle):
            errors.append(f'manifest missing {why}: {needle}')
    # PAIR is a prefix of PAIR_ONKISS, so require its own declaration too:
    # the action appears in both the generic PAIR and the pinned PAIR_ONKISS entries.
    pair_bytes = manifest.count('com.music.bitchord.qa.PAIR'.encode('utf-16le')) + \
        manifest.count(b'com.music.bitchord.qa.PAIR')
    if pair_bytes < 2:
        errors.append('manifest missing generic PAIR action: com.music.bitchord.qa.PAIR')
    # LOVE_CARD is a prefix of LOVE_CARD_RESTORE, so require >= 2 declarations
    # (the plain LOVE_CARD entry plus the prefix inside LOVE_CARD_RESTORE).
    love_card_bytes = manifest.count('com.music.bitchord.qa.LOVE_CARD'.encode('utf-16le')) + \
        manifest.count(b'com.music.bitchord.qa.LOVE_CARD')
    if love_card_bytes < 2:
        errors.append('manifest missing LOVE_CARD action: com.music.bitchord.qa.LOVE_CARD')
    if mapping_path is not None:
        if 'com.music.bitchord.devctl.' in mapping_path.read_text(errors='replace'):
            errors.append('DEVCTL was obfuscated into the QA R8 mapping')
    if errors:
        raise ValueError('; '.join(errors))
    return {
        'apk': str(apk_path),
        'dexFiles': len(names),
        'classes': len(classes),
        'qaReceiverPresent': True,
        'devctlClasses': [],
        'manifestHasDumpReceiver': True,
        'rtProbePresent': True,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--mapping', type=Path)
    args = parser.parse_args()
    try:
        result = check(args.apk, args.mapping)
    except (ValueError, KeyError, OSError) as error:
        parser.exit(1, f"QA capture APK check FAILED: {error}\n")
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
