#!/usr/bin/env python3
"""Artifact fixtures for check_qa_capture_apk: QA-positive (receiver + RT
probe classes/actions/native symbol) and devctl-negative. Mirrors the tiny
DEX builder in tools/devctl/test_devctl.py, generalized to several classes."""
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'devctl'))

import check_qa_capture_apk
import check_release


def dex_with_classes(class_names):
    # Minimal DEX string/type/class tables the scanner walks (checksum unread).
    n = len(class_names)
    header = 112
    strings_off = header
    types_off = strings_off + 4 * n
    classes_off = types_off + 4 * n
    data_off = classes_off + 32 * n
    data = bytearray()
    string_offsets = []
    for name in class_names:
        string_offsets.append(data_off + len(data))
        encoded = name.encode('utf-8')
        data.append(len(encoded))  # uleb128 length (< 128 here)
        data += encoded + b'\0'
    total = data_off + len(data)
    out = bytearray(total)
    out[:8] = b'dex\n035\0'
    struct.pack_into('<I', out, 32, total)   # file size
    struct.pack_into('<I', out, 36, header)  # header size
    struct.pack_into('<II', out, 56, n, strings_off)
    struct.pack_into('<II', out, 64, n, types_off)
    struct.pack_into('<II', out, 96, n, classes_off)
    for i, off in enumerate(string_offsets):
        struct.pack_into('<I', out, strings_off + 4 * i, off)
        struct.pack_into('<I', out, types_off + 4 * i, i)  # type i -> string i
        struct.pack_into('<I', out, classes_off + 32 * i, i)  # class i -> type i
    out[data_off:] = data
    return bytes(out)


RECEIVER = 'Lcom/music/bitchord/qa/QaCaptureReceiver;'
LOVE_CARD = 'Lcom/music/bitchord/qa/LoveCardQa;'
RT_NATIVE = 'Lcom/music/bitchord/qa/RtProbeNative;'
RT_HANDLER = 'Lcom/music/bitchord/qa/RtProbeQa;'
PLAYER = 'Lcom/music/Player;'
MANIFEST_NEEDLES = [
    'QaCaptureReceiver',
    'android.permission.DUMP',
    'com.music.bitchord.qa.ARM_CAPTURE',
    'com.music.bitchord.qa.PAIR_ONKISS',
    'com.music.bitchord.qa.LIST_LIBRARY',
    'com.music.bitchord.qa.RT_PROBE_START',
    'com.music.bitchord.qa.RT_PROBE_STOP',
    'com.music.bitchord.qa.PAIR',
    'com.music.bitchord.qa.QUEUE36',
    'com.music.bitchord.qa.LOVE_CARD',
    'com.music.bitchord.qa.LOVE_CARD_RESTORE',
]
SYMBOL = b'Java_com_music_bitchord_qa_RtProbeNative_start\x00'


def qa_apk(tmp, classes, manifest_text=None, so=SYMBOL):
    p = Path(tmp, 'qa.apk')
    manifest = (manifest_text if manifest_text is not None
                else ' '.join(MANIFEST_NEEDLES)).encode('utf-16le')
    with zipfile.ZipFile(p, 'w') as z:
        z.writestr('classes.dex', dex_with_classes(classes))
        z.writestr('AndroidManifest.xml', manifest)
        z.writestr('lib/arm64-v8a/libbitchord_exclusive.so', b'\x7fELF ' + so)
    return p


class QaCaptureApkTest(unittest.TestCase):
    def test_positive_qa_apk_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER])
            result = check_qa_capture_apk.check(apk, None)
            self.assertTrue(result['rtProbePresent'])
            self.assertTrue(result['qaReceiverPresent'])
            self.assertEqual([], result['devctlClasses'])

    def test_missing_rtprobe_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_HANDLER])
            with self.assertRaisesRegex(ValueError, 'RtProbeNative'):
                check_qa_capture_apk.check(apk, None)
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE])
            with self.assertRaisesRegex(ValueError, 'RtProbeQa'):
                check_qa_capture_apk.check(apk, None)

    def test_missing_rtprobe_symbol_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER], so=b'no probe here')
            with self.assertRaisesRegex(ValueError, 'RtProbeNative_start'):
                check_qa_capture_apk.check(apk, None)

    def test_missing_rtprobe_action_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = ' '.join(x for x in MANIFEST_NEEDLES if 'RT_PROBE_STOP' not in x)
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER], manifest_text=manifest)
            with self.assertRaisesRegex(ValueError, 'RT_PROBE_STOP'):
                check_qa_capture_apk.check(apk, None)

    def test_missing_love_card_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER, RT_NATIVE, RT_HANDLER])
            with self.assertRaisesRegex(ValueError, 'LoveCardQa'):
                check_qa_capture_apk.check(apk, None)

    def test_missing_love_card_restore_action_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = ' '.join(x for x in MANIFEST_NEEDLES if not x.endswith('LOVE_CARD_RESTORE'))
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER], manifest_text=manifest)
            with self.assertRaisesRegex(ValueError, 'LOVE_CARD_RESTORE'):
                check_qa_capture_apk.check(apk, None)

    def test_missing_queue36_action_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = ' '.join(x for x in MANIFEST_NEEDLES if 'QUEUE36' not in x)
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER], manifest_text=manifest)
            with self.assertRaisesRegex(ValueError, 'QUEUE36'):
                check_qa_capture_apk.check(apk, None)

    def test_release_scan_rejects_the_qa_surface(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER], manifest_text='none', so=b'')
            with self.assertRaisesRegex(ValueError, 'QA capture classes'):
                check_release.scan_apk(apk)
            apk = qa_apk(tmp, [PLAYER], manifest_text='com.music.bitchord.qa.QUEUE36', so=b'')
            with self.assertRaisesRegex(ValueError, 'QA capture actions'):
                check_release.scan_apk(apk)
            apk = qa_apk(tmp, [PLAYER], manifest_text='com.example.PLAY', so=b'')
            self.assertEqual([], check_release.scan_apk(apk)['devctlClasses'])

    def test_devctl_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = qa_apk(tmp, [PLAYER, RECEIVER, LOVE_CARD, RT_NATIVE, RT_HANDLER,
                               'Lcom/music/bitchord/devctl/DevctlProvider;'])
            with self.assertRaisesRegex(ValueError, 'DEVCTL classes'):
                check_qa_capture_apk.check(apk, None)


if __name__ == '__main__':
    unittest.main()
