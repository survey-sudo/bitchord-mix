#!/usr/bin/env python3
"""Regression fixtures for the APK ELF PT_LOAD alignment predicate,
the base_apk ORT SHA-256 pins, and the npu_qnn_feature_split profile."""

from __future__ import annotations

import hashlib
import json
import os
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
AUDIT = ROOT / "tools" / "audit-apk.sh"
JNI_PIN = "8aaa915aef02d237b45a5d13a6745e95eed7713a957a4ebc88242aacaafbfc2c"


def elf64(alignments: list[int]) -> bytes:
    header = bytearray(64 + 56 * len(alignments))
    header[:4] = b"\x7fELF"
    header[4:6] = bytes((2, 1))
    struct.pack_into("<Q", header, 32, 64)
    struct.pack_into("<HH", header, 54, 56, len(alignments))
    for index, alignment in enumerate(alignments):
        offset = 64 + index * 56
        struct.pack_into("<I", header, offset, 1)
        struct.pack_into("<Q", header, offset + 48, alignment)
    return bytes(header)


def make_zip(path: Path, payload: bytes, extra_libs: tuple[str, ...] = ()) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("lib/arm64-v8a/libonnxruntime.so", payload + b"x" * (34208672 - len(payload)))
        jni_payload = (payload + b"\0" * max(0, 92064 - len(payload))) if payload.startswith(b"\x7fELF") else b"j" * 92064
        archive.writestr("lib/arm64-v8a/libonnxruntime4j_jni.so", jni_payload)
        for name in (
            "analysis",
            "audio",
            "loopmix",
            "stretch",
            "stem",
            "mel",
            "vocal",
        ):
            archive.writestr(f"lib/arm64-v8a/libbitchord_{name}.so", payload)
        for lib in extra_libs:
            archive.writestr(lib, payload)
        archive.writestr("assets/nirovi_int8.ort", b"n" * 7948784, compress_type=zipfile.ZIP_DEFLATED)
        archive.writestr("assets/syvenu.ort", b"s" * 2349304, compress_type=zipfile.ZIP_DEFLATED)
        archive.writestr("assets/sections_int8.ort", b"p" * 3357712, compress_type=zipfile.ZIP_DEFLATED)
        archive.writestr("assets/models.json", b"{}")
        for index in range(28):
            archive.writestr(f"assets/recipes/r{index:02d}.json", b"{}")


def run_case(
    temp: Path,
    name: str,
    payload: bytes,
    readelf_output: str | None,
    force_python: bool,
    extra_libs: tuple[str, ...] = (),
    jni_sha: str = JNI_PIN,
) -> tuple[int, str]:
    apk = temp / f"{name}.apk"
    make_zip(apk, payload, extra_libs)
    fake_bin = temp / f"bin-{name}"
    fake_bin.mkdir()
    if readelf_output is not None:
        (fake_bin / "readelf").write_text(
            "#!/bin/sh\nprintf '%s\\n' \"$FAKE_READELF\"\n", encoding="utf-8"
        )
        (fake_bin / "readelf").chmod(0o755)
    # Force the structural script to use its explicit Python parser. For the
    # readelf fixtures, the fake tool stands in for a real tool's output.
    env = os.environ.copy()
    # Hermetic SDK: with no build-tools present, identity/signature/zipalign
    # degrade to structural-only WARNs instead of failing on the fake zips.
    env["ANDROID_HOME"] = str(temp / "no-sdk")
    env.pop("ANDROID_SDK_ROOT", None)
    env["PATH"] = f"{fake_bin}:{env['PATH']}" if readelf_output is not None else env["PATH"]
    env["FAKE_READELF"] = readelf_output or ""
    env["AUDIT_TEST_JNI_SHA"] = jni_sha
    if force_python:
        env["AUDIT_FORCE_PYTHON_ELF"] = "1"
    else:
        env.pop("AUDIT_FORCE_PYTHON_ELF", None)
    # The audit checks pinned hashes; replace only sha256sum in this isolated
    # process so fixtures stay tiny and deterministic.
    (fake_bin / "sha256sum").write_text(
        "#!/bin/sh\ncase \"$1\" in\n"
        "*bitchord-ort-asset*) "
        "c=0; [ -f \"$SHA_STATE\" ] && c=$(cat \"$SHA_STATE\"); "
        "echo $((c + 1)) > \"$SHA_STATE\"; "
        "case \"$c\" in "
        "0) n=\"7454d98ab6a88c0b7fe5e91c556b4766ebfabfe3d31ebd61187a033fed489387\";; "
        "1) n=\"1866a5955ed6b0e80f807cb49f56af530121064b8ea5322026566126eb3cd4f3\";; "
        "*) n=\"4012ef53cfbd1815f32805cb061c38c234d91cea7466aca5fdf98f8163bc799f\";; "
        "esac;;\n"
        "*bitchord-ort-core*) n=\"fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f\";;\n"
        f"*bitchord-ort-jni*) n=\"${{AUDIT_TEST_JNI_SHA:-{JNI_PIN}}}\";;\n"
        "*) n=fixture;;\nesac\nprintf '%s  %s\\n' \"$n\" \"$1\"\n",
        encoding="utf-8",
    )
    (fake_bin / "sha256sum").chmod(0o755)
    env["PATH"] = f"{fake_bin}:{env['PATH']}"
    env["SHA_STATE"] = str(temp / f"sha-state-{name}")
    result = subprocess.run(
        ["bash", str(AUDIT), "--structural-only", str(apk)],
        cwd=ROOT,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        check=False,
    )
    return result.returncode, result.stdout


def split_payloads(names: tuple[str, ...], alignments: tuple[int, ...] = (0x4000,)) -> dict[str, bytes]:
    payload = elf64(list(alignments))
    return {f"lib/arm64-v8a/{name}": payload for name in names}


def pin_mutator(path: str, sha):
    def mutate(split: dict, payloads: dict[str, bytes]) -> None:
        for entry in split["allowed_libs"]:
            if entry["path"] == path:
                entry["sha256"] = sha

    return mutate


def add_lib_mutator(path: str):
    def mutate(split: dict, payloads: dict[str, bytes]) -> None:
        split["allowed_libs"].append(
            {
                "path": path,
                "bytes": len(payloads[path]),
                "sha256": hashlib.sha256(payloads[path]).hexdigest(),
            }
        )

    return mutate


def run_split_case(
    temp: Path,
    name: str,
    payloads: dict[str, bytes],
    mutator=None,
    profile_first: bool = False,
) -> tuple[int, str]:
    apk = temp / f"split-{name}.apk"
    with zipfile.ZipFile(apk, "w") as archive:
        for lib_path, payload in payloads.items():
            archive.writestr(lib_path, payload)
    # Real sha256sum runs for split cases: pin the fixture allowlist with
    # the payloads' actual hashes (absent libs get a format-valid pin).
    allowlist = json.loads((ROOT / "tools" / "apk-so-allowlist.json").read_text(encoding="utf-8"))
    split = allowlist["profiles"]["npu_qnn_feature_split"]
    for entry in split["allowed_libs"]:
        if entry["path"] in payloads:
            payload = payloads[entry["path"]]
            entry["sha256"] = hashlib.sha256(payload).hexdigest()
            entry["bytes"] = len(payload)
        else:
            entry["sha256"] = "0" * 64
            entry["bytes"] = None
    if mutator is not None:
        mutator(split, payloads)
    allowlist_path = temp / f"allowlist-{name}.json"
    allowlist_path.write_text(json.dumps(allowlist), encoding="utf-8")
    env = os.environ.copy()
    env["ANDROID_HOME"] = str(temp / "no-sdk")
    env.pop("ANDROID_SDK_ROOT", None)
    env["AUDIT_FORCE_PYTHON_ELF"] = "1"
    argv = ["bash", str(AUDIT)]
    profile_args = ["--profile", "npu_qnn_feature_split", "--allowlist", str(allowlist_path)]
    if profile_first:
        argv += profile_args + ["--structural-only"]
    else:
        argv += ["--structural-only"] + profile_args
    argv.append(str(apk))
    result = subprocess.run(
        argv,
        cwd=ROOT,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        check=False,
    )
    return result.returncode, result.stdout


def main() -> None:
    checks = 0

    def expect(condition: bool, label: str, output: str = "") -> None:
        nonlocal checks
        checks += 1
        assert condition, f"{label}\n--- audit output ---\n{output}"

    cases = {
        "all-good": ([0x4000, 0x8000], 3),
        "mixed": ([0x4000, 0x1000], 1),
        "all-bad": ([0x1000, 0x1000], 1),
        "zero-load": ([], 1),
        "malformed": (None, 1),
    }
    good_libs = ("libonnxruntime_providers_qnn.so", "libQnnHtp.so", "libQnnHtpV73Skel.so")
    with tempfile.TemporaryDirectory(prefix="audit-apk-test-") as directory:
        temp = Path(directory)
        for force_python in (False, True):
            for name, (alignments, expected) in cases.items():
                if force_python:
                    payload = elf64(alignments or []) if alignments is not None else b"not-elf"
                    readelf_output = None
                else:
                    payload = b"fixture"
                    readelf_output = (
                        "\n".join(f"  LOAD 0 0 0 0 0 0 0 0 0x{alignment:x}" for alignment in alignments)
                        if alignments is not None
                        else "  LOAD 0 0 0 0 0 0 0 0 malformed"
                    )
                got, out = run_case(temp, f"{name}-{'py' if force_python else 'tool'}", payload, readelf_output, force_python)
                expect(got == expected, f"{name} force_python={force_python}: expected {expected}, got {got}", out)
        got, out = run_case(
            temp,
            "accelerator-lib",
            elf64([0x4000, 0x8000]),
            None,
            True,
            extra_libs=(
                "lib/arm64-v8a/libneuralnetworks.so",
                "lib/arm64-v8a/libonnxruntime_providers_qnn.so",
            ),
        )
        expect(got == 1, f"accelerator-lib: expected 1, got {got}", out)

        # base_apk: a wrong libonnxruntime4j_jni.so SHA-256 must hard-fail
        # even when every other (faked-hash) check passes.
        got, out = run_case(
            temp,
            "base-jni-wrong-sha",
            elf64([0x4000, 0x8000]),
            None,
            True,
            jni_sha="0" * 64,
        )
        expect(
            got == 1 and "libonnxruntime4j_jni.so SHA-256" in out,
            f"base-jni-wrong-sha: expected 1 with JNI pin failure, got {got}",
            out,
        )

        # npu_qnn_feature_split: pinned, 16 KiB-aligned QNN fixture passes.
        got, out = run_split_case(temp, "pinned-good", split_payloads(good_libs), profile_first=True)
        expect(
            got == 3 and "matches its npu_qnn_feature_split pin" in out,
            f"split pinned-good: expected 3, got {got}",
            out,
        )
        # Unlisted .so (no allowlist entry at all) hard-fails.
        payloads = split_payloads(good_libs + ("libFoo.so",))
        got, out = run_split_case(temp, "unpinned-extra", payloads)
        expect(
            got == 1 and "not in npu_qnn_feature_split allowed_libs" in out,
            f"split unpinned-extra: expected 1, got {got}",
            out,
        )
        # Null pin on a shipped .so hard-fails (fail closed, no wildcard).
        got, out = run_split_case(
            temp,
            "unset-pin",
            split_payloads(good_libs),
            mutator=pin_mutator("lib/arm64-v8a/libQnnHtp.so", None),
        )
        expect(
            got == 1 and "null/unset/placeholder" in out,
            f"split unset-pin: expected 1, got {got}",
            out,
        )
        # Placeholder string pin on a shipped .so hard-fails the same way.
        got, out = run_split_case(
            temp,
            "placeholder-pin",
            split_payloads(good_libs),
            mutator=pin_mutator("lib/arm64-v8a/libQnnHtp.so", "PIN_ME_LATER"),
        )
        expect(
            got == 1 and "null/unset/placeholder" in out,
            f"split placeholder-pin: expected 1, got {got}",
            out,
        )
        # A well-formed but wrong SHA-256 hard-fails against the pin.
        got, out = run_split_case(
            temp,
            "wrong-sha",
            split_payloads(good_libs),
            mutator=pin_mutator("lib/arm64-v8a/libQnnHtp.so", "1" * 64),
        )
        expect(
            got == 1 and "expected pinned" in out,
            f"split wrong-sha: expected 1, got {got}",
            out,
        )
        # Forbidden vendor stacks hard-fail even if an allowlist entry
        # (with a correct pin) is present for them.
        for label, lib_name in (
            ("snpe", "libSNPE.so"),
            ("hta", "libhta.so"),
            ("nnapi", "libneuralnetworks.so"),
        ):
            lib_path = f"lib/arm64-v8a/{lib_name}"
            got, out = run_split_case(
                temp,
                f"forbidden-{label}",
                split_payloads(good_libs + (lib_name,)),
                mutator=add_lib_mutator(lib_path),
            )
            expect(
                got == 1 and "forbidden .so in npu_qnn_feature_split" in out,
                f"split forbidden-{label}: expected 1, got {got}",
                out,
            )
        # Correct pins do not rescue sub-16 KiB ELF PT_LOAD alignment.
        got, out = run_split_case(
            temp,
            "align-4k",
            split_payloads(good_libs, alignments=(0x1000,)),
        )
        expect(
            got == 1 and "PT_LOAD" in out,
            f"split align-4k: expected 1, got {got}",
            out,
        )
    print(f"ok: audit-apk ELF, base_apk pins and npu_qnn_feature_split fixtures ({checks}/{checks})")


if __name__ == "__main__":
    main()
