#!/usr/bin/env bash
# Shared, fail-closed, idempotent GitHub Release publisher for BitChord (fork-owned).
#
# Why this exists:
#   AppUpdateChecker polls `releases/latest` on GitHub — it never reads Actions
#   artifacts. Both android-ci.yml (automatic publish after all CI gates pass)
#   and manual recovery runs call this script so every signed, audited VC bump
#   becomes an in-app update with the exact tag and asset shape the app expects.
#
# Guarantees:
#   - Full tools/audit-apk.sh runs on the exact APK being uploaded (package ID,
#     versionName/versionCode, single signer, original vc155 cert SHA-256,
#     16 KiB ELF alignment, zipalign). No --structural-only, no skip path.
#   - Asset is staged as `bitchord-<versionName>-vc<versionCode>-arm64-v8a.apk`
#     with SHA-256 re-verified before upload (matches UPDATE_APK_PREFIX).
#   - Tag is derived from versionName in the inert `ae3-*` charset (`+` removed)
#     and validated through tools/release/release-gates.sh validate-tag.
#   - Idempotent: if the tag already exists (published or draft), exits 0 without
#     overwriting it.
#   - Monotonic for stable releases: if a published stable release already carries
#     a versionCode >= this build's, exits 0 without downgrading `releases/latest`.
#   - Pre-release versionNames (`-alpha`, `-beta`, `-rc`, `-pre`, `-preview`) are
#     published with `--prerelease`, never `--latest`.
#
# Environment inputs (all optional except GH_TOKEN when not DRY_RUN=1):
#   REPO                   owner/repo (default: ${GITHUB_REPOSITORY:-survey-sudo/bitchord-mix})
#   APK_PATH               explicit path to one release APK
#   APK_DIR                directory containing exactly one release APK
#                          (default: $REPO_ROOT/app/build/outputs/apk/prod/release)
#   EXPECTED_APK_SHA256    fail before audit if the APK does not match this hash
#   RELEASE_TAG            override derived tag (still validated via validate-tag)
#   TARGET_SHA             commit SHA the release tag points to (default: HEAD)
#   QUALITY_HTML           optional HTML report to attach (must be regular & non-empty)
#   MODELS_JSON            optional models.json (default: app/src/main/assets/models.json)
#   CI_RUN_URL             optional workflow run URL to record in release notes
#   SOURCE_BRANCH          optional branch name to record in release notes
#   ALLOW_OLDER            set to 1 to bypass the monotonic versionCode guard
#   DRY_RUN                set to 1 to run all checks and skip `gh release create`
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="${REPO_ROOT:-$(git rev-parse --show-toplevel 2>/dev/null || (cd "$SCRIPT_DIR/../.." && pwd))}"
BUILD_GRADLE="${BUILD_GRADLE:-$REPO_ROOT/build.gradle.kts}"
CHANGELOG="${CHANGELOG:-$REPO_ROOT/CHANGELOG.md}"
AUDIT_SCRIPT="${AUDIT_SCRIPT:-$REPO_ROOT/tools/audit-apk.sh}"
GATES_SCRIPT="${GATES_SCRIPT:-$SCRIPT_DIR/release-gates.sh}"
MODELS_JSON="${MODELS_JSON:-$REPO_ROOT/app/src/main/assets/models.json}"
REPO="${REPO:-${GITHUB_REPOSITORY:-survey-sudo/bitchord-mix}}"
TARGET_SHA="${TARGET_SHA:-$(git -C "$REPO_ROOT" rev-parse HEAD)}"
ALLOW_OLDER="${ALLOW_OLDER:-0}"
DRY_RUN="${DRY_RUN:-0}"

note() { printf '%s\n' "$*" >&2; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

file_size() {
  if stat -c %s -- "$1" >/dev/null 2>&1; then
    stat -c %s -- "$1"
  else
    stat -f %z -- "$1"
  fi
}

file_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -- "$1" | cut -d' ' -f1
  else
    shasum -a 256 -- "$1" | cut -d' ' -f1
  fi
}

write_summary() {
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    cat >> "$GITHUB_STEP_SUMMARY"
  fi
}

# --- 1. Read authoritative version from build.gradle.kts ---
[ -f "$BUILD_GRADLE" ] || die "build.gradle.kts not found: $BUILD_GRADLE"
VERSION_NAME="$(sed -n 's/.*extra\["bitchordVersionName"\][[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$BUILD_GRADLE" | sed -n '1p')"
VERSION_CODE="$(sed -n 's/.*extra\["bitchordVersionCode"\][[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$BUILD_GRADLE" | sed -n '1p')"
[ -n "$VERSION_NAME" ] || die "cannot read bitchordVersionName from $BUILD_GRADLE"
[ -n "$VERSION_CODE" ] || die "cannot read bitchordVersionCode from $BUILD_GRADLE"
case "$VERSION_CODE" in
  ''|*[!0-9]*) die "invalid bitchordVersionCode: $VERSION_CODE" ;;
esac

# --- 2. Derive tag & prerelease classification ---
DERIVED_INFO="$(python3 - "$VERSION_NAME" <<'PY'
import re, sys

version = sys.argv[1].strip()
prerelease_re = re.compile(r"(?:^|-)((?:alpha|beta|rc|pre|preview)\.?\d*)$", re.IGNORECASE)
is_pre = 1 if prerelease_re.search(version) else 0

# Convert `<base>-mix+<N>[-pre]` -> `ae3-<base>-mix<N>[-pre]` (inert git tag charset;
# AppUpdateChecker.versionFromTag decodes `ae3-<base>-mix<N>` and falls back to the
# asset name for prereleases).
tag_body = re.sub(r"-mix\+(\d+)", r"-mix\1", version, count=1, flags=re.IGNORECASE)
tag_body = tag_body.replace("+", "")
print(f"{is_pre}|ae3-{tag_body}")
PY
)"
IS_PRERELEASE="${DERIVED_INFO%%|*}"
DEFAULT_TAG="${DERIVED_INFO#*|}"
TAG="${RELEASE_TAG:-$DEFAULT_TAG}"
TAG="$TAG" bash "$GATES_SCRIPT" validate-tag >/dev/null

note "Release candidate: versionName=$VERSION_NAME versionCode=$VERSION_CODE tag=$TAG prerelease=$IS_PRERELEASE repo=$REPO"

# --- 3. Select the single signed release APK ---
APK_DIR="${APK_DIR:-$REPO_ROOT/app/build/outputs/apk/prod/release}"
if [ -n "${APK_PATH:-}" ]; then
  [ -f "$APK_PATH" ] || die "APK_PATH not found: $APK_PATH"
  APK="$APK_PATH"
else
  [ -d "$APK_DIR" ] || die "APK directory not found: $APK_DIR"
  APKS=()
  while IFS= read -r f; do
    [ -n "$f" ] && APKS+=("$f")
  done < <(find "$APK_DIR" -maxdepth 1 -type f -name '*.apk' -print | sort)
  if [ "${#APKS[@]}" -eq 0 ]; then
    die "no APK under $APK_DIR"
  fi
  if [ "${#APKS[@]}" -ne 1 ]; then
    die "expected exactly one APK under $APK_DIR, found ${#APKS[@]}: ${APKS[*]}"
  fi
  APK="${APKS[0]}"
fi

case "$(basename -- "$APK")" in
  *unsigned*) die "refusing to publish unsigned APK: $APK" ;;
esac

APK_SHA256="$(file_sha256 "$APK")"
APK_BYTES="$(file_size "$APK")"

if [ -n "${EXPECTED_APK_SHA256:-}" ]; then
  [ "$APK_SHA256" = "$EXPECTED_APK_SHA256" ] || \
    die "APK sha256 mismatch before audit: got $APK_SHA256, expected $EXPECTED_APK_SHA256"
fi

# --- 4. Run idempotency & monotonic guard before heavy audit/upload ---
# Checking early saves work and prevents duplicate or downgrading releases.
if [ "${SKIP_REMOTE_CHECK:-0}" != "1" ]; then
  if gh release view "$TAG" --repo "$REPO" >/dev/null 2>&1; then
    note "Release tag $TAG already exists on $REPO — skipping (never overwrite an existing release)."
    write_summary <<EOF
### Release skipped

- tag \`${TAG}\` already exists on \`${REPO}\` (version \`${VERSION_NAME}\` / vc${VERSION_CODE}).
EOF
    exit 0
  fi

  if [ "$IS_PRERELEASE" = "0" ] && [ "$ALLOW_OLDER" != "1" ]; then
    RELEASES_JSON="$(gh api "repos/${REPO}/releases?per_page=100")"
    MAX_PUBLISHED_VC="$(python3 - "$RELEASES_JSON" <<'PY'
import json, re, sys

releases = json.loads(sys.argv[1])
if not isinstance(releases, list):
    raise SystemExit("unexpected releases JSON payload")

vc_re = re.compile(r"-vc(\d+)(?:[-_.]|$)", re.IGNORECASE)
best = 0
for rel in releases:
    if not isinstance(rel, dict):
        continue
    if rel.get("draft") or rel.get("prerelease"):
        continue
    for asset in rel.get("assets") or []:
        if not isinstance(asset, dict):
            continue
        if asset.get("state") != "uploaded":
            continue
        name = str(asset.get("name") or "")
        if not name.lower().startswith("bitchord-") or not name.lower().endswith(".apk"):
            continue
        m = vc_re.search(name)
        if m:
            best = max(best, int(m.group(1)))
print(best)
PY
    )"
    if [ "$MAX_PUBLISHED_VC" -ge "$VERSION_CODE" ]; then
      note "Existing published stable release already has vc${MAX_PUBLISHED_VC} >= vc${VERSION_CODE} — skipping to avoid downgrading Latest."
      write_summary <<EOF
### Release skipped

- Published stable release already has \`vc${MAX_PUBLISHED_VC}\` (>= \`vc${VERSION_CODE}\` / \`${VERSION_NAME}\`).
EOF
      exit 0
    fi
    note "Monotonic check ok: vc${VERSION_CODE} > max published vc${MAX_PUBLISHED_VC}."
  fi
fi

# --- 5. Full mandatory release audit (never structural-only) ---
[ -x "$AUDIT_SCRIPT" ] || [ -f "$AUDIT_SCRIPT" ] || die "audit script not found: $AUDIT_SCRIPT"
export AUDIT_EXPECTED_VERSION_NAME="$VERSION_NAME"
export AUDIT_EXPECTED_VERSION_CODE="$VERSION_CODE"
note "Running full APK audit: $AUDIT_SCRIPT $APK"
bash "$AUDIT_SCRIPT" "$APK"

# Re-verify hash after audit so nothing could have mutated the file in place.
POST_AUDIT_SHA256="$(file_sha256 "$APK")"
[ "$POST_AUDIT_SHA256" = "$APK_SHA256" ] || \
  die "APK changed during audit: $POST_AUDIT_SHA256 != $APK_SHA256"

# --- 6. Validate optional attachments ---
QUALITY_PATH=""
QUALITY_SHA256=""
if [ -n "${QUALITY_HTML:-}" ]; then
  if [ -L "$QUALITY_HTML" ] || [ ! -f "$QUALITY_HTML" ] || [ ! -s "$QUALITY_HTML" ]; then
    die "QUALITY_HTML must be a non-empty regular file: $QUALITY_HTML"
  fi
  QUALITY_PATH="$QUALITY_HTML"
  QUALITY_SHA256="$(file_sha256 "$QUALITY_PATH")"
fi

# --- 7. Stage APK under updater-visible delivery name ---
STAGE_DIR="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/bitchord-release.XXXXXX")"
trap 'rm -rf -- "$STAGE_DIR"' EXIT

DELIVERY_NAME="bitchord-${VERSION_NAME}-vc${VERSION_CODE}-arm64-v8a.apk"
DELIVERED="$STAGE_DIR/$DELIVERY_NAME"
cp -- "$APK" "$DELIVERED"
DELIVERED_SHA256="$(file_sha256 "$DELIVERED")"
[ "$DELIVERED_SHA256" = "$APK_SHA256" ] || \
  die "staged APK sha256 mismatch: $DELIVERED_SHA256 != $APK_SHA256"

# --- 8. Build release notes from CHANGELOG.md (fallback: git log) ---
NOTES_FILE="$STAGE_DIR/release-notes.md"
QUALITY_PATH="$QUALITY_PATH" python3 - "$CHANGELOG" "$VERSION_NAME" "$VERSION_CODE" "$TARGET_SHA" "$APK_SHA256" "$DELIVERY_NAME" "$REPO" "$TAG" <<'PY' > "$NOTES_FILE"
import os, re, subprocess, sys

changelog_path, version_name, version_code, target_sha, apk_sha256, delivery_name, repo, tag = sys.argv[1:9]
source_branch = os.environ.get("SOURCE_BRANCH", "").strip()
ci_run_url = os.environ.get("CI_RUN_URL", "").strip()
quality_path = os.environ.get("QUALITY_PATH", "").strip()

section = ""
if os.path.isfile(changelog_path):
    text = open(changelog_path, "r", encoding="utf-8", errors="replace").read()
    lines = text.splitlines()
    start = None
    vc_pat = re.compile(rf"\bvc{re.escape(version_code)}\b")
    for i, line in enumerate(lines):
        if line.startswith("## ") and (version_name in line or vc_pat.search(line)):
            start = i + 1
            break
    if start is not None:
        body = []
        for line in lines[start:]:
            if line.startswith("## "):
                break
            body.append(line)
        section = "\n".join(body).strip()

if not section:
    try:
        prev = subprocess.check_output(
            ["git", "tag", "--list", "ae3-*", "--sort=-v:refname"],
            text=True, stderr=subprocess.DEVNULL,
        ).splitlines()
        prev_tag = next((t for t in prev if t != tag), "")
        rng = f"{prev_tag}..{target_sha}" if prev_tag else target_sha
        log = subprocess.check_output(
            ["git", "log", rng, "--no-merges", "--max-count=40", "--pretty=format:- %s (%h)"],
            text=True, stderr=subprocess.DEVNULL,
        ).strip()
        if log:
            section = f"### Changes since {prev_tag or 'previous build'}\n\n{log}"
    except Exception:
        section = ""

out = [f"## BitChord {version_name} (vc{version_code})", ""]
if section:
    out.append(section)
    out.append("")
out.append("Signed with the same key as earlier builds, so it installs over your current version (`adb install -r`; never uninstall).")
out.append("")
out.append(f"- APK: `{delivery_name}`")
out.append(f"- SHA-256: `{apk_sha256}`")
out.append(f"- Commit: `{target_sha}`")
if source_branch:
    out.append(f"- Branch: `{source_branch}`")
if ci_run_url:
    out.append(f"- CI run: {ci_run_url}")
if quality_path:
    out.append(f"- Quality report: `{os.path.basename(quality_path)}`")
print("\n".join(out) + "\n")
PY

FILES=("$DELIVERED")
[ -f "$MODELS_JSON" ] && FILES+=("$MODELS_JSON")
if [ -n "$QUALITY_PATH" ]; then
  POST_QUALITY_SHA256="$(file_sha256 "$QUALITY_PATH")"
  [ "$POST_QUALITY_SHA256" = "$QUALITY_SHA256" ] || \
    die "quality report changed before upload: $POST_QUALITY_SHA256 != $QUALITY_SHA256"
  FILES+=("$QUALITY_PATH")
fi

RELEASE_FLAGS=(--repo "$REPO" --target "$TARGET_SHA" --title "BitChord ${VERSION_NAME} (vc${VERSION_CODE})" --notes-file "$NOTES_FILE")
if [ "$IS_PRERELEASE" = "1" ]; then
  RELEASE_FLAGS+=(--prerelease)
else
  RELEASE_FLAGS+=(--latest)
fi

if [ "$DRY_RUN" = "1" ]; then
  note "DRY_RUN=1 — would run: gh release create $TAG ${FILES[*]} ${RELEASE_FLAGS[*]}"
  cat "$NOTES_FILE" >&2
  exit 0
fi

note "Publishing GitHub Release $TAG on $REPO with: ${FILES[*]}"
gh release create "$TAG" "${FILES[@]}" "${RELEASE_FLAGS[@]}"

write_summary <<EOF
### Published release \`${TAG}\`

| field | value |
|---|---|
| release | \`${VERSION_NAME}\` (vc${VERSION_CODE}) |
| apk | \`${DELIVERY_NAME}\` |
| apk size | ${APK_BYTES} bytes |
| apk sha256 | \`${APK_SHA256}\` |
| commit | \`${TARGET_SHA}\` |
| latest | $([ "$IS_PRERELEASE" = "1" ] && echo "no (prerelease)" || echo "yes") |
EOF
