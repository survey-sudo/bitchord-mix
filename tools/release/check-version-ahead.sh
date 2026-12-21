#!/usr/bin/env bash
# Fail-closed release version guard.
#
# Refuses to build or publish a release whose versionCode / mix+N is not ahead
# of the latest published GitHub Release — the exact release the in-app updater
# (AppUpdateChecker -> releases/latest) offers to installed phones.
#
# Why this exists: vc167 (1.11.1-mix+72) was published as Latest while the
# active feature branch still carried vc166 (1.11.1-mix+71). CI built and a
# phone refused the APK as a downgrade. This step reads releases/latest, parses
# its versionCode (`-vc<N>` in the APK asset, fallback tag/name) and mix+N
# (tag `ae3-...-mix<N>` / name / asset), and fails unless ours is strictly
# higher. The only non-strict pass is an idempotent rebuild of the exact release
# that is already Latest (same versionCode, same mix+N, same derived tag), which
# cannot downgrade because publish-release.sh skips an existing tag.
#
# Inputs:
#   REPO          owner/repo (default: ${GITHUB_REPOSITORY:-survey-sudo/bitchord-mix})
#   REPO_ROOT     repo root (default: git toplevel / ../..)
#   BUILD_GRADLE  build.gradle.kts (default: $REPO_ROOT/build.gradle.kts)
#   GH_TOKEN      token for `gh api` (read-only contents is enough)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="${REPO_ROOT:-$(git rev-parse --show-toplevel 2>/dev/null || (cd "$SCRIPT_DIR/../.." && pwd))}"
BUILD_GRADLE="${BUILD_GRADLE:-$REPO_ROOT/build.gradle.kts}"
REPO="${REPO:-${GITHUB_REPOSITORY:-survey-sudo/bitchord-mix}}"

note() { printf '%s\n' "$*" >&2; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[ -f "$BUILD_GRADLE" ] || die "build.gradle.kts not found: $BUILD_GRADLE"
VERSION_NAME="$(sed -n 's/.*extra\["bitchordVersionName"\][[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$BUILD_GRADLE" | sed -n '1p')"
VERSION_CODE="$(sed -n 's/.*extra\["bitchordVersionCode"\][[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$BUILD_GRADLE" | sed -n '1p')"
[ -n "$VERSION_NAME" ] || die "cannot read bitchordVersionName from $BUILD_GRADLE"
[ -n "$VERSION_CODE" ] || die "cannot read bitchordVersionCode from $BUILD_GRADLE"
case "$VERSION_CODE" in
  ''|*[!0-9]*) die "invalid bitchordVersionCode: $VERSION_CODE" ;;
esac

# Derive our tag exactly as publish-release.sh does (`-mix+N` -> `-mixN`, drop `+`).
OURS_TAG="$(python3 - "$VERSION_NAME" <<'PY'
import re, sys
version = sys.argv[1].strip()
tag_body = re.sub(r"-mix\+(\d+)", r"-mix\1", version, count=1, flags=re.IGNORECASE)
tag_body = tag_body.replace("+", "")
print(f"ae3-{tag_body}")
PY
)"

LATEST_JSON="$(mktemp "${TMPDIR:-/tmp}/bitchord-latest-release.XXXXXX")"
LATEST_ERR="$(mktemp "${TMPDIR:-/tmp}/bitchord-latest-release-err.XXXXXX")"
trap 'rm -f -- "$LATEST_JSON" "$LATEST_ERR"' EXIT

if ! gh api "repos/${REPO}/releases/latest" >"$LATEST_JSON" 2>"$LATEST_ERR"; then
  if grep -qE 'HTTP 404|Not Found' "$LATEST_ERR" "$LATEST_JSON" 2>/dev/null; then
    note "No published release on $REPO yet (releases/latest -> 404); version guard passes for $VERSION_NAME (vc$VERSION_CODE)."
    exit 0
  fi
  cat "$LATEST_ERR" >&2 || true
  die "cannot read releases/latest on $REPO; refusing to guess whether $VERSION_NAME (vc$VERSION_CODE) is ahead (fail closed)"
fi

python3 - "$VERSION_NAME" "$VERSION_CODE" "$OURS_TAG" "$LATEST_JSON" <<'PY'
import json
import re
import sys

version_name, version_code_s, ours_tag, path = sys.argv[1:5]
ours_vc = int(version_code_s)
m = re.search(r"-mix\+(\d+)", version_name, re.IGNORECASE)
if not m:
    sys.stderr.write(
        f"ERROR: bitchordVersionName '{version_name}' has no mix+N suffix; "
        "cannot compare against the latest published Release (fail closed).\n"
    )
    raise SystemExit(1)
ours_mix = int(m.group(1))

try:
    rel = json.load(open(path, "r", encoding="utf-8"))
except Exception as exc:
    sys.stderr.write(f"ERROR: releases/latest payload is not valid JSON: {exc} (fail closed)\n")
    raise SystemExit(1)

if not isinstance(rel, dict) or not rel.get("tag_name"):
    sys.stderr.write("ERROR: releases/latest payload has no tag_name (fail closed)\n")
    raise SystemExit(1)
if rel.get("draft") or rel.get("prerelease"):
    sys.stderr.write(
        "ERROR: releases/latest returned a draft/prerelease release; refusing to guess the "
        "updater-visible latest version (fail closed)\n"
    )
    raise SystemExit(1)

latest_tag = str(rel.get("tag_name") or "")
latest_name = str(rel.get("name") or "")
assets = rel.get("assets") or []

vc_candidates = []
mix_candidates = []
for asset in assets:
    if not isinstance(asset, dict):
        continue
    if asset.get("state") not in (None, "uploaded"):
        continue
    name = str(asset.get("name") or "")
    if not (name.lower().startswith("bitchord-") and name.lower().endswith(".apk")):
        continue
    mv = re.search(r"-vc(\d+)(?:[-_.]|$)", name, re.IGNORECASE)
    if mv:
        vc_candidates.append(int(mv.group(1)))
    mm = re.search(r"-mix\+(\d+)", name, re.IGNORECASE)
    if mm:
        mix_candidates.append(int(mm.group(1)))

# Fallbacks: tag/name carry mix<N> (tag ae3-1.11.1-mix72) and sometimes vc<N>.
if not vc_candidates:
    mv = re.search(r"\bvc(\d+)\b", latest_tag, re.IGNORECASE) or \
        re.search(r"\(vc(\d+)\)", latest_name, re.IGNORECASE)
    if mv:
        vc_candidates.append(int(mv.group(1)))
if not mix_candidates:
    mm = re.search(r"-mix(\d+)(?:[-_.]|$)", latest_tag, re.IGNORECASE) or \
        re.search(r"-mix\+(\d+)", latest_name, re.IGNORECASE)
    if mm:
        mix_candidates.append(int(mm.group(1)))

if not vc_candidates or not mix_candidates:
    sys.stderr.write(
        "ERROR: cannot parse versionCode/mix+N from releases/latest "
        f"(tag={latest_tag!r}, name={latest_name!r}, assets={[a.get('name') for a in assets if isinstance(a, dict)]!r}); "
        "refusing to build/publish without proving we are ahead (fail closed).\n"
    )
    raise SystemExit(1)

latest_vc = max(vc_candidates)
latest_mix = max(mix_candidates)

if ours_vc > latest_vc and ours_mix > latest_mix:
    print(
        f"version guard ok: ours {version_name} (vc{ours_vc}, mix+{ours_mix}) is ahead of "
        f"latest published {latest_tag} (vc{latest_vc}, mix+{latest_mix})."
    )
    raise SystemExit(0)

if ours_vc == latest_vc and ours_mix == latest_mix and ours_tag == latest_tag:
    print(
        f"version guard ok (idempotent rebuild): {version_name} (vc{ours_vc}, mix+{ours_mix}) "
        f"is already the latest published Release {latest_tag}; publish-release.sh will skip the existing tag."
    )
    raise SystemExit(0)

sys.stderr.write(
    "ERROR: release version is not ahead of the latest published Release — refusing to build/publish.\n"
    f"  ours:   {version_name} (versionCode={ours_vc}, mix+{ours_mix}, tag {ours_tag})\n"
    f"  latest: {latest_tag} {latest_name!r} (versionCode={latest_vc}, mix+{latest_mix})\n"
    "Run `./gradlew bumpMix` so both versionCode and mix+N exceed the latest published Release.\n"
)
raise SystemExit(1)
PY
