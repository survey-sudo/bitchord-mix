#!/usr/bin/env python3
import base64
import contextlib
import hashlib
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import check_release
import devctl


class HostProtocolTest(unittest.TestCase):
    def test_relay_environment_and_serial_are_honoured(self):
        with patch.dict('os.environ', {'ADB': 'adb-test', 'ANDROID_SERIAL': 'm6-relay', 'ADB_SERVER_SOCKET': 'tcp:relay:5037'}):
            self.assertEqual(['adb-test', '-s', 'm6-relay'], devctl.adb_args())
            with patch('subprocess.run') as run:
                run.return_value.returncode = 0
                run.return_value.stdout = b'Row: 0 json={"ok":true,"result":{}}\n'
                devctl.rpc(devctl.parser().parse_args(['search', 'A & B; $(touch BAD) "雪"']))
                command = run.call_args.args[0]
                self.assertEqual(['adb-test', '-s', 'm6-relay', 'shell', 'content', 'query', '--uri'], command[:7])
                encoded = command[-1].strip("'").split('request=')[1]
                request = json.loads(base64.urlsafe_b64decode(encoded + '=' * (-len(encoded) % 4)))
                self.assertEqual('A & B; $(touch BAD) "雪"', request['query'])
                self.assertNotIn('touch BAD', command[-1])

    def test_each_action_encodes_protocol_and_returns_json(self):
        commands = [['configure', '--automix', 'on', '--energy', 'auto'], ['configure', '--energy', '85'], ['configure', '--speed', '1.25', '--skip-silence', 'on'], ['shuffle', 'on'], ['queue-remove', '1'],
                    ['queue-stream', 'dQw4w9WgXcQ', '--title', 'T', '--mode', 'replace'], ['search', 'LIMBO'], ['pair', 'content://a/1', 'content://a/2'], ['next', 'a'], ['play'], ['pause'],
                    ['seek', '22'], ['seek-before', '10', '--plan-id', 'p'], ['status'], ['plan'], ['scores'],
                    ['log', '--limit', '99'], ['candidates'], ['override', '--rank', '2', '--plan-id', 'p'],
                    ['override', '--recipe', 'C2', '--plan-id', 'p'], ['override', '--technique', 'DROP_SWAP', '--plan-id', 'p'],
                    ['capture'], ['export'], ['reset-taste']]
        for command in commands:
            calls = []
            def adb(args, cmd, binary=False):
                calls.append(cmd)
                return 'Row: 0 json={"ok":true,"result":{}}\n'
            with self.subTest(command=command), patch.object(devctl, 'run_adb', side_effect=adb):
                reply = devctl.rpc(devctl.parser().parse_args(command))
                self.assertTrue(reply['ok'])
                payload = calls[-1][-1].strip("'").split('request=')[1]
                request = json.loads(base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4)))
                self.assertEqual(command[0], request['action'])
                self.assertEqual(1, len(calls))

    def test_export_uses_run_as_and_verifies_hash(self):
        content = b'RIFF real capture bytes'
        reply = {'ok': True, 'result': {'path': '/data/user/0/com.dev.bitchord/files/devctl-exports/a.wav',
                 'bytes': len(content), 'sha256': hashlib.sha256(content).hexdigest()}}
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp, 'transition.wav')
            with patch.object(devctl, 'run_adb', side_effect=['Row: 0 json=' + json.dumps(reply), content]) as adb:
                result = devctl.rpc(devctl.parser().parse_args(['capture', '--output', str(output)]))
            self.assertEqual(content, output.read_bytes())
            self.assertEqual(str(output), result['result']['hostPath'])
            self.assertEqual(['exec-out', 'run-as', 'com.dev.bitchord', 'cat', reply['result']['path']], adb.call_args.args[1])
            with patch.object(devctl, 'run_adb', side_effect=['Row: 0 json=' + json.dumps(reply), b'bad']):
                with self.assertRaisesRegex(RuntimeError, 'SHA-256'):
                    devctl.rpc(devctl.parser().parse_args(['capture', '--output', str(output)]))

    def test_errors_never_look_like_success(self):
        args = devctl.parser().parse_args(['status'])
        with patch.object(devctl, 'run_adb', return_value='Error while accessing provider'):
            with self.assertRaisesRegex(RuntimeError, 'No DEVCTL JSON'):
                devctl.rpc(args)
        with patch.object(devctl, 'run_adb', return_value='Row: 0 json={"ok":false,"error":"not_ready"}'):
            self.assertFalse(devctl.rpc(args)['ok'])
        with patch.object(devctl, 'rpc', side_effect=RuntimeError('adb offline')), patch('sys.argv', ['devctl', 'status']), contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(1, devctl.main())
            self.assertEqual('adb offline', json.loads(out.getvalue())['message'])

    def test_invalid_package_and_nan_cannot_reach_adb(self):
        for command in [['--package', 'x;touch BAD', 'status'], ['seek', 'nan']]:
            with patch.object(devctl, 'run_adb') as adb, self.assertRaises(ValueError):
                devctl.rpc(devctl.parser().parse_args(command))
            adb.assert_not_called()


def tiny_dex(class_name):
    # A minimal DEX class_def/string table for the artifact scanner (checksum is not read).
    data = bytearray(152)
    data[:8] = b'dex\n035\0'
    struct.pack_into('<II', data, 56, 1, 112)
    struct.pack_into('<II', data, 64, 1, 116)
    struct.pack_into('<II', data, 96, 1, 120)
    struct.pack_into('<I', data, 112, 152)
    data += bytes([len(class_name)]) + class_name.encode() + b'\0'
    return bytes(data)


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


class ReleaseScannerTest(unittest.TestCase):
    def test_scans_definitions_not_just_arbitrary_strings(self):
        self.assertEqual(['Lcom/music/Player;'], list(check_release.dex_classes(tiny_dex('Lcom/music/Player;'))))

    def test_release_exclusion_and_debug_positive_control(self):
        with tempfile.TemporaryDirectory() as tmp:
            def apk(name, cls, manifest):
                p = Path(tmp, name)
                with zipfile.ZipFile(p, 'w') as z:
                    z.writestr('classes.dex', tiny_dex(cls))
                    z.writestr('AndroidManifest.xml', manifest)
                return p
            release = apk('release.apk', 'Lcom/music/Player;', b'manifest')
            debug = apk('debug.apk', 'Lcom/music/bitchord/devctl/DevctlProvider;', b'com.dev.bitchord.devctl')
            self.assertFalse(check_release.scan_apk(release)['manifestContainsDevctl'])
            self.assertTrue(check_release.scan_apk(debug, True)['manifestContainsDevctl'])
            with self.assertRaises(ValueError): check_release.scan_apk(debug)
            hidden = apk('hidden.apk', 'Lcom/music/bitchord/devctl/DevctlCommands;', b'manifest')
            with self.assertRaises(ValueError): check_release.scan_apk(hidden)
            manifest_only = apk('manifest.apk', 'Lcom/music/Player;', 'devctl'.encode('utf-16le'))
            with self.assertRaises(ValueError): check_release.scan_apk(manifest_only)

    def test_love_card_qa_absent_from_release_and_dev(self):
        with tempfile.TemporaryDirectory() as tmp:
            def apk(name, classes, manifest):
                p = Path(tmp, name)
                with zipfile.ZipFile(p, 'w') as z:
                    z.writestr('classes.dex', tiny_dex_multi(classes))
                    z.writestr('AndroidManifest.xml', manifest)
                return p
            love_class = 'Lcom/music/bitchord/qa/LoveCardQa;'
            provider = 'Lcom/music/bitchord/devctl/DevctlProvider;'
            clean = apk('clean.apk', ['Lcom/music/Player;'], b'manifest')
            result = check_release.scan_apk(clean)
            self.assertEqual([], result['loveCardQaClasses'])
            self.assertFalse(result['manifestContainsLoveCard'])
            with self.assertRaises(ValueError):
                check_release.scan_apk(apk('love-class.apk', [love_class], b'manifest'))
            with self.assertRaises(ValueError):
                check_release.scan_apk(apk('love-manifest.apk', ['Lcom/music/Player;'], 'com.music.bitchord.qa.LOVE_CARD'.encode('utf-16le')))
            with self.assertRaises(ValueError):
                check_release.scan_apk(apk('dev-love.apk', [provider, love_class], b'com.dev.bitchord.devctl'), True)
            clean_dev = apk('dev-clean.apk', [provider], b'com.dev.bitchord.devctl')
            self.assertEqual([], check_release.scan_apk(clean_dev, True)['loveCardQaClasses'])

    def test_rtprobe_absent_from_release_and_dev(self):
        # The QA-only RT probe must be absent from prod AND dev: class,
        # manifest action, and the JNI symbol in libbitchord_exclusive.so
        # each fail the scan on their own.
        with tempfile.TemporaryDirectory() as tmp:
            def apk(name, cls, manifest, so=b''):
                p = Path(tmp, name)
                with zipfile.ZipFile(p, 'w') as z:
                    z.writestr('classes.dex', tiny_dex(cls))
                    z.writestr('AndroidManifest.xml', manifest)
                    if so:
                        z.writestr('lib/arm64-v8a/libbitchord_exclusive.so', so)
                return p
            clean_so = apk('clean.so.apk', 'Lcom/music/Player;', b'manifest', b'\x7fELF exclusive only')
            self.assertFalse(check_release.scan_apk(clean_so)['rtProbeSymbol'])
            hidden_class = apk('rtclass.apk', 'Lcom/music/bitchord/qa/RtProbeNative;', b'manifest')
            with self.assertRaisesRegex(ValueError, 'RT-probe classes'):
                check_release.scan_apk(hidden_class)
            hidden_handler = apk('rthandler.apk', 'Lcom/music/bitchord/qa/RtProbeQa;', b'manifest')
            with self.assertRaisesRegex(ValueError, 'RT-probe classes'):
                check_release.scan_apk(hidden_handler)
            manifest_only = apk('rtmanifest.apk', 'Lcom/music/Player;', 'com.music.bitchord.qa.RT_PROBE_START'.encode('utf-16le'))
            with self.assertRaisesRegex(ValueError, 'RT_PROBE_'):
                check_release.scan_apk(manifest_only)
            symbol_only = apk('rtsymbol.apk', 'Lcom/music/Player;', b'manifest',
                              b'\x7fELF Java_com_music_bitchord_qa_RtProbeNative_start')
            with self.assertRaisesRegex(ValueError, 'JNI symbol'):
                check_release.scan_apk(symbol_only)
            # devDebug positive control must also stay RT-probe-free: a dev
            # APK carrying both the devctl provider and an RT-probe class
            # (second DEX) passes the devctl controls but fails the RT check.
            dex_rt = Path(tmp, 'devrt2.apk')
            with zipfile.ZipFile(dex_rt, 'w') as z:
                z.writestr('classes.dex', tiny_dex('Lcom/music/bitchord/devctl/DevctlProvider;'))
                z.writestr('classes2.dex', tiny_dex('Lcom/music/bitchord/qa/RtProbeQa;'))
                z.writestr('AndroidManifest.xml', b'com.dev.bitchord.devctl')
            with self.assertRaisesRegex(ValueError, 'RT-probe'):
                check_release.scan_apk(dex_rt, True)

    def test_missing_artifacts_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError): check_release.check(Path(tmp))


if __name__ == '__main__':
    unittest.main()
