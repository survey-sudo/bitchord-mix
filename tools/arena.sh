#!/usr/bin/env bash
# The arena driver: the only thing that touches the boxes.dev build box.
#
# Local analysis stays on the research machine. Gradle, native/CMake, signing,
# and the APK audit happen on the arena. That box bills 2 box-hours per awake
# hour (8 vCPU / 16 GiB) and its long `dvb exec` channels drop the websocket, so
# this script owns three rules:
#
#   1. the box is woken for a build and put back to sleep when the batch ends
#      (success or failure) unless --keep-awake is given;
#   2. every task of a branch batch runs in ONE gradle invocation, so the
#      configuration phase and the daemon are paid once, not once per task;
#   3. the build runs detached on the box and is polled in short execs, so a
#      dropped channel cannot kill it.
#
# Usage:
#   tools/arena.sh status
#   tools/arena.sh build <ref> [<ref> ...] [--tests] [--keep-awake] [--dry-run]
#   tools/arena.sh sleep | wake
#   tools/arena.sh pull <remote-path> <local-path>
#
# `build` fetches origin/<ref> and checks out detached on the box; it never
# touches the local working tree. Add --tests to also run :djmix-core:jvmTest.
set -uo pipefail

BOX=${BOX:-bitchord-mix}
PROJECT=${PROJECT:-bitchord-mix}
REPO=/home/boxes/bitchord-mix
WORK=/home/boxes/arena-work
APK_REL=app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk

die() { printf 'arena: %s\n' "$*" >&2; exit 1; }

# Sleeping is the default end state of every box-touching command, including a
# failed one: an awake box that nobody is building on is pure waste.
sleep_on_exit() { trap 'cmd_sleep >/dev/null 2>&1' EXIT; }

dx() { # dx <timeout> <command>
  dvb exec --project "$PROJECT" --target "$BOX" --cwd project --timeout "$1" -- bash -lc "$2"
}

# Transfer only. The exec channel keeps 1 MiB per stream by default and truncates
# the rest while still reporting success; 4 MB is the largest value the server
# honours (8 MB comes back empty), so a chunk is at most 3 MB of binary.
dxout() {
  dvb exec --project "$PROJECT" --target "$BOX" --cwd project --timeout "$1" --max-output-bytes 4000000 -- bash -lc "$2"
}

remote_script() { # remote_script <tests:0|1> <ref...>
  local tests=$1; shift
  local tasks=":app:assembleProdRelease -Pbitchord.bundleWear=false --build-cache"
  [ "$tests" = 1 ] && tasks=":djmix-core:jvmTest $tasks"
  cat <<EOF
set -u
cd $REPO
tasks="$tasks"
rc=0
for ref in "$@"; do
  if ! git fetch -q origin "\$ref"; then echo "FETCH_FAIL \$ref"; rc=1; continue; fi
  git checkout -q --detach "origin/\$ref" || { echo "CHECKOUT_FAIL \$ref"; rc=1; continue; }
  echo "== \$ref \$(git rev-parse --short HEAD)"
  ./gradlew -q \$tasks > /tmp/arena-\$ref.out 2>&1
  st=\$?
  echo "gradle \$ref exit=\$st"
  if [ \$st -ne 0 ]; then
    # Kotlin metadata notes start with "e:" too; they are warnings. Only task
    # failures and real compiler errors are reported.
    grep -aE "^(e: .*(error|unresolved)|FAILURE:|\\* What went wrong|\\* Try:|[A-Za-z0-9_.]+\\.(kt|java):[0-9]+:[0-9]+: error)" \\
      /tmp/arena-\$ref.out | head -20
    rc=1; continue
  fi
  apk=$APK_REL
  bash tools/audit-apk.sh "\$apk" > /tmp/arena-audit-\$ref.out 2>&1
  ast=\$?
  echo "audit \$ref exit=\$ast"
  grep -aE "^(APK OK|FAIL)" /tmp/arena-audit-\$ref.out | tail -1
  sha256sum "\$apk"
  [ \$ast -eq 0 ] || rc=1
done
exit \$rc
EOF
}

cmd_status() {
  dvb list 2>&1 | sed -n '1,6p'
  printf 'box-hours while awake: 2.0/h (8 vCPU / 16 GiB)\n'
}

cmd_wake()   { dvb wake "$BOX" 2>&1 | tail -3; }
cmd_sleep()  { dvb sleep "$BOX" 2>&1 | tail -3; }

cmd_build() {
  local tests=0 keep=0 dry=0 refs=()
  while [ $# -gt 0 ]; do
    case $1 in
      --tests) tests=1 ;;
      --keep-awake) keep=1 ;;
      --dry-run) dry=1 ;;
      -*) die "unknown option: $1" ;;
      *) refs+=("$1") ;;
    esac
    shift
  done
  [ ${#refs[@]} -gt 0 ] || die "build needs at least one ref"

  local script; script=$(remote_script "$tests" "${refs[@]}")
  if [ "$dry" = 1 ]; then printf '%s\n' "$script"; return 0; fi

  cmd_wake >/dev/null || die "could not wake $BOX"
  [ "$keep" = 1 ] || sleep_on_exit

  dx 1m "mkdir -p $WORK" >/dev/null || die "could not reach $WORK on $BOX"
  rm -f /tmp/arena.script.sh
  printf '%s\n' "$script" > /tmp/arena.script.sh
  dvb cp /tmp/arena.script.sh "$BOX:$WORK/run.sh" >/dev/null || die "could not stage the build script"

  dx 2m "rm -f /tmp/arena.done; setsid nohup bash -c 'bash $WORK/run.sh > /tmp/arena.log 2>&1; echo \$? > /tmp/arena.rc; touch /tmp/arena.done' >/dev/null 2>&1 </dev/null & echo started" >/dev/null \
    || die "could not launch the build"

  local rc=1
  for _ in $(seq 1 45); do
    if dx 150 'for i in $(seq 1 50); do [ -f /tmp/arena.done ] && break; sleep 3; done; [ -f /tmp/arena.done ] && { cat /tmp/arena.log; echo DONE; } || echo RUNNING' > /tmp/arena.poll 2>&1; then :; fi
    if grep -q '^DONE$' /tmp/arena.poll 2>/dev/null; then
      sed '/^DONE$/d' /tmp/arena.poll
      rc=$(dx 1m 'cat /tmp/arena.rc' 2>/dev/null | tr -dc '0-9' | tail -c 3)
      : "${rc:=1}"
      break
    fi
  done
  [ -s /tmp/arena.poll ] || die "lost contact with $BOX"

  return "${rc:-1}"
}

cmd_pull() { # cmd_pull <remote> <local> [--keep-awake]
  local remote="" local="" keep=0
  while [ $# -gt 0 ]; do
    case $1 in
      --keep-awake) keep=1 ;;
      -*) die "unknown option: $1" ;;
      *) if [ -z "$remote" ]; then remote=$1; elif [ -z "$local" ]; then local=$1; else die "pull takes two paths"; fi ;;
    esac
    shift
  done
  [ -n "$remote" ] && [ -n "$local" ] || die "pull needs a remote and a local path"
  local size chunk=2999997 i n tmp want_len
  cmd_wake >/dev/null || die "could not wake $BOX"
  [ "$keep" = 1 ] || sleep_on_exit
  size=$(dx 1m "stat -c %s '$remote'" | tr -dc '0-9')
  [ -n "$size" ] || die "no such file on the box: $remote"
  n=$(( (size + chunk - 1) / chunk ))
  tmp="$local.part"
  : > "$tmp"
  # Every chunk is length-checked before it is appended: a truncated transfer
  # must fail loudly here, not as a hash mismatch after 18 round trips.
  for i in $(seq 0 $((n - 1))); do
    want_len=$(( size - i * chunk )); [ "$want_len" -gt "$chunk" ] && want_len=$chunk
    local ok=0
    for _try in 1 2 3 4; do
      dxout 180 "dd if='$remote' bs=$chunk skip=$i count=1 2>/dev/null | base64 -w0" > /tmp/arena.chunk 2>/dev/null
      base64 -d /tmp/arena.chunk > /tmp/arena.part 2>/dev/null
      if [ "$(stat -c %s /tmp/arena.part 2>/dev/null)" = "$want_len" ]; then ok=1; break; fi
      sleep 2
    done
    [ "$ok" = 1 ] || { rm -f "$tmp"; die "chunk $i/$n truncated at $(stat -c %s /tmp/arena.part 2>/dev/null) of $want_len bytes"; }
    cat /tmp/arena.part >> "$tmp"
    printf '\rpull %d/%d' $((i + 1)) "$n" >&2
  done
  printf '\n' >&2
  local want got
  want=$(dx 1m "sha256sum '$remote'" | cut -d' ' -f1)
  got=$(sha256sum "$tmp" | cut -d' ' -f1)
  if [ "$want" != "$got" ]; then mv -f "$tmp" "$local.bad"; die "hash mismatch (kept $local.bad, expected $want)"; fi
  mv -f "$tmp" "$local"
  printf '%s  %s\n' "$got" "$local"
}

usage() {
  cat <<'USAGE'
arena — the boxes.dev build driver. Gradle work happens on the box; nothing
else does. The box bills 2 box-hours per awake hour (8 vCPU / 16 GiB) and its
long exec channels drop, so builds run detached, are polled, and the box is put
back to sleep when the batch ends (success or failure).

  tools/arena.sh status
  tools/arena.sh build <ref> [<ref> ...] [--tests] [--keep-awake] [--dry-run]
  tools/arena.sh sleep | wake
  tools/arena.sh pull <remote-path> <local-path>

build   fetch origin/<ref>, check out detached on the box, run every task of the
        batch in ONE gradle invocation, audit the APK, print its sha256. The
        local working tree is never touched. --tests adds :djmix-core:jvmTest.
        --keep-awake leaves the box running (only for a follow-up command).
pull    copy one file back in verified chunks; refuses a hash mismatch.
USAGE
}

case ${1:-} in
  status) shift; cmd_status "$@" ;;
  wake)   shift; cmd_wake "$@" ;;
  sleep)  shift; cmd_sleep "$@" ;;
  build)  shift; cmd_build "$@" ;;
  pull)   shift; cmd_pull "$@" ;;
  ''|-h|--help|help) usage ;;
  *) die "unknown command: $1 (try --help)" ;;
esac
