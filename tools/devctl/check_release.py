#!/usr/bin/env python3
"""Prove DEVCTL is absent from the actual prodRelease manifest and APK class definitions.

Also proves the qaRelease-only LoveCardQa fixture (LOVE_CARD actions) is
absent from prodRelease and from the devDebug positive control: that fixture
ships only in the qa flavor's release source set, never in dev or prod."""
import argparse
import json
from pathlib import Path
import struct
import zipfile


def u32(data, offset):
    return struct.unpack_from('<I', data, offset)[0]


def dex_classes(data):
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


RT_PROBE_SYMBOL = b'Java_com_music_bitchord_qa_RtProbeNative_start'
EXCLUSIVE_SO = 'lib/arm64-v8a/libbitchord_exclusive.so'


def scan_apk(path, expect_devctl=False):
    with zipfile.ZipFile(path) as apk:
        names = [n for n in apk.namelist() if n.startswith('classes') and n.endswith('.dex')]
        if not names:
            raise ValueError('No DEX entries')
        classes = [c for name in names for c in dex_classes(apk.read(name))]
        matches = sorted(c for c in classes if 'devctl' in c.lower())
        love_card_classes = sorted(c for c in classes if 'LoveCardQa' in c)
        binary_manifest = apk.read('AndroidManifest.xml')
        contains_manifest = b'devctl' in binary_manifest.lower() or 'devctl'.encode('utf-16le') in binary_manifest.lower()
        contains_love_card_manifest = (
            b'LOVE_CARD' in binary_manifest or 'LOVE_CARD'.encode('utf-16le') in binary_manifest
        )
        # QA-only RT probe (cpp/qa/rt_probe_jni.cpp + RtProbeQa/RtProbeNative):
        # absent from prod AND dev by construction (qa flavor + BITCHORD_RT_PROBE).
        rt_classes = sorted(c for c in classes if 'rtprobe' in c.lower())
        manifest_lower = binary_manifest.lower()
        manifest_rt = (b'rt_probe' in manifest_lower or b'rtprobe' in manifest_lower
                       or 'rt_probe'.encode('utf-16le') in manifest_lower
                       or 'rtprobe'.encode('utf-16le') in manifest_lower)
        try:
            exclusive_so = apk.read(EXCLUSIVE_SO)
        except KeyError:
            exclusive_so = b''
        rt_symbol = RT_PROBE_SYMBOL in exclusive_so
    if expect_devctl:
        if not any(c.endswith('/DevctlProvider;') for c in matches):
            raise ValueError('Positive control: devDebug lacks provider class')
        if not contains_manifest:
            raise ValueError('Positive control: devDebug lacks provider manifest')
        if love_card_classes or contains_love_card_manifest:
            raise ValueError(
                f'QA LoveCardQa present in devDebug: classes={love_card_classes} '
                f'manifestContainsLoveCard={contains_love_card_manifest}'
            )
    else:
        if matches:
            raise ValueError(f'DEVCTL classes in release: {matches}')
        if contains_manifest:
            raise ValueError('DEVCTL component/authority in APK manifest')
        if love_card_classes:
            raise ValueError(f'QA LoveCardQa classes in release: {love_card_classes}')
        if contains_love_card_manifest:
            raise ValueError('QA LOVE_CARD action in release APK manifest')
    if rt_classes:
        raise ValueError(f'QA RT-probe classes in release/dev APK: {rt_classes}')
    if manifest_rt:
        raise ValueError('QA RT-probe RT_PROBE_* action in APK manifest')
    if rt_symbol:
        raise ValueError('QA RT-probe JNI symbol in libbitchord_exclusive.so')
    if not expect_devctl:
        # QA capture surface (incl. QUEUE36) is qaRelease-only: it must be
        # absent from prod/dev release artifacts exactly like DEVCTL is.
        qa_classes = sorted(c for c in classes if 'QaCaptureReceiver' in c or 'QaQueue36' in c)
        if qa_classes:
            raise ValueError(f'QA capture classes in release: {qa_classes}')
        if b'com.music.bitchord.qa.' in binary_manifest or \
                'com.music.bitchord.qa.'.encode('utf-16le') in binary_manifest:
            raise ValueError('QA capture actions in release manifest')
    return dict(apk=str(path), dexFiles=len(names), classes=len(classes), devctlClasses=matches, manifestContainsDevctl=contains_manifest, rtProbeClasses=rt_classes, manifestContainsRtProbe=manifest_rt, rtProbeSymbol=rt_symbol, loveCardQaClasses=love_card_classes, manifestContainsLoveCard=contains_love_card_manifest)


def check(build_dir, dev_apk=None):
    manifests = sorted(build_dir.glob('intermediates/merged_manifest*/prodRelease/**/AndroidManifest.xml'))
    if not manifests:
        raise ValueError('No merged prodRelease manifest; assembleProdRelease first')
    for manifest in manifests:
        text = manifest.read_text().lower()
        if 'devctl' in text:
            raise ValueError(f'DEVCTL in {manifest}')
        if 'love_card' in text:
            raise ValueError(f'QA LOVE_CARD action in {manifest}')
        if 'rt_probe' in text or 'rtprobe' in text:
            raise ValueError(f'QA RT probe in {manifest}')
    releases = sorted(build_dir.glob('outputs/apk/prod/release/*.apk'))
    if not releases:
        raise ValueError('No prodRelease APK')
    mappings = sorted(build_dir.glob('outputs/mapping/prodRelease/mapping.txt'))
    if not mappings:
        raise ValueError('No release R8 mapping; cannot rule out obfuscated control classes')
    for mapping in mappings:
        mapping_text = mapping.read_text()
        if 'com.music.bitchord.devctl.' in mapping_text:
            raise ValueError(f'DEVCTL was obfuscated in {mapping}')
        if 'com.music.bitchord.qa.LoveCardQa' in mapping_text:
            raise ValueError(f'QA LoveCardQa was obfuscated in {mapping}')
        if 'RtProbe' in mapping_text:
            raise ValueError(f'QA RT probe was obfuscated in {mapping}')
    result = {'ok': True, 'mergedManifests': [str(m) for m in manifests],
              'r8Mappings': [str(m) for m in mappings],
              'prodRelease': [scan_apk(p) for p in releases]}
    if dev_apk:
        result['devDebugPositiveControl'] = scan_apk(dev_apk, expect_devctl=True)
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--build-dir', type=Path, required=True)
    p.add_argument('--dev-apk', type=Path)
    p.add_argument('--output', type=Path)
    args = p.parse_args()
    result = check(args.build_dir, args.dev_apk)
    text = json.dumps(result, indent=2)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text + '\n')
    print(text)


if __name__ == '__main__':
    main()
