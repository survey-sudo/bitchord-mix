#!/usr/bin/env bash
# Plan (JVM analysis + LivePlanner) and render every preview pair, then write index.md.
# Usage: tools/live_preview/render_pairs.sh [OUT_DIR] [PYTHON]   (PYTHON needs numpy + scipy; ffmpeg + librubberband on PATH/ldconfig)
# Build once first:  ./gradlew :djmix-analysis:installDist
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${1:-/home/boxes/audition/maestro-live}"
PY="${2:-python3}"
MODELS="${MODEL_DIR:-/home/boxes/handoff/vc104/models}"
CLI="$ROOT/djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
export JAVA_OPTS="${JAVA_OPTS:--Xmx2g} -Djava.library.path=$ROOT/djmix-analysis/build/host-native"
S=/home/boxes/handoff/vc104/m0/source-audio
KEY="$S/A/Keyveatz - Key Beats.mp3"; SAUCIN="$S/B/LNGSHOT - Saucin'.mp3"
OXY="$S/C/Keyveatz - OXY.mp3";       BURN="$S/D/MEOVV - BURNING UP.mp3"
ZX=/tmp/opencode/mix1-media2/originals/zxkai-no-batid-o.mp3; SET=/tmp/opencode/mix1-media2/originals/txt-setsuna-hanabi.mp3
mkdir -p "$OUT/plans"
pair() { # name A B
  [ -s "$OUT/plans/$1.json" ] || "$CLI" --live-preview --a "$2" --b "$3" --out "$OUT/plans/$1.json" --model-dir "$MODELS" 2>&1 | grep -v '^WARNING'
  "$PY" "$ROOT/tools/live_preview/render.py" "$OUT/plans/$1.json" "$OUT/$1.wav" --a "$2" --b "$3"
}
pair keybeats-to-saucin   "$KEY"    "$SAUCIN"
pair oxy-to-burningup     "$OXY"    "$BURN"
pair saucin-to-oxy        "$SAUCIN" "$OXY"
pair burningup-to-keybeats "$BURN"  "$KEY"
pair zxkai-to-setsuna     "$ZX"     "$SET"
# Control for the fold bug: both tempi ~152 bpm, fold 1.
pair control-keybeats-to-oxy "$KEY" "$OXY"
"$PY" "$ROOT/tools/live_preview/render.py" --index "$OUT"
