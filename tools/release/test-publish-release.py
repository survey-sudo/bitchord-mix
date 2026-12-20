#!/usr/bin/env python3
"""Fixture tests for tools/release/publish-release.sh and optional quality reports.

Local only: no network, no Gradle, no real gh. Uses stubbed audit-apk.sh and gh.
"""
import hashlib
import json
import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
PUBLISH = HERE / "publish-release.sh"
GATES = HERE / "release-gates.sh"

RESULTS = []


def record(name, ok, detail=""):
    RESULTS.append((name, ok, detail))
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  [{detail}]" if detail and not ok else ""), flush=True)


def run(cmd, cwd=None, env=None):
    merged = os.environ.copy()
    for k in ("GITHUB_OUTPUT", "GITHUB_STEP_SUMMARY", "GH_TOKEN", "GITHUB_REPOSITORY"):
        merged.pop(k, None)
    if env:
        merged.update(env)
    return subprocess.run(cmd, cwd=cwd, env=merged, capture_output=True, text=True)


def make_exe(path: Path, body: str):
    path.write_text(body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR)


def make_fixture(root: Path, version_name="1.11.1-mix+70", version_code=165,
                 apk_name="app-prod-arm64-v8a-release.apk", apk_bytes=b"PK\x03\x04dummy-apk",
                 audit_rc=0, existing_tags=(), releases_json=None, quality=False):
    root.mkdir(parents=True, exist_ok=True)
    (root / "build.gradle.kts").write_text(
        f'extra["bitchordVersionCode"] = {version_code}\n'
        f'extra["bitchordVersionName"] = "{version_name}"\n',
        encoding="utf-8",
    )
    (root / "CHANGELOG.md").write_text(
        f"# Changelog\n\n## {version_name} (vc{version_code} / AE 4)\n\n"
        "- Long blends for wide tempo gaps.\n\n"
        "## 1.11.1-mix+69 (vc164 / AE 4)\n\n- Older entry.\n",
        encoding="utf-8",
    )
    (root / "app/src/main/assets").mkdir(parents=True, exist_ok=True)
    (root / "app/src/main/assets/models.json").write_text('{"models":[]}\n', encoding="utf-8")
    apk_dir = root / "app/build/outputs/apk/prod/release"
    apk_dir.mkdir(parents=True, exist_ok=True)
    if apk_name:
        (apk_dir / apk_name).write_bytes(apk_bytes)
    if quality:
        qdir = root / "docs/quality"
        qdir.mkdir(parents=True, exist_ok=True)
        (qdir / "ci-mixq.html").write_text("<html>ok</html>\n", encoding="utf-8")

    # Stub audit-apk.sh that rejects --structural-only and checks expected env.
    audit = root / "audit-stub.sh"
    audit_log = root / "audit.log"
    make_exe(audit, f"""#!/usr/bin/env bash
set -euo pipefail
for a in "$@"; do
  if [ "$a" = "--structural-only" ]; then exit 9; fi
done
printf '%s|%s|%s\\n' "${{AUDIT_EXPECTED_VERSION_NAME:-}}" "${{AUDIT_EXPECTED_VERSION_CODE:-}}" "$1" >> "{audit_log}"
exit {audit_rc}
""")

    # Stub gh recording calls and serving configured release state.
    bin_dir = root / ".bin"
    bin_dir.mkdir(exist_ok=True)
    gh_log = root / "gh.log"
    releases_file = root / "releases.json"
    releases_file.write_text(json.dumps(releases_json if releases_json is not None else []), encoding="utf-8")
    tags_file = root / "tags.txt"
    tags_file.write_text("\n".join(existing_tags) + ("\n" if existing_tags else ""), encoding="utf-8")
    make_exe(bin_dir / "gh", f"""#!/usr/bin/env python3
import sys, pathlib
args = sys.argv[1:]
with open("{gh_log}", "a", encoding="utf-8") as f:
    f.write(" ".join(args) + "\\n")
    if "--notes-file" in args:
        nf = args[args.index("--notes-file") + 1]
        f.write("---NOTES---\\n" + pathlib.Path(nf).read_text(encoding="utf-8") + "---END---\\n")
if args[:2] == ["release", "view"]:
    tag = args[2]
    tags = pathlib.Path("{tags_file}").read_text(encoding="utf-8").splitlines()
    sys.exit(0 if tag in tags else 1)
if args[0] == "api":
    print(pathlib.Path("{releases_file}").read_text(encoding="utf-8"))
    sys.exit(0)
if args[:2] == ["release", "create"]:
    sys.exit(0)
sys.exit(2)
""")

    env = {
        "REPO_ROOT": str(root),
        "BUILD_GRADLE": str(root / "build.gradle.kts"),
        "CHANGELOG": str(root / "CHANGELOG.md"),
        "AUDIT_SCRIPT": str(audit),
        "MODELS_JSON": str(root / "app/src/main/assets/models.json"),
        "REPO": "survey-sudo/bitchord-mix",
        "TARGET_SHA": "0123456789abcdef0123456789abcdef01234567",
        "SOURCE_BRANCH": "claude/vc165-long-blends",
        "CI_RUN_URL": "https://example.invalid/run/1",
        "PATH": f"{bin_dir}:{os.environ['PATH']}",
        "GH_TOKEN": "stub",
        "GITHUB_STEP_SUMMARY": str(root / "summary.md"),
    }
    if quality:
        env["QUALITY_HTML"] = str(root / "docs/quality/ci-mixq.html")
    return env, audit_log, gh_log


def main():
    p = run(["bash", "-n", str(PUBLISH)])
    record("bash -n publish-release.sh", p.returncode == 0, p.stderr)

    with tempfile.TemporaryDirectory(prefix="pub-rel-") as tmp_s:
        tmp = Path(tmp_s)

        # 1. Happy path stable release with changelog, models.json, quality HTML
        apk_bytes = b"PK\x03\x04release-165"
        expected_sha = hashlib.sha256(apk_bytes).hexdigest()
        env, audit_log, gh_log = make_fixture(
            tmp / "happy",
            apk_bytes=apk_bytes,
            releases_json=[{
                "draft": False, "prerelease": False,
                "assets": [{"state": "uploaded", "name": "bitchord-1.11.1-mix+68-vc163-arm64-v8a.apk"}],
            }],
            quality=True,
        )
        env["EXPECTED_APK_SHA256"] = expected_sha
        proc = run(["bash", str(PUBLISH)], env=env)
        gh_text = gh_log.read_text() if gh_log.exists() else ""
        audit_text = audit_log.read_text() if audit_log.exists() else ""
        record("happy path audits with exact version & publishes --latest",
               proc.returncode == 0
               and "1.11.1-mix+70|165|" in audit_text
               and "release create ae3-1.11.1-mix70 " in gh_text
               and "bitchord-1.11.1-mix+70-vc165-arm64-v8a.apk" in gh_text
               and "models.json" in gh_text
               and "ci-mixq.html" in gh_text
               and "--latest" in gh_text
               and "--prerelease" not in gh_text
               and "Long blends for wide tempo gaps." in gh_text
               and expected_sha in gh_text,
               f"rc={proc.returncode} stderr={proc.stderr} gh={gh_text}")

        # 2. Prerelease version uses --prerelease, never --latest
        env, _, gh_log = make_fixture(tmp / "pre", version_name="1.11.1-mix+71-beta1", version_code=166)
        proc = run(["bash", str(PUBLISH)], env=env)
        gh_text = gh_log.read_text() if gh_log.exists() else ""
        record("prerelease publishes with --prerelease and not --latest",
               proc.returncode == 0
               and "release create ae3-1.11.1-mix71-beta1 " in gh_text
               and "--prerelease" in gh_text
               and "--latest" not in gh_text,
               f"rc={proc.returncode} stderr={proc.stderr} gh={gh_text}")

        # 3. Existing tag is skipped idempotently
        env, audit_log, gh_log = make_fixture(tmp / "exists", existing_tags=("ae3-1.11.1-mix70",))
        proc = run(["bash", str(PUBLISH)], env=env)
        gh_text = gh_log.read_text() if gh_log.exists() else ""
        record("existing tag skips cleanly without calling release create",
               proc.returncode == 0 and "release create" not in gh_text and not audit_log.exists(),
               f"rc={proc.returncode} stderr={proc.stderr} gh={gh_text}")

        # 4. Older versionCode does not downgrade Latest
        env, audit_log, gh_log = make_fixture(
            tmp / "older", version_name="1.11.1-mix+69", version_code=164,
            releases_json=[{
                "draft": False, "prerelease": False,
                "assets": [{"state": "uploaded", "name": "bitchord-1.11.1-mix+70-vc165-arm64-v8a.apk"}],
            }],
        )
        proc = run(["bash", str(PUBLISH)], env=env)
        gh_text = gh_log.read_text() if gh_log.exists() else ""
        record("older versionCode skips cleanly without downgrading Latest",
               proc.returncode == 0 and "release create" not in gh_text and not audit_log.exists(),
               f"rc={proc.returncode} stderr={proc.stderr} gh={gh_text}")

        # 5. Audit failure aborts before gh release create
        env, _, gh_log = make_fixture(tmp / "audit-fail", audit_rc=1)
        proc = run(["bash", str(PUBLISH)], env=env)
        gh_text = gh_log.read_text() if gh_log.exists() else ""
        record("audit failure blocks publish",
               proc.returncode != 0 and "release create" not in gh_text,
               f"rc={proc.returncode} gh={gh_text}")

        # 6. Tampered EXPECTED_APK_SHA256 aborts before audit and publish
        env, audit_log, gh_log = make_fixture(tmp / "bad-sha")
        env["EXPECTED_APK_SHA256"] = "0" * 64
        proc = run(["bash", str(PUBLISH)], env=env)
        record("bad EXPECTED_APK_SHA256 fails before audit/gh",
               proc.returncode != 0 and not audit_log.exists() and not gh_log.exists(),
               f"rc={proc.returncode} stderr={proc.stderr}")

        # 7. Unsigned / zero / two APKs rejected
        env, _, gh_log = make_fixture(tmp / "unsigned", apk_name="app-prod-unsigned.apk")
        proc = run(["bash", str(PUBLISH)], env=env)
        record("unsigned APK rejected", proc.returncode != 0 and not gh_log.exists(), f"rc={proc.returncode}")

        env, _, gh_log = make_fixture(tmp / "zero", apk_name=None)
        proc = run(["bash", str(PUBLISH)], env=env)
        record("zero APKs rejected", proc.returncode != 0 and not gh_log.exists(), f"rc={proc.returncode}")

        env, _, gh_log = make_fixture(tmp / "two")
        (tmp / "two/app/build/outputs/apk/prod/release/second.apk").write_bytes(b"other")
        proc = run(["bash", str(PUBLISH)], env=env)
        record("two APKs rejected", proc.returncode != 0 and not gh_log.exists(), f"rc={proc.returncode}")

        # 8. release-gates.sh QUALITY_REPORT_OPTIONAL=1 allows missing report, rejects symlink/empty
        fx_opt = tmp / "opt-missing"
        fx_opt.mkdir()
        (fx_opt / "build.gradle.kts").write_text(
            'extra["bitchordVersionCode"] = 165\nextra["bitchordVersionName"] = "1.11.1-mix+70"\n',
            encoding="utf-8",
        )
        strict = run(["bash", str(GATES), "require-quality"], env={"REPO_ROOT": str(fx_opt)})
        opt = run(["bash", str(GATES), "require-quality"],
                  env={"REPO_ROOT": str(fx_opt), "QUALITY_REPORT_OPTIONAL": "1"})
        record("require-quality strict fails when missing, optional succeeds cleanly",
               strict.returncode != 0 and opt.returncode == 0 and "quality_html=\n" in opt.stdout,
               f"strict={strict.returncode} opt={opt.returncode} out={opt.stdout!r}")

        qdir = fx_opt / "docs/quality"
        qdir.mkdir(parents=True)
        (qdir / "AE3-mix+70.html").write_bytes(b"")
        opt_empty = run(["bash", str(GATES), "require-quality"],
                        env={"REPO_ROOT": str(fx_opt), "QUALITY_REPORT_OPTIONAL": "1"})
        record("require-quality optional still rejects empty report", opt_empty.returncode != 0,
               f"rc={opt_empty.returncode}")

    passed = sum(1 for _, ok, _ in RESULTS if ok)
    total = len(RESULTS)
    print(f"\n{passed}/{total} cases passed", flush=True)
    return 0 if passed == total else 1


if __name__ == "__main__":
    raise SystemExit(main())
