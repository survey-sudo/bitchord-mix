#!/usr/bin/env python3
"""Detect a settled B -> A -> B reversal in one portrait, static-cover handoff.

Record from stable A through stable B with no navigation. Exit 1 for a flash,
2 for unreadable/insufficient evidence. Only timestamps and counts leave the decoder.
"""
import argparse
import json
import math
from pathlib import Path
import subprocess


def distance(a, b):
    return sum(abs(x - y) for x, y in zip(a, b)) / len(a)


def inspect(times, frames):
    if len(times) != len(frames) or len(times) < 6:
        raise ValueError("missing frames or timestamps")
    if not all(math.isfinite(t) for t in times) or any(a >= b for a, b in zip(times, times[1:])):
        raise ValueError("invalid presentation timestamps")
    a, b = frames[0], frames[-1]
    span = distance(a, b)
    # Reject low contrast or moving references instead of declaring a clean run.
    if span < 12 or any(distance(x, a) > span * .2 for x in frames[:3]) or any(
            distance(x, b) > span * .2 for x in frames[-3:]):
        raise ValueError("need two stable, visually distinct covers")
    landed = False
    reversal = None
    flashes = []
    for i, frame in enumerate(frames):
        if distance(frame, b) <= .2 * span:
            if reversal is not None:
                flashes.append(dict(first_frame=reversal, frames=i-reversal,
                                    start_s=times[reversal], duration_ms=round(1000*(times[i]-times[reversal]))))
                reversal = None
            landed = True
        elif landed and reversal is None and distance(frame, a) <= .2 * span:
            reversal = i
    return flashes


def check(path):
    # Use original presentation times even when the capture has variable frame rate.
    stamps = subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
        "frame=best_effort_timestamp_time", "-of", "json", str(path)])
    times = [float(f["best_effort_timestamp_time"]) for f in json.loads(stamps)["frames"]]
    # The upper central strip excludes status, text, transport controls and seek bar.
    raw = subprocess.check_output([
        "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", str(path), "-map", "0:v:0",
        "-vf", "scale=24:40:flags=area,format=rgb24,crop=20:7:2:8,setpts=N/TB",
        "-fps_mode", "passthrough", "-f", "rawvideo", "-"])
    size = 20 * 7 * 3
    if len(raw) != len(times) * size:
        raise ValueError("incomplete decode")
    flashes = inspect(times, [raw[i:i+size] for i in range(0, len(raw), size)])
    gap = max(b-a for a, b in zip(times, times[1:]))
    if not flashes and gap > .100:
        raise ValueError("frame gap exceeds 100 ms")
    return dict(frames=len(times), max_gap_ms=round(1000*gap), reversals=flashes)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("clip", type=Path, nargs="+")
    status = 0
    for index, path in enumerate(parser.parse_args().clip, 1):
        try:
            result = check(path.resolve())
            print(json.dumps(dict(clip=index, **result)))
            if result["reversals"]:
                status = max(status, 1)
        except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as exc:
            print(json.dumps(dict(clip=index, inconclusive=str(exc))))
            status = 2
    return status


if __name__ == "__main__":
    raise SystemExit(main())
