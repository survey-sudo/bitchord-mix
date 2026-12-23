#!/usr/bin/env python3
"""Host tests for the QA-capture APK exclusion checks (QUEUE36 included).

Builds minimal fake APKs (one DEX class def + binary manifest bytes) so the
positive qaRelease check and the negative prod/devRelease check can both be
exercised without a device or a build.
"""
import importlib.util
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


QA_CHECK = load("check_qa_capture_apk", HERE / "check_qa_capture_apk.py")
RELEASE_CHECK = load("check_release", HERE.parent / "devctl" / "check_release.py")

NEEDLES = [
    "QaCaptureReceiver",
    "android.permission.DUMP",
    "com.music.bitchord.qa.ARM_CAPTURE",
    "com.music.bitchord.qa.PAIR_ONKISS",
    "com.music.bitchord.qa.LIST_LIBRARY",
    "com.music.bitchord.qa.PAIR",
]


def fake_dex(class_desc):
    data = bytearray(280)
    data[0:4] = b"dex\n"
    raw = class_desc.encode()
    str_data_off = 170  # after string_ids(112) type_ids(120) class_defs(124..156)
    data[str_data_off] = len(raw)          # uleb128 length (<128 here)
    data[str_data_off + 1:str_data_off + 1 + len(raw)] = raw
    data[str_data_off + 1 + len(raw)] = 0  # NUL terminator
    struct.pack_into("<I", data, 56, 1)    # string_ids size
    struct.pack_into("<I", data, 60, 112)  # string_ids off
    struct.pack_into("<I", data, 64, 1)    # type_ids size
    struct.pack_into("<I", data, 68, 120)  # type_ids off
    struct.pack_into("<I", data, 96, 1)    # class_defs size
    struct.pack_into("<I", data, 100, 124) # class_defs off
    struct.pack_into("<I", data, 112, str_data_off)  # string_id[0] -> data
    struct.pack_into("<I", data, 120, 0)   # type_id[0] -> string 0
    struct.pack_into("<I", data, 124, 0)   # class_def[0].type_idx = 0
    return bytes(data)


def fake_apk(path, class_desc, manifest_text):
    manifest = manifest_text.encode("utf-16le") + b"\x00\x00"
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("classes.dex", fake_dex(class_desc))
        z.writestr("AndroidManifest.xml", manifest)
    return path


class QaCaptureApkCheckTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)

    def test_qa_apk_with_queue36_passes_positive_check(self):
        apk = fake_apk(self.dir / "qa.apk",
                       "Lcom/music/bitchord/qa/QaCaptureReceiver;",
                       " ".join(NEEDLES + ["com.music.bitchord.qa.QUEUE36"]))
        result = QA_CHECK.check(apk, None)
        self.assertTrue(result["qaReceiverPresent"])

    def test_qa_apk_without_queue36_fails_positive_check(self):
        apk = fake_apk(self.dir / "qa.apk",
                       "Lcom/music/bitchord/qa/QaCaptureReceiver;",
                       " ".join(NEEDLES))
        with self.assertRaises(ValueError):
            QA_CHECK.check(apk, None)

    def test_release_scan_rejects_qa_surface_incl_queue36(self):
        apk = fake_apk(self.dir / "prod.apk",
                       "Lcom/music/bitchord/qa/QaCaptureReceiver;",
                       "com.music.bitchord.qa.QUEUE36")
        with self.assertRaises(ValueError):
            RELEASE_CHECK.scan_apk(apk, expect_devctl=False)

    def test_release_scan_accepts_clean_apk(self):
        apk = fake_apk(self.dir / "prod.apk",
                       "Lcom/example/Player;",
                       "com.example.PLAY")
        result = RELEASE_CHECK.scan_apk(apk, expect_devctl=False)
        self.assertEqual(result["qaReceiverPresent"] if "qaReceiverPresent" in result else 0, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
