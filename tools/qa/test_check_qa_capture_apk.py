#!/usr/bin/env python3
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

import check_qa_capture_apk


def tiny_dex_multi(class_names):
    # Minimal multi-class DEX: string/type tables are 1:1 with the class
    # descriptors, class_defs carry only the type index (rest zero).
    count = len(class_names)
    strings_off = 112
    types_off = strings_off + 4 * count
    class_defs_off = types_off + 4 * count
    data_off = class_defs_off + 32 * count
    blob = bytearray()
    offsets = []
    for name in class_names:
        offsets.append(data_off + len(blob))
        encoded = name.encode()
        blob += bytes([len(encoded)]) + encoded + b'\0'
    data = bytearray(data_off)
    data[:8] = b'dex\n035\0'
    struct.pack_into('<II', data, 56, count, strings_off)
    struct.pack_into('<II', data, 64, count, types_off)
    struct.pack_into('<II', data, 96, count, class_defs_off)
    for i, offset in enumerate(offsets):
        struct.pack_into('<I', data, strings_off + 4 * i, offset)
        struct.pack_into('<I', data, types_off + 4 * i, i)
        struct.pack_into('<I', data, class_defs_off + 32 * i, i)
    data += blob
    return bytes(data)


RECEIVER = 'Lcom/music/bitchord/qa/QaCaptureReceiver;'
LOVE_CARD = 'Lcom/music/bitchord/qa/LoveCardQa;'
PLAYER = 'Lcom/music/Player;'

MANIFEST_STRINGS = [
    'QaCaptureReceiver',
    'android.permission.DUMP',
    'com.music.bitchord.qa.ARM_CAPTURE',
    'com.music.bitchord.qa.PAIR_ONKISS',
    'com.music.bitchord.qa.PAIR',
    'com.music.bitchord.qa.LIST_LIBRARY',
    'com.music.bitchord.qa.LOVE_CARD',
    'com.music.bitchord.qa.LOVE_CARD_RESTORE',
]


def manifest_bytes(strings):
    return b''.join(s.encode('utf-16le') for s in strings)


class QaCaptureApkTest(unittest.TestCase):
    def apk(self, tmp, classes, strings):
        path = Path(tmp, 'qa.apk')
        with zipfile.ZipFile(path, 'w') as z:
            z.writestr('classes.dex', tiny_dex_multi(classes))
            z.writestr('AndroidManifest.xml', manifest_bytes(strings))
        return path

    def test_qa_apk_with_love_card_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = check_qa_capture_apk.check(
                self.apk(tmp, [RECEIVER, LOVE_CARD, PLAYER], MANIFEST_STRINGS), None)
            self.assertTrue(result['qaReceiverPresent'])
            self.assertEqual([], result['devctlClasses'])

    def test_missing_love_card_restore_action_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            strings = [s for s in MANIFEST_STRINGS if not s.endswith('LOVE_CARD_RESTORE')]
            with self.assertRaises(ValueError):
                check_qa_capture_apk.check(self.apk(tmp, [RECEIVER, LOVE_CARD], strings), None)

    def test_missing_love_card_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                check_qa_capture_apk.check(self.apk(tmp, [RECEIVER, PLAYER], MANIFEST_STRINGS), None)

    def test_devctl_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            classes = [RECEIVER, LOVE_CARD, 'Lcom/music/bitchord/devctl/DevctlCommands;']
            with self.assertRaises(ValueError):
                check_qa_capture_apk.check(self.apk(tmp, classes, MANIFEST_STRINGS), None)


if __name__ == '__main__':
    unittest.main()
