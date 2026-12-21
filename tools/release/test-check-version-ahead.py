#!/usr/bin/env python3
"""Fixture tests for tools/release/check-version-ahead.sh.

Local only: no network, no Gradle, no real gh. Uses a stub `gh` on PATH.
"""
import json
import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "check-version-ahead.sh"

RESULTS = []


def record(name, ok, detail=""):
    RESULTS.append((name, ok, detail))
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  [{detail}]" if detail and not ok else ""), flush=True)


def make_fixture(root: Path, version_name="1.11.1-mix+73", version_code=168,
                 latest=None, latest_rc=0, latest_stderr="", raw_stdout=None):
    root.mkdir(parents=True, exist_ok=True)
    (root / "build.gradle.kts").write_text(
        f'extra["bitchordVersionCode"] = {version_code}\n'
        f'extra["bitchordVersionName"] = "{version_name}"\n',
        encoding="utf-8",
    )
    bin_dir = root / ".bin"
    bin_dir.mkdir(exist_ok=True)
    payload_file = root / "latest.json"
    if raw_stdout is not None:
        payload_file.write_text(raw_stdout, encoding="utf-8")
    elif latest is not None:
        payload_file.write_text(json.dumps(latest), encoding="utf-8")
    gh = bin_dir / "gh"
    gh.write_text(
        "#!/usr/bin/env bash\n"
        'if [ "$1" = "api" ]; then\n'
        f'  cat "{payload_file}" 2>/dev/null || true\n'
        f'  printf "%s" "{latest_stderr}" >&2\n'
        f"  exit {latest_rc}\n"
        "fi\n"
        "exit 2\n",
        encoding="utf-8",
    )
    gh.chmod(gh.stat().st_mode | stat.S_IXUSR)
    env = os.environ.copy()
    for k in ("GITHUB_OUTPUT", "GITHUB_STEP_SUMMARY", "GITHUB_REPOSITORY"):
        env.pop(k, None)
    env.update({
        "REPO_ROOT": str(root),
        "BUILD_GRADLE": str(root / "build.gradle.kts"),
        "REPO": "survey-sudo/bitchord-mix",
        "GH_TOKEN": "stub",
        "PATH": f"{bin_dir}:{os.environ['PATH']}",
    })
    return env


def release(tag, name, asset):
    return {
        "tag_name": tag,
        "name": name,
        "draft": False,
        "prerelease": False,
        "assets": [{"name": asset, "state": "uploaded"}],
    }


def main():
    p = subprocess.run(["bash", "-n", str(SCRIPT)], capture_output=True, text=True)
    record("bash -n check-version-ahead.sh", p.returncode == 0, p.stderr)

    with tempfile.TemporaryDirectory(prefix="ver-guard-") as tmp_s:
        tmp = Path(tmp_s)

        latest_167 = release(
            "ae3-1.11.1-mix72", "BitChord 1.11.1-mix+72 (vc167)",
            "bitchord-1.11.1-mix+72-vc167-arm64-v8a.apk",
        )

        # 1. Ours strictly ahead of latest -> pass
        env = make_fixture(tmp / "ahead", latest=latest_167)
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("ahead of latest passes",
               proc.returncode == 0 and "version guard ok" in proc.stdout,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 2. Tonight's downgrade: latest vc167/mix72, ours vc166/mix71 -> fail
        env = make_fixture(
            tmp / "downgrade", version_name="1.11.1-mix+71", version_code=166, latest=latest_167,
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("downgrade (vc166/mix71 vs latest vc167/mix72) fails closed",
               proc.returncode != 0
               and "not ahead" in proc.stderr
               and "versionCode=166" in proc.stderr
               and "versionCode=167" in proc.stderr
               and "bumpMix" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 3. Equal to latest and exact same tag -> idempotent rebuild passes
        latest_168 = release(
            "ae3-1.11.1-mix73", "BitChord 1.11.1-mix+73 (vc168)",
            "bitchord-1.11.1-mix+73-vc168-arm64-v8a.apk",
        )
        env = make_fixture(tmp / "same", latest=latest_168)
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("equal version on the already-latest tag passes as idempotent rebuild",
               proc.returncode == 0 and "idempotent rebuild" in proc.stdout,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 4. Equal versionCode but older mix+N -> fail
        latest_mix74 = release(
            "ae3-1.11.1-mix74", "BitChord 1.11.1-mix+74 (vc168)",
            "bitchord-1.11.1-mix+74-vc168-arm64-v8a.apk",
        )
        env = make_fixture(tmp / "older-mix", latest=latest_mix74)
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("same versionCode but lower mix+N fails",
               proc.returncode != 0 and "not ahead" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 5. versionCode ahead but mix+N not ahead (mismatched bump) -> fail
        env = make_fixture(
            tmp / "mismatch", version_name="1.11.1-mix+72", version_code=169, latest=latest_167,
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("versionCode ahead but mix+N equal fails (both must move together)",
               proc.returncode != 0 and "not ahead" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 6. No published releases yet (404) -> pass
        env = make_fixture(
            tmp / "none", latest_rc=1,
            raw_stdout='{"message":"Not Found"}',
            latest_stderr='gh: Not Found (HTTP 404)',
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("no published release yet (404) passes",
               proc.returncode == 0 and "No published release" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 7. API error other than 404 -> fail closed
        env = make_fixture(
            tmp / "api-err", latest_rc=1, raw_stdout="",
            latest_stderr='gh: Bad credentials (HTTP 401)',
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("non-404 API error fails closed",
               proc.returncode != 0 and "fail closed" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 8. Latest release with unparseable version -> fail closed
        env = make_fixture(
            tmp / "unparseable",
            latest={"tag_name": "weird", "name": "weird", "assets": [{"name": "foo.zip", "state": "uploaded"}]},
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("unparseable latest release fails closed",
               proc.returncode != 0 and "cannot parse" in proc.stderr,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

        # 9. Fallback parsing from tag/name when asset has no -vc suffix
        env = make_fixture(
            tmp / "fallback",
            latest={"tag_name": "ae3-1.11.1-mix72", "name": "BitChord 1.11.1-mix+72 (vc167)",
                    "assets": [{"name": "bitchord-1.11.1-mix+72-arm64-v8a.apk", "state": "uploaded"}]},
        )
        proc = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        record("fallback parses mix/versionCode from tag and release name",
               proc.returncode == 0 and "version guard ok" in proc.stdout,
               f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

    passed = sum(1 for _, ok, _ in RESULTS if ok)
    total = len(RESULTS)
    print(f"\n{passed}/{total} cases passed", flush=True)
    return 0 if passed == total else 1


if __name__ == "__main__":
    raise SystemExit(main())
