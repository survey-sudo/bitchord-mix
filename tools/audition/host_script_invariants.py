"""Python mirror of the canonical deck checks in native/loopmix/loop_mix_host_script.h.

Synthetic fixtures must satisfy the same knot-origin and handover rules the host
rejects. This does not execute audio.
"""

from __future__ import annotations

import math


def _millis(seconds: float) -> int:
    """Half up, as the native validator's std::round and the app's roundToLong (not Python's
    half-to-even round())."""
    value = seconds * 1000.0
    whole = math.floor(value)
    return int(whole) + (1 if value - whole >= 0.5 else 0)


def validate_host_script(script: dict) -> None:
    if script.get("schema") != 1 or not isinstance(script.get("generation"), int) or script.get("generation") < 0:
        raise ValueError("canonical script requires schema=1, non-negative generation, and non-empty planId")
    plan_id = script.get("planId")
    if not isinstance(plan_id, str) or not plan_id.strip():
        raise ValueError("canonical script requires schema=1, non-negative generation, and non-empty planId")
    geometry = script.get("renderGeometry")
    if not isinstance(geometry, dict):
        raise ValueError("renderGeometry must be an object")
    sample_rate = script.get("sampleRateHz")
    if not isinstance(sample_rate, int) or sample_rate <= 0:
        raise ValueError("canonical script sampleRateHz must be a positive integer")
    for key in ("handoverMixSec", "handoverTrackSec", "incomingStartMixSec", "incomingStartTrackSec"):
        value = geometry.get(key)
        if not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0.0:
            raise ValueError(f"renderGeometry.{key} must be a finite non-negative number")
    if not isinstance(geometry.get("highQuality"), bool):
        raise ValueError("renderGeometry.highQuality must be a boolean")
    out = _parse_deck(geometry, "out")
    inbound = _parse_deck(geometry, "inbound")
    _match_region(script, geometry, "out", "outRegion", "OUT", sample_rate, out)
    _match_region(script, geometry, "inbound", "inRegion", "IN", sample_rate, inbound)
    handover = geometry["handoverMixSec"]
    handover_track = geometry["handoverTrackSec"]
    incoming_start = geometry["incomingStartMixSec"]
    incoming_start_track = geometry["incomingStartTrackSec"]
    if (not handover > 0.0 or incoming_start < 0.0 or incoming_start >= handover or handover_track < 0.0 or
            incoming_start_track < 0.0 or out["fadeOutTrackSec"] is not None or inbound["fadeOutTrackSec"] is None or
            abs(inbound["fadeOutTrackSec"] - handover_track) > 1e-9 or not inbound["runOn"] or
            inbound["stopAtMixSec"] + 1e-9 < handover + 0.025 or
            abs(inbound["knotFrames"][-1] - handover * sample_rate) > 1e-6):
        raise ValueError("canonical handover, incoming fade, and terminal knot geometry are inconsistent")
    handover_position = _position_at(inbound, handover * sample_rate)
    derived_track = inbound["regionStartSec"] + _physical(inbound, handover_position) / sample_rate
    expected_start = max(0.0, derived_track - (handover - incoming_start))
    fade_end = _physical(inbound, _position_at(inbound, (handover + 0.025) * sample_rate))
    if (abs(derived_track - handover_track) > 0.5 / sample_rate or
            abs(expected_start - incoming_start_track) > 0.5 / sample_rate or
            inbound["frameCount"] + 1.0 < fade_end):
        raise ValueError("canonical incoming source map does not cover handover and physical fade geometry")
    knots = script.get("knots")
    if knots not in (None, []):
        raise ValueError("canonical scripts must keep executable knots in renderGeometry, not legacy knots")
    if script.get("loopBounds") is not None:
        raise ValueError("canonical scripts must keep loop setup in renderGeometry, not loopBounds")


def _parse_deck(geometry: dict, name: str) -> dict:
    value = geometry.get(name)
    if not isinstance(value, dict):
        raise ValueError(f"renderGeometry.{name} must be an object")
    frame_count = value.get("frameCount")
    if type(frame_count) is not int or frame_count <= 0:
        raise ValueError(f"renderGeometry.{name}.frameCount must be a positive Int")
    frames = value.get("knotFrames")
    positions = value.get("knotPositions")
    if (not isinstance(frames, list) or not isinstance(positions, list) or len(frames) < 2 or
            len(frames) != len(positions)):
        raise ValueError(f"renderGeometry.{name} requires equal knotFrames/knotPositions arrays with at least two points")
    parsed_frames: list[float] = []
    parsed_positions: list[float] = []
    for frame, position in zip(frames, positions):
        if not isinstance(frame, (int, float)) or not isinstance(position, (int, float)):
            raise ValueError(f"renderGeometry.{name} knot values must all be finite numbers")
        if not math.isfinite(frame) or not math.isfinite(position):
            raise ValueError(f"renderGeometry.{name} knot values must all be finite numbers")
        if parsed_frames and not frame > parsed_frames[-1]:
            raise ValueError(f"renderGeometry.{name} knotFrames must be strictly increasing")
        if abs(frame) > 9.0e15 or abs(position) > 9.0e15 or position < 0.0 or (
                parsed_positions and position < parsed_positions[-1]):
            raise ValueError(
                f"renderGeometry.{name} knot frame/position is outside safe range or positions are not non-negative/non-decreasing")
        parsed_frames.append(float(frame))
        parsed_positions.append(float(position))
    if parsed_frames[0] != 0.0 or parsed_positions[0] >= frame_count:
        raise ValueError(f"renderGeometry.{name} knot map must start at mix frame 0 inside the decoded region")
    advancing = False
    for index in range(1, len(parsed_frames)):
        dt = parsed_frames[index] - parsed_frames[index - 1]
        dp = parsed_positions[index] - parsed_positions[index - 1]
        if dp == 0.0 and name == "inbound" and not advancing:
            continue
        rate = dp / dt
        if (not dp > 0.0 or (not advancing and parsed_positions[index] - parsed_positions[0] <= 0.5) or
                not math.isfinite(rate) or rate < 0.75 - 1e-9 or rate > 1.35 + 1e-9):
            raise ValueError(f"renderGeometry.{name} knot map has a non-advancing or unsupported source rate")
        advancing = True
    if not advancing:
        raise ValueError(f"renderGeometry.{name} knot map has no advancing segment")
    if not isinstance(value.get("runOn"), bool):
        raise ValueError(f"renderGeometry.{name}.runOn must be a boolean")
    for field in ("stopAtMixSec", "prerollSec", "levelGain", "regionStartSec"):
        number = value.get(field)
        if not isinstance(number, (int, float)) or not math.isfinite(number):
            raise ValueError(f"renderGeometry.{name}.{field} must be a finite number")
    stop_at = float(value["stopAtMixSec"])
    preroll = float(value["prerollSec"])
    level = float(value["levelGain"])
    region_start = float(value["regionStartSec"])
    if stop_at <= 0.0 or preroll < 0.0 or preroll > 4.0 or level < 0.0 or level > 4.0:
        raise ValueError(f"renderGeometry.{name} has out-of-range deck setup values")
    if region_start < 0.0:
        raise ValueError(f"renderGeometry.{name}.regionStartSec must be non-negative")
    fade = value.get("fadeOutTrackSec", "missing")
    if fade == "missing":
        raise ValueError(f"renderGeometry.{name}.fadeOutTrackSec is required (null means no fade)")
    if fade is not None and (not isinstance(fade, (int, float)) or not math.isfinite(fade) or fade < 0.0):
        raise ValueError(f"renderGeometry.{name}.fadeOutTrackSec must be null or a finite non-negative number")
    return {
        "frameCount": frame_count,
        "knotFrames": parsed_frames,
        "knotPositions": parsed_positions,
        "runOn": value["runOn"],
        "stopAtMixSec": stop_at,
        "prerollSec": preroll,
        "levelGain": level,
        "regionStartSec": region_start,
        "fadeOutTrackSec": None if fade is None else float(fade),
        "loopStartFrame": value.get("loopStartFrame", 0),
        "loopEndFrame": value.get("loopEndFrame", 0),
        "releaseAtFrame": value.get("releaseAtFrame"),
    }


def _match_region(script, geometry, setup_key, region_key, deck, sample_rate, setup) -> None:
    region = script.get(region_key)
    if not isinstance(region, dict) or region.get("deck") != deck:
        raise ValueError(f"canonical {region_key} has missing trackId or incorrect deck")
    pcm = region.get("pcmPath")
    if not isinstance(pcm, str) or not pcm.startswith("/"):
        raise ValueError(f"canonical {region_key}.pcmPath must be an absolute path")
    if region.get("sampleRateHz") != sample_rate:
        raise ValueError(f"canonical {region_key} sampleRateHz must match script sampleRateHz")
    expected_end = (setup["regionStartSec"] + setup["frameCount"] / sample_rate) * 1000.0
    if abs(region.get("endMs", -1) - expected_end) > 0.500001:
        raise ValueError(f"renderGeometry.{setup_key} deck setup does not match its AudioRegionRef projections")
    expected_stop = _millis(setup["stopAtMixSec"])
    if abs(region.get("stopAtMixMs", 0) - expected_stop) > 0.5:
        raise ValueError(f"renderGeometry.{setup_key} deck setup does not match its AudioRegionRef projections")


def _position_at(setup: dict, frame: float) -> float:
    frames = setup["knotFrames"]
    positions = setup["knotPositions"]
    if frame >= frames[-1]:
        rate = 1.0 if setup["runOn"] else max(0.85, min(1.15, (positions[-1] - positions[-2]) / (frames[-1] - frames[-2])))
        return positions[-1] + (frame - frames[-1]) * rate
    for index, knot in enumerate(frames):
        if knot > frame:
            lo = max(0, index - 1)
            hi = index
            span = frames[hi] - frames[lo]
            fraction = 0.0 if span == 0.0 else (frame - frames[lo]) / span
            return positions[lo] + (positions[hi] - positions[lo]) * fraction
    return positions[-1]


def _physical(setup: dict, position: float) -> float:
    loop = setup["loopEndFrame"] - setup["loopStartFrame"]
    release = setup["releaseAtFrame"]
    if loop <= 0.0 or position < setup["loopEndFrame"]:
        return position
    if release is None or position < release:
        return setup["loopStartFrame"] + (position - setup["loopStartFrame"]) % loop
    return setup["loopEndFrame"] + position - release
