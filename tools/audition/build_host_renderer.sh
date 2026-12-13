#!/usr/bin/env bash
# Build the EXISTING production loopmix host renderer (no source changes).
#
# The app's CMake target `bitchord_loopmix` compiles
# native/loopmix/loop_mix_renderer.cpp + jni/loopmix_jni.cpp into an Android
# .so. The host CLI needs the SAME renderer source plus its host-only JSON/WAV
# adapters (loop_mix_host_script.h / loop_mix_host_render.h /
# loop_mix_host_probes.h), which are #included once inside
# loop_mix_renderer_ab_main.cpp. No ab_main target exists in any CMakeLists, so
# this script is the minimal reproducible build of that one binary. It does not
# add architecture, does not touch Android builds, and does not edit sources.
#
# Flags mirror app/src/main/cpp/CMakeLists.txt for bitchord_loopmix
# (ADR 0008: -fno-fast-math -ffp-contract=off so host and device renders are
# deterministic and comparable).
#
# Usage:
#   tools/audition/build_host_renderer.sh [-o OUT_BIN]
# Env:
#   CC (default cc), CXX (default g++)
set -euo pipefail

REPO_ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
CC=${CC:-cc}
CXX=${CXX:-g++}
OUT=${1:-}
if [ "${OUT:-}" = "-o" ]; then OUT=${2:-}; fi
OUT=${OUT:-${TMPDIR:-/tmp}/opencode/mix1-bin/loop_mix_renderer_ab_main}

NATIVE="$REPO_ROOT/native"
SRC_MAIN="$NATIVE/loopmix/loop_mix_renderer_ab_main.cpp"
SRC_RENDERER="$NATIVE/loopmix/loop_mix_renderer.cpp"
PFFFT="$NATIVE/third_party/pffft"

for f in "$SRC_MAIN" "$SRC_RENDERER" \
         "$NATIVE/loopmix/loop_mix_renderer.h" \
         "$NATIVE/loopmix/loop_mix_host_script.h" \
         "$NATIVE/loopmix/loop_mix_host_render.h" \
         "$NATIVE/loopmix/loop_mix_host_probes.h" \
         "$NATIVE/loopmix/dj_fx.h" \
         "$NATIVE/loopmix/club_dsp_rack.h" \
         "$NATIVE/loopmix/phrase_isolator.h" \
         "$NATIVE/loopmix/vc105_fx_rack.h" \
         "$NATIVE/third_party/signalsmith-stretch/signalsmith-stretch.h"; do
  [ -f "$f" ] || { echo "missing required source: $f" >&2; exit 1; }
done

mkdir -p -- "$(dirname -- "$OUT")"

echo "CXX      = $CXX ($("$CXX" -dumpversion 2>/dev/null || echo '?'))"
echo "REPO     = $REPO_ROOT"
echo "OUT      = $OUT"

objects=$(mktemp -d)
trap 'rm -rf -- "$objects"' EXIT

set -x
for src in pffft pffft_common; do
  "$CC" -std=c99 -O3 -fno-fast-math -ffp-contract=off -c "$PFFFT/$src.c" -o "$objects/$src.o"
done
"$CXX" -std=c++20 -O3 -fno-fast-math -ffp-contract=off -Wall -Wextra \
  -DSIGNALSMITH_USE_PFFFT -I "$NATIVE" -I "$NATIVE/third_party" \
  "$SRC_MAIN" "$SRC_RENDERER" "$objects/pffft.o" "$objects/pffft_common.o" \
  -o "$OUT" -lpthread
set +x

echo "built: $OUT"
sha256sum -- "$OUT"
file -- "$OUT"
