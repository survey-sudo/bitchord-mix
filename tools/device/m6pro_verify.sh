#!/usr/bin/env bash
# M6 Pro on-device verification for the AutoMix engine:
#   G1 parity: pull the QA pre-sink mix_capture.wav and run verify_pcm_independent.py.
#              The capture is taken after the speaker filters. Set G1_ROUTE=dry for any other output.
#   G4 soak:   snapshot AudioFlinger/thermal/meminfo around a soak and require zero underrun growth.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
VERIFY_PY="$REPO_ROOT/tools/automix-regression/verify_pcm_independent.py"

SERIAL="${M6PRO_SERIAL:-100.69.168.2:5555}"
PACKAGE="${M6PRO_PACKAGE:-com.music.bitchord}"
MODE="all"
SOAK_SECONDS=300
OUT_DIR=""
REMOTE_CAPTURE=""
OUT_WAV=""
IN_WAV=""
PLAN=""
GEOMETRY=""

usage() {
  cat <<'EOF'
Usage: tools/device/m6pro_verify.sh [options]

Options:
  --serial HOST:PORT      ADB device serial (default: ${M6PRO_SERIAL:-100.69.168.2:5555})
  --package PKG           Target Android package (default: ${M6PRO_PACKAGE:-com.music.bitchord})
  --g1-parity             Run G1 source-vs-rendered PCM parity only
  --g4-soak               Run G4 AudioTrack underrun/thermal/memory soak only
  --all                   Run both G1 and G4 (default)
  --soak-seconds N        G4 soak duration in seconds (default: 300)
  --out-dir DIR           Directory for pulled files, dumps and JSON summaries
  --remote-capture PATH   Remote QA capture path
                          (default: /sdcard/Android/data/<package>/files/qa/mix_capture.wav)
  --out-wav PATH          Local raw outgoing track WAV (G1)
  --in-wav PATH           Local raw incoming track WAV (G1)
  --plan PATH             Local plan.json (default: pulled from remote QA directory)
  --geometry PATH         Local geometry.json (optional; default: pulled from remote QA directory if present)
  -h, --help              Show this help

Exit codes: 0 pass, 1 verification failure (G4 underrun delta > 0 or G1 FAIL),
            2 usage/setup error or G1 AMBIGUOUS.
EOF
}

die_usage() {
  echo "error: $*" >&2
  usage >&2
  exit 2
}

need_arg() {
  if [ "$2" -lt 2 ]; then
    die_usage "option $1 requires a value"
  fi
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --serial)
      need_arg "$1" "$#"
      SERIAL="$2"
      shift 2
      ;;
    --package)
      need_arg "$1" "$#"
      PACKAGE="$2"
      shift 2
      ;;
    --g1-parity)
      MODE="g1"
      shift
      ;;
    --g4-soak)
      MODE="g4"
      shift
      ;;
    --all)
      MODE="all"
      shift
      ;;
    --soak-seconds)
      need_arg "$1" "$#"
      SOAK_SECONDS="$2"
      shift 2
      ;;
    --out-dir)
      need_arg "$1" "$#"
      OUT_DIR="$2"
      shift 2
      ;;
    --remote-capture)
      need_arg "$1" "$#"
      REMOTE_CAPTURE="$2"
      shift 2
      ;;
    --out-wav)
      need_arg "$1" "$#"
      OUT_WAV="$2"
      shift 2
      ;;
    --in-wav)
      need_arg "$1" "$#"
      IN_WAV="$2"
      shift 2
      ;;
    --plan)
      need_arg "$1" "$#"
      PLAN="$2"
      shift 2
      ;;
    --geometry)
      need_arg "$1" "$#"
      GEOMETRY="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      die_usage "unknown option: $1"
      ;;
  esac
done

case "$SOAK_SECONDS" in
  ''|*[!0-9]*) die_usage "--soak-seconds must be a positive integer, got '$SOAK_SECONDS'" ;;
esac
if [ "$SOAK_SECONDS" -le 0 ]; then
  die_usage "--soak-seconds must be greater than 0, got '$SOAK_SECONDS'"
fi

if [ -z "$REMOTE_CAPTURE" ]; then
  REMOTE_CAPTURE="/sdcard/Android/data/${PACKAGE}/files/qa/mix_capture.wav"
fi

if [ -z "$OUT_DIR" ]; then
  OUT_DIR="$PWD/m6pro-verify-$(date -u +%Y%m%dT%H%M%SZ)"
fi
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

if ! command -v python3 >/dev/null 2>&1; then
  echo "error: python3 not found in PATH; install Python 3 to run G1/G4 checks." >&2
  exit 2
fi
if [ ! -f "$VERIFY_PY" ]; then
  echo "error: missing verifier script: $VERIFY_PY" >&2
  exit 2
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "error: adb not found in PATH. Install Android platform-tools and add adb to PATH." >&2
  exit 2
fi
adb_state="$(adb -s "$SERIAL" get-state 2>/dev/null || true)"
if [ "$adb_state" != "device" ]; then
  echo "error: device '$SERIAL' is not online (adb state: ${adb_state:-unavailable})." >&2
  echo "       Check the USB/network connection or run: adb connect $SERIAL" >&2
  exit 2
fi

adb_cmd() {
  adb -s "$SERIAL" "$@"
}

# Pull a remote file, falling back to run-as for app-private external storage on restricted builds.
pull_remote() {
  local remote="$1"
  local local_path="$2"
  rm -f "$local_path"
  if adb_cmd pull "$remote" "$local_path" >/dev/null 2>&1 && [ -s "$local_path" ]; then
    return 0
  fi
  if adb_cmd exec-out run-as "$PACKAGE" cat "$remote" > "$local_path" 2>/dev/null && [ -s "$local_path" ]; then
    return 0
  fi
  rm -f "$local_path"
  return 1
}

run_g1() {
  if [ -z "$OUT_WAV" ] || [ -z "$IN_WAV" ]; then
    echo "error: G1 parity requires --out-wav PATH and --in-wav PATH." >&2
    return 2
  fi
  if [ ! -f "$OUT_WAV" ]; then
    echo "error: --out-wav file not found: $OUT_WAV" >&2
    return 2
  fi
  if [ ! -f "$IN_WAV" ]; then
    echo "error: --in-wav file not found: $IN_WAV" >&2
    return 2
  fi

  local capture_local="$OUT_DIR/mix_capture.wav"
  echo "[G1] pulling QA capture $SERIAL:$REMOTE_CAPTURE"
  if ! pull_remote "$REMOTE_CAPTURE" "$capture_local"; then
    echo "error: could not pull remote capture '$REMOTE_CAPTURE' from '$SERIAL'." >&2
    echo "       Arm the QA pre-sink tap or pass --remote-capture PATH." >&2
    return 1
  fi

  local remote_dir
  remote_dir="$(dirname "$REMOTE_CAPTURE")"

  local plan_local="$PLAN"
  if [ -z "$plan_local" ]; then
    plan_local="$OUT_DIR/plan.json"
    echo "[G1] pulling plan $SERIAL:$remote_dir/plan.json"
    if ! pull_remote "$remote_dir/plan.json" "$plan_local"; then
      echo "error: --plan not provided and remote '$remote_dir/plan.json' could not be pulled." >&2
      return 1
    fi
  elif [ ! -f "$plan_local" ]; then
    echo "error: --plan file not found: $plan_local" >&2
    return 2
  fi

  local geometry_local="$GEOMETRY"
  if [ -z "$geometry_local" ]; then
    geometry_local="$OUT_DIR/geometry.json"
    if pull_remote "$remote_dir/geometry.json" "$geometry_local"; then
      echo "[G1] pulled geometry $SERIAL:$remote_dir/geometry.json"
    else
      geometry_local=""
      rm -f "$OUT_DIR/geometry.json"
      echo "[G1] no remote geometry.json found; continuing without --geometry"
    fi
  elif [ ! -f "$geometry_local" ]; then
    echo "error: --geometry file not found: $geometry_local" >&2
    return 2
  fi

  local json_out="$OUT_DIR/g1_parity.json"
  local log_out="$OUT_DIR/g1_parity.log"
  local args=(--out-wav "$OUT_WAV" --in-wav "$IN_WAV" --transition-wav "$capture_local"
    --plan "$plan_local" --json-out "$json_out" --route "${G1_ROUTE:-speaker}")
  if [ -n "$geometry_local" ]; then
    args+=(--geometry "$geometry_local")
  fi

  echo "[G1] running verify_pcm_independent.py"
  local rc=0
  python3 "$VERIFY_PY" "${args[@]}" > "$log_out" 2>&1 || rc=$?
  cat "$log_out"
  case "$rc" in
    0) echo "[G1] PASS -> $json_out" ;;
    2) echo "[G1] AMBIGUOUS (exit 2) -> $json_out" ;;
    *) echo "[G1] FAIL (exit $rc) -> $json_out" ;;
  esac
  return "$rc"
}

snapshot_device() {
  local tag="$1"
  adb_cmd shell pidof "$PACKAGE" > "$OUT_DIR/pid_${tag}.txt" 2>/dev/null || true
  adb_cmd shell dumpsys media.audio_flinger > "$OUT_DIR/audio_flinger_${tag}.txt" 2>"$OUT_DIR/audio_flinger_${tag}.err" || true
  adb_cmd shell dumpsys thermalservice > "$OUT_DIR/thermalservice_${tag}.txt" 2>"$OUT_DIR/thermalservice_${tag}.err" || true
  adb_cmd shell dumpsys meminfo "$PACKAGE" > "$OUT_DIR/meminfo_${tag}.txt" 2>"$OUT_DIR/meminfo_${tag}.err" || true
  if [ ! -s "$OUT_DIR/audio_flinger_${tag}.txt" ]; then
    echo "error: dumpsys media.audio_flinger produced no output for '$tag'." >&2
    return 2
  fi
  return 0
}

run_g4() {
  echo "[G4] snapshotting device before ${SOAK_SECONDS}s soak"
  if ! snapshot_device before; then
    return 2
  fi
  echo "[G4] soaking for ${SOAK_SECONDS}s (keep playback running on the device)..."
  sleep "$SOAK_SECONDS"
  echo "[G4] snapshotting device after soak"
  if ! snapshot_device after; then
    return 2
  fi

  local summary="$OUT_DIR/g4_soak_summary.json"
  local rc=0
  python3 - "$SERIAL" "$SOAK_SECONDS" "$OUT_DIR" "$summary" "$PACKAGE" <<'PY' || rc=$?
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

serial = sys.argv[1]
soak_seconds = int(sys.argv[2])
out_dir = Path(sys.argv[3])
summary_path = Path(sys.argv[4])
PKG = sys.argv[5]

TRACK_START = re.compile(r"^\s*Track\s+(?:0x[0-9a-fA-F]+|\d+)")
CLIENT_NAME = re.compile(r"\bClient\b.*\bname\b", re.I)
UNDERRUN = re.compile(r"(?:underruns?\s*count|total\s+underruns|underrun\s+frames)\s*[:=]\s*(\d+)", re.I)
FRAME_COUNT = re.compile(r"(?:frames?\s*count|hal\s+frame\s+count|normal\s+frame\s+count)\s*[:=]\s*(\d+)", re.I)
PERF_MODE = re.compile(r"perf(?:ormance)?\s*mode\s*[:=]\s*([A-Za-z0-9_.\-]+)", re.I)
THREAD_FLAGS = re.compile(r"Output thread.*flags\s+0x[0-9a-fA-F]+\s*\(([^)]+)\)", re.I)
THERMAL_STATUS = re.compile(r"thermal\s+status\s*[:=]\s*(-?\d+)", re.I)
THERMAL_MSTATUS = re.compile(r"\bmStatus\s*=\s*(-?\d+)")
TOTAL_PSS = re.compile(r"TOTAL\s+PSS\s*:\s*(\d+)", re.I)
TOTAL_LINE = re.compile(r"^\s*TOTAL\s*:?\s+(\d+)", re.M)


def parse_tabular_tracks(text, app_pids):
    """Parse AOSP PlaybackThread::dumpTracks tables (Android 11-16 dumpsys media.audio_flinger)."""
    lines = text.splitlines()
    tracks_by_key = {}
    tracks_order = []
    thread_modes = []
    current_thread_mode = None
    i = 0
    while i < len(lines):
        line = lines[i]
        tm = THREAD_FLAGS.search(line)
        if tm:
            current_thread_mode = tm.group(1).strip()
            if current_thread_mode not in thread_modes:
                thread_modes.append(current_thread_mode)
        # Detect AOSP header line containing Client (or Client(pid/uid)) and Underrun(s)
        stripped = line.strip()
        if ("Client" in stripped) and ("Underrun" in stripped or "FrmCnt" in stripped):
            col_spans = [(m.start(), m.end(), m.group(0)) for m in re.finditer(r"\S+", line)]
            id_idx = next((idx for idx, (_, _, tok) in enumerate(col_spans) if tok == "Id"), None)
            client_idx = next((idx for idx, (_, _, tok) in enumerate(col_spans) if tok.lower().startswith("client")), None)
            server_idx = next((idx for idx, (_, _, tok) in enumerate(col_spans) if tok.lower() == "server"), None)
            underrun_idx = next((idx for idx, (_, _, tok) in enumerate(col_spans) if tok.lower().startswith("underrun")), None)
            frmcnt_idx = next((idx for idx, (_, _, tok) in enumerate(col_spans) if tok.lower() in ("frmcnt", "framecnt", "frames")), None)

            def col_match(row_str, idx, pattern):
                if idx is None:
                    return None
                c_start, c_end, _ = col_spans[idx]
                c_mid = 0.5 * (c_start + c_end)
                left_bound = col_spans[idx - 1][1] if idx > 0 else 0
                right_bound = col_spans[idx + 1][0] if idx + 1 < len(col_spans) else len(row_str) + 16
                best = None
                for m in re.finditer(pattern, row_str):
                    if m.end() <= left_bound or m.start() >= right_bound:
                        continue
                    tok_mid = 0.5 * (m.start() + m.end())
                    dist = abs(tok_mid - c_mid)
                    if best is None or dist < best[0]:
                        best = (dist, m.group(1) if m.lastindex else m.group(0))
                return best[1] if best is not None else None

            def col_int(row_str, idx):
                val = col_match(row_str, idx, r"\b(\d+)\b")
                return int(val) if val is not None else None

            def col_hex(row_str, idx):
                val = col_match(row_str, idx, r"\b([0-9a-fA-F]{4,16})\b")
                return int(val, 16) if val is not None else None

            def col_pid(row_str, idx):
                if idx is None:
                    return None
                c_start, c_end, _ = col_spans[idx]
                left_bound = col_spans[idx - 1][1] if idx > 0 else 0
                right_bound = col_spans[idx + 1][0] if idx + 1 < len(col_spans) else len(row_str) + 16
                # Android 14+ formats Client(pid/uid) as "<pid>/  <uid>"
                m_slash = re.search(r"\b(\d+)\s*/\s*\d+\b", row_str[max(0, left_bound - 2):right_bound + 4])
                if m_slash:
                    return m_slash.group(1)
                val = col_int(row_str, idx)
                return str(val) if val is not None else None

            i += 1
            while i < len(lines):
                row = lines[i]
                if not row.strip() or row.lstrip().startswith(("Tracks ", "Output ", "Effect ", "Global ", "Audio ", "Standby", "Local log:")):
                    break
                # The "Local log:" table reuses the track columns but its rows are timestamped
                # add/remove history, not live tracks.
                if re.match(r"^\d{1,2}-\d{1,2}\s+\d{2}:\d{2}:\d{2}", row.lstrip()):
                    break
                toks = row.split()
                if len(toks) < 6:
                    break
                track_id = col_int(row, id_idx)
                pid = col_pid(row, client_idx)
                underrun_val = col_int(row, underrun_idx)
                frmcnt_val = col_int(row, frmcnt_idx)
                server_val = col_hex(row, server_idx)
                entry = {
                    "id": track_id,
                    "client": f"pid:{pid}" if pid else "",
                    "pid": pid,
                    "is_app": bool(pid and pid in app_pids),
                    "underrun_count": underrun_val,
                    "frame_count": frmcnt_val,
                    "server_frames": server_val,
                    "performance_modes": [current_thread_mode] if current_thread_mode else [],
                }
                # Deduplicate repeated AudioFlinger dump sections by (track_id, pid), keeping the latest row.
                key = (track_id, pid) if track_id is not None else ("row", i)
                if key not in tracks_by_key:
                    tracks_order.append(key)
                tracks_by_key[key] = entry
                i += 1
            continue
        i += 1
    return [tracks_by_key[k] for k in tracks_order], thread_modes


def parse_flinger(path, pid_path):
    text = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
    app_pids = set(pid_path.read_text(encoding="utf-8", errors="replace").split()) if pid_path.exists() else set()
    tracks, thread_modes = parse_tabular_tracks(text, app_pids)

    # Also parse key-value Track blocks when present
    kv_tracks = []
    current = None
    for raw in text.splitlines():
        line = raw.rstrip()
        if TRACK_START.match(line):
            current = {
                "client": "",
                "pid": None,
                "is_app": False,
                "underrun_count": None,
                "frame_count": None,
                "performance_modes": [],
            }
            kv_tracks.append(current)
        elif current is not None and CLIENT_NAME.search(line):
            current["client"] = line.strip()
            if PKG in line:
                current["is_app"] = True
        elif current is not None and PKG in line:
            current["client"] = (current["client"] + " " + line.strip()).strip()
            current["is_app"] = True
        if current is None:
            continue
        m = UNDERRUN.search(line)
        if m:
            current["underrun_count"] = int(m.group(1))
        m = FRAME_COUNT.search(line)
        if m:
            current["frame_count"] = int(m.group(1))
        m = PERF_MODE.search(line)
        if m:
            mode = m.group(1).strip()
            if mode not in current["performance_modes"]:
                current["performance_modes"].append(mode)

    # Prefer the tabular parser when it found tracks; only fall back to key-value Track blocks on older dumps.
    all_tracks = tracks if tracks else kv_tracks
    app_tracks = [t for t in all_tracks if t.get("is_app") or PKG in t.get("client", "")]
    selected = app_tracks if app_tracks else all_tracks

    underrun_vals = [int(t["underrun_count"]) for t in selected if t.get("underrun_count") is not None]
    frame_vals = [int(t["frame_count"]) for t in selected if t.get("frame_count") is not None]
    server_vals = [int(t["server_frames"]) for t in selected if t.get("server_frames") is not None]
    underrun = sum(underrun_vals) if underrun_vals else None
    frames = sum(frame_vals) if frame_vals else None
    server_frames = sum(server_vals) if server_vals else None
    modes = []
    for t in selected:
        for mode in t.get("performance_modes", []):
            if mode and mode not in modes:
                modes.append(mode)
    for mode in thread_modes:
        if mode and mode not in modes:
            modes.append(mode)
    for m in PERF_MODE.finditer(text):
        mode = m.group(1).strip()
        if mode not in modes:
            modes.append(mode)

    if underrun is None:
        raw_underruns = [int(m.group(1)) for m in UNDERRUN.finditer(text)]
        if raw_underruns:
            underrun = sum(raw_underruns)
    if frames is None:
        raw_frames = [int(m.group(1)) for m in FRAME_COUNT.finditer(text)]
        if raw_frames:
            frames = sum(raw_frames)

    return {
        "app_pids": sorted(app_pids),
        "app_track_matched": bool(app_tracks),
        "track_count": len(selected),
        "tracks": selected,
        "underrun_count": underrun,
        "frame_count": frames,
        "server_frames": server_frames,
        "performance_modes": modes,
    }


def parse_thermal(path):
    text = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
    statuses = [int(m.group(1)) for m in THERMAL_STATUS.finditer(text)]
    if not statuses:
        statuses = [int(m.group(1)) for m in THERMAL_MSTATUS.finditer(text)]
    return {"status_values": statuses, "max_status": max(statuses) if statuses else None}


def parse_meminfo(path):
    text = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
    m = TOTAL_PSS.search(text)
    if m:
        return {"total_pss_kb": int(m.group(1))}
    totals = TOTAL_LINE.findall(text)
    return {"total_pss_kb": int(totals[-1]) if totals else None}


def snapshot(tag):
    flinger = out_dir / ("audio_flinger_%s.txt" % tag)
    pid = out_dir / ("pid_%s.txt" % tag)
    thermal = out_dir / ("thermalservice_%s.txt" % tag)
    meminfo = out_dir / ("meminfo_%s.txt" % tag)
    return {
        "audio_flinger": parse_flinger(flinger, pid),
        "thermal": parse_thermal(thermal),
        "meminfo": parse_meminfo(meminfo),
        "files": {
            "audio_flinger": str(flinger),
            "pid": str(pid),
            "thermalservice": str(thermal),
            "meminfo": str(meminfo),
        },
    }


before = snapshot("before")
after = snapshot("after")
before_u = before["audio_flinger"]["underrun_count"]
after_u = after["audio_flinger"]["underrun_count"]
if before_u is None or after_u is None:
    summary = {
        "serial": serial,
        "soak_seconds": soak_seconds,
        "timestamp_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "before": before,
        "after": after,
        "underrun_delta": None,
        "passed": False,
        "note": "Could not parse AudioFlinger underrun count in before/after snapshots",
    }
    summary_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary, indent=2))
    print("[G4] ERROR: could not parse AudioFlinger underrun count (see %s)" % summary_path, file=sys.stderr)
    sys.exit(2)

underrun_delta = after_u - before_u
before_s = before["audio_flinger"].get("server_frames")
after_s = after["audio_flinger"].get("server_frames")
before_f = before["audio_flinger"]["frame_count"]
after_f = after["audio_flinger"]["frame_count"]
server_frame_delta = (after_s - before_s) if (before_s is not None and after_s is not None) else None
frame_delta = server_frame_delta if server_frame_delta is not None else ((after_f - before_f) if (before_f is not None and after_f is not None) else None)
pss_before = before["meminfo"]["total_pss_kb"]
pss_after = after["meminfo"]["total_pss_kb"]
pss_delta = (pss_after - pss_before) if (pss_before is not None and pss_after is not None) else None
passed = underrun_delta <= 0

summary = {
    "serial": serial,
    "soak_seconds": soak_seconds,
    "timestamp_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "before": before,
    "after": after,
    "underrun_delta": underrun_delta,
    "frame_delta": frame_delta,
    "performance_modes": after["audio_flinger"]["performance_modes"] or before["audio_flinger"]["performance_modes"],
    "memory_pss_delta_kb": pss_delta,
    "passed": passed,
    "note": (
        "AudioTrack underrun counter reset/rebuilt (delta < 0)" if underrun_delta < 0
        else ("underrun growth detected" if underrun_delta > 0 else "zero AudioTrack underrun growth")
    ),
}
summary_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
print(json.dumps(summary, indent=2))
if underrun_delta > 0:
    print("[G4] FAIL: underrun_delta=%d > 0 (summary: %s)" % (underrun_delta, summary_path), file=sys.stderr)
    sys.exit(1)
print("[G4] PASS: underrun_delta=%d (summary: %s)" % (underrun_delta, summary_path))
sys.exit(0)
PY
  return "$rc"
}

overall=0
if [ "$MODE" = "g1" ] || [ "$MODE" = "all" ]; then
  rc=0
  run_g1 || rc=$?
  if [ "$rc" -ne 0 ] && [ "$overall" -eq 0 ]; then
    overall="$rc"
  fi
fi
if [ "$MODE" = "g4" ] || [ "$MODE" = "all" ]; then
  rc=0
  run_g4 || rc=$?
  if [ "$rc" -ne 0 ] && [ "$overall" -eq 0 ]; then
    overall="$rc"
  fi
fi
exit "$overall"
