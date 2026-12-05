#!/usr/bin/env python3
"""Generate the AutoMix current-vs-target workflow diagram.

The diagram is deliberately source-derived: the left column describes the
vc106 runtime path, the right column is a proposal assembled from the engine's
own open evidence gaps. No runtime claims are made for the right column.

Run: python3 docs/diagrams/automix_compare.py
Then rasterize: ffmpeg -i automix-current-vs-target.svg -frames:v 1 out.png
"""

from __future__ import annotations

import html
from pathlib import Path

W, H = 1920, 1710
BG = "#F3EFE6"
CARD = "#FFFDF7"
INK = "#20262A"
BODY = "#30373B"
MUTED = "#6E6A60"
FAINT = "#8C8577"
LINE = "#D8D1C2"
HAIR = "#EAE3D5"

CURRENT = "#355C7D"
CURRENT_TINT = "#E7EEF3"
TARGET = "#38664C"
TARGET_TINT = "#E7EFE8"
GAP = "#A8641A"
GAP_TINT = "#F6EBDD"

SANS = "Noto Sans, Liberation Sans, DejaVu Sans, sans-serif"
MONO = "DejaVu Sans Mono, Liberation Mono, monospace"

OUT = Path(__file__).with_name("automix-current-vs-target.svg")


def esc(value: str) -> str:
    return html.escape(value, quote=False)


def text(
    x: float,
    y: float,
    value: str,
    *,
    size: float = 14.6,
    weight: int = 400,
    fill: str = BODY,
    anchor: str = "start",
    family: str = SANS,
    spacing: float | None = None,
) -> str:
    extra = f' letter-spacing="{spacing}"' if spacing is not None else ""
    return (
        f'<text x="{x:.1f}" y="{y:.1f}" font-family="{family}" '
        f'font-size="{size}" font-weight="{weight}" fill="{fill}" '
        f'text-anchor="{anchor}"{extra}>{esc(value)}</text>'
    )


def rect(
    x: float,
    y: float,
    w: float,
    h: float,
    *,
    fill: str,
    stroke: str | None = None,
    rx: float = 0,
    dash: str | None = None,
    opacity: float | None = None,
) -> str:
    attrs = [f'x="{x:.1f}"', f'y="{y:.1f}"', f'width="{w:.1f}"', f'height="{h:.1f}"', f'rx="{rx}"']
    attrs.append(f'fill="{fill}"')
    if stroke:
        attrs.append(f'stroke="{stroke}" stroke-width="1.1"')
    if dash:
        attrs.append(f'stroke-dasharray="{dash}"')
    if opacity is not None:
        attrs.append(f'opacity="{opacity}"')
    return f"<rect {' '.join(attrs)}/>"


def line(x1: float, y1: float, x2: float, y2: float, color: str, width: float = 1.2, dash: str | None = None, marker: str | None = None) -> str:
    attrs = [
        f'x1="{x1:.1f}"', f'y1="{y1:.1f}"', f'x2="{x2:.1f}"', f'y2="{y2:.1f}"',
        f'stroke="{color}"', f'stroke-width="{width}"', 'stroke-linecap="round"',
    ]
    if dash:
        attrs.append(f'stroke-dasharray="{dash}"')
    if marker:
        attrs.append(f'marker-end="url(#{marker})"')
    return f"<line {' '.join(attrs)}/>"


def polyline(points: list[tuple[float, float]], color: str, width: float = 1.2, dash: str | None = None, marker: str | None = None) -> str:
    pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in points)
    attrs = [
        f'points="{pts}"', 'fill="none"', f'stroke="{color}"',
        f'stroke-width="{width}"', 'stroke-linejoin="round"', 'stroke-linecap="round"',
    ]
    if dash:
        attrs.append(f'stroke-dasharray="{dash}"')
    if marker:
        attrs.append(f'marker-end="url(#{marker})"')
    return f"<polyline {' '.join(attrs)}/>"


def estimated_width(value: str, size: float, weight: int = 400, mono: bool = False) -> float:
    factor = 0.60 if mono else (0.57 if weight >= 600 else 0.545)
    return len(value) * size * factor


# Stage data: (kicker, title, four body lines, module line)
CURRENT_STAGES = [
    (
        "TRIGGER → HEAD_TAIL / FULL → SONG MAP",
        "Perceive the pair",
        [
            "Next track becomes known; HEAD_TAIL analysis may already be enough to plan.",
            "FULL structure is awaited only while >35 s remains and the prep budget allows.",
            "StructureV2 is DSP-first; a staged ONNX label model is optional, not required.",
            "SongMap carries beat grid, key, vocal mask, lyric spans and section labels.",
        ],
        "TrackAnalyzer · WholeTrackPipeline · StructureV2 · QueueAnalysisWorker",
    ),
    (
        "CATALOG × GEOMETRY × ELIGIBLE ANCHORS",
        "Enumerate transitions",
        [
            "PairPlanner scores the 29-entry catalog across LOOP, BRIDGE and STRAIGHT.",
            "Hard refusals (vocals, build, bass, tempo, harmony, overlap) run before scoring.",
            "Best candidate per recipe is ranked with taste, variety and DJ-level bias.",
            "The top three scores are kept for the Mix Inspector — not as executable backups.",
        ],
        "PairPlanner · CandidateGenerator · PlacementEvaluator · CamelotKey",
    ),
    (
        "ONE TransitionPlanV1, FROZEN",
        "Freeze one plan",
        [
            "The winner freezes exit, entry, geometry, recipe and required stems.",
            "Identity is (outTrack, inTrack, generation); the executor cannot re-plan it.",
            "Re-freeze only on a ≥1-bar shift, broken stem requirement, or FULL upgrade.",
            "If nothing qualifies, a last-resort exit is built on the final phrase downbeat.",
        ],
        "TransitionPlanV1 · TransitionPlanSelector · PlaybackPlanConcretizer",
    ),
    (
        "DECODE → REQUIRED STEMS → RENDERER",
        "Prepare the winner",
        [
            "Only the planned decode windows are fetched; SCNet runs only required stems.",
            "Stems cover the overlap ±1 bar, not the whole track; reuse when possible.",
            "The native renderer is built off-thread; the audio thread only swaps a pointer.",
            "If stems are still missing 2 s before commit, the no-stem variant is chosen.",
        ],
        "StemWindowPlanner · PairPreparer · StemCache · thermal gate",
    ),
    (
        "READY → ARMED → RUNNING → HANDOVER",
        "Run the frozen script",
        [
            "READY is required 4 bars / 6 s before the exit; arming happens then.",
            "Phase aligned at prep; loop deck aligned live; >150 ms handover drift re-seeks.",
            "The frozen script runs; a watchdog can fire an emergency native or classic mix.",
            "Missing the commit point moves the transition to the next eligible phrase.",
        ],
        "MixMachine · LoopArmDriver · AudioKickPhaseAligner · BailFallbackHandler",
    ),
    (
        "TELEMETRY → BOUNDED TASTE → SUITES",
        "Score the outcome",
        [
            "Telemetry V3, Mix History and the Inspector record what actually ran.",
            "Taste learns ±0.30 recipe / genre weights from thumbs, skips and seek-backs.",
            "Golden suites score scripts and host renders; live acceptance is separate.",
            "Learning stays recipe-level; it does not retrain the planner end to end.",
        ],
        "AutomixTelemetry · TasteModel · MixHistoryScreen · golden suites",
    ),
]

TARGET_STAGES = [
    (
        "CONFIDENCE-AWARE, ALWAYS ON",
        "Perceive continuously",
        [
            "Analyze whole tracks ahead of the queue, not only when the next pair is known.",
            "Every field exposes calibrated confidence and coverage; missing stays missing.",
            "Cache features and stems by hash; route models by measured device budget.",
            "Perception is reusable across later decisions, not discarded after one plan.",
        ],
        "content-addressed cache · confidence contract · NPU / CPU router",
    ),
    (
        "NEXT 2–3 TRACKS, K-BEST",
        "Build a transition graph",
        [
            "Build a transition graph for the current track and the next two or three.",
            "Enumerate K executable options per ordered pair, not one winner per recipe.",
            "Score musical fit and execution risk separately, with calibrated weights.",
            "Keep alternatives alive so a late failure has somewhere to go.",
        ],
        "pair graph · K-best search · risk model",
    ),
    (
        "PORTFOLIO, NOT A SINGLE BET",
        "Choose at commit time",
        [
            "Choose at a defined confidence deadline, not as soon as any plan exists.",
            "Optimize phrase-level goals: harmony, vocal handoff, bass, energy, novelty.",
            "Use lookahead so the chosen entry does not strand the following transition.",
            "Freeze a primary and keep a second option armed for the commit point.",
        ],
        "commit-time selection · objective + constraints · plan horizon",
    ),
    (
        "TOP-2 + VERIFIED FALLBACK",
        "Prepare a portfolio",
        [
            "Preprepare the primary, a no-stem fallback, and a second option with headroom.",
            "Warm the stem cache before the pair reaches the commit window.",
            "Dry-run the renderer and verify latency, phase and coverage.",
            "A candidate reaches READY only when its audio and timing are verified.",
        ],
        "portfolio prep · warm cache · readiness verification",
    ),
    (
        "OBSERVE → CORRECT → RECOVER",
        "Perform closed-loop",
        [
            "Observe the audible result on a sample-accurate clock, not just position.",
            "Correct phase, drift and gain through the transition, not only at handover.",
            "Fall back by design: preferred → alternate → simplified → emergency.",
            "Every degradation is explicit, bounded and reported to the listener.",
        ],
        "closed-loop guard · phrase-safe correction · fallback ladder",
    ),
    (
        "OUTCOME → EVAL → POLICY",
        "Evaluate and promote",
        [
            "Compare the real outcome with the intended energy / phase envelope.",
            "Blind listening evaluation decides whether a policy change is actually better.",
            "Personalization stays bounded; promotion needs per-genre regression coverage.",
            "A change ships only when live evidence survives, not because a flag passed.",
        ],
        "outcome labels · offline eval · regression gates",
    ),
]

DELTAS = [
    ("HEAD_TAIL can plan", "calibrated perception"),
    ("one pair, many scores", "2–3 tracks, K-best"),
    ("one frozen plan", "a prepared portfolio"),
    ("winner only", "top-2, verified early"),
    ("frozen script + checks", "continuous correction"),
    ("telemetry, not proof", "evaluation feeds policy"),
]

CARD_X = {0: 48.0, 1: 1082.0}
CARD_W = 790.0
CARD_H = 196.0
BAND_START = 216.0
BAND_STEP = 228.0
CENTER_X = 960.0

parts: list[str] = []
parts.append(f'<svg xmlns="http://www.w3.org/2000/svg" width="{W * 2}" height="{H * 2}" viewBox="0 0 {W} {H}">')
parts.append("<defs>")
for marker, color in (("flowArrow", FAINT), ("gapArrow", GAP), ("currentLoop", CURRENT), ("targetLoop", TARGET)):
    parts.append(
        f'<marker id="{marker}" viewBox="0 0 10 10" refX="8.6" refY="5" '
        f'markerWidth="6.4" markerHeight="6.4" orient="auto">'
        f'<path d="M 0 1.2 L 9 5 L 0 8.8 z" fill="{color}"/></marker>'
    )
parts.append("</defs>")

# Background
parts.append(rect(0, 0, W, H, fill=BG))

# Header
parts.append(text(64, 42, "BITCHORD MIX / AUTOMIX ENGINE", size=11.5, weight=700, fill=MUTED, spacing=2.4))
parts.append(text(64, 88, "How AutoMix works now — and what to aim for", size=38, weight=700, fill=INK))
parts.append(
    text(
        64,
        119,
        "A stage-by-stage comparison of the vc106 runtime against a confidence-aware, portfolio-based target.",
        size=15.4,
        fill=MUTED,
    )
)
parts.append(
    text(
        64,
        144,
        "vc106 · 1.10.1-mix+11 · HEAD 1b45f864 · branch vc106",
        size=11.5,
        fill=FAINT,
        family=MONO,
    )
)

# Legend
parts.append(line(1322, 76, 1358, 76, CURRENT, 3))
parts.append(text(1368, 80, "Current — as built", size=12.5, weight=600, fill=INK))
parts.append(line(1322, 101, 1358, 101, TARGET, 3))
parts.append(text(1368, 105, "Target — proposed workflow", size=12.5, weight=600, fill=INK))
parts.append(line(1322, 126, 1358, 126, GAP, 2, dash="4 4", marker="gapArrow"))
parts.append(text(1368, 130, "the gap to close", size=12.5, weight=600, fill=INK))

parts.append(line(48, 162, 1872, 162, LINE, 1.1))

# Column headings
parts.append(text(48, 192, "CURRENT", size=19, weight=700, fill=CURRENT, spacing=1.4))
parts.append(text(48, 209, "WHAT THE ENGINE DOES TODAY", size=10.5, weight=600, fill=MUTED, spacing=1.6))
parts.append(text(CENTER_X, 192, "WHAT CHANGES", size=10.5, weight=700, fill=MUTED, anchor="middle", spacing=2))
parts.append(text(1082, 192, "TARGET", size=19, weight=700, fill=TARGET, spacing=1.4))
parts.append(text(1082, 209, "WHAT BEST PRACTICE LOOKS LIKE", size=10.5, weight=600, fill=MUTED, spacing=1.6))

# Return loops (behind cards)
parts.append(
    polyline(
        [(48, BAND_START + 5 * BAND_STEP + 110), (24, BAND_START + 5 * BAND_STEP + 110), (24, BAND_START + BAND_STEP + 110), (48, BAND_START + BAND_STEP + 110)],
        CURRENT,
        1.3,
        dash="5 6",
        marker="currentLoop",
    )
)
parts.append(text(13, 990, "bounded taste weights", size=10.5, fill=CURRENT, anchor="middle", spacing=0.8).replace("<text ", '<text transform="rotate(-90 13 990)" '))
parts.append(
    polyline(
        [(1872, BAND_START + 5 * BAND_STEP + 110), (1896, BAND_START + 5 * BAND_STEP + 110), (1896, BAND_START + BAND_STEP + 110), (1872, BAND_START + BAND_STEP + 110)],
        TARGET,
        1.3,
        dash="5 6",
        marker="targetLoop",
    )
)
parts.append(text(1907, 990, "evaluation loop", size=10.5, fill=TARGET, anchor="middle", spacing=0.8).replace("<text ", '<text transform="rotate(90 1907 990)" '))

for i in range(6):
    y = BAND_START + i * BAND_STEP
    # vertical flow arrows between bands
    if i < 5:
        parts.append(line(48 + CARD_W / 2, y + CARD_H + 3, 48 + CARD_W / 2, y + CARD_H + 25, FAINT, 1.3, marker="flowArrow"))
        parts.append(line(1082 + CARD_W / 2, y + CARD_H + 3, 1082 + CARD_W / 2, y + CARD_H + 25, FAINT, 1.3, marker="flowArrow"))

    for col, stages, accent, tint in ((0, CURRENT_STAGES, CURRENT, CURRENT_TINT), (1, TARGET_STAGES, TARGET, TARGET_TINT)):
        x = CARD_X[col]
        kicker, title, body, module = stages[i]
        parts.append(rect(x, y, CARD_W, CARD_H, fill=CARD, stroke=LINE, rx=12))
        parts.append(rect(x, y, 5, CARD_H, fill=accent, rx=2.5))
        # stage badge
        parts.append(rect(x + 18, y + 14, 32, 32, fill=tint, stroke=accent, rx=8))
        parts.append(text(x + 34, y + 36, str(i + 1), size=14, weight=700, fill=accent, anchor="middle"))
        parts.append(text(x + 62, y + 38, title, size=19, weight=700, fill=INK))
        parts.append(text(x + 62, y + 60, kicker, size=9.8, weight=700, fill=accent, spacing=1.35))

        body_size = 13.8
        longest = max(estimated_width(s, body_size) for s in body)
        if longest > CARD_W - 56:
            body_size = max(12.6, body_size * (CARD_W - 56) / longest)
        for row, body_line in enumerate(body):
            parts.append(text(x + 26, y + 90 + row * 22, body_line, size=body_size, fill=BODY))

        parts.append(line(x + 24, y + 168, x + CARD_W - 24, y + 168, HAIR, 1))
        module_size = 10.8
        while estimated_width(module, module_size, mono=True) > CARD_W - 52:
            module_size -= 0.2
        parts.append(text(x + 26, y + 184, module, size=module_size, fill=FAINT, family=MONO))

    # center delta
    src, dst = DELTAS[i]
    parts.append(text(CENTER_X, y + 54, f"DELTA {i + 1:02d}", size=9.2, weight=700, fill=GAP, anchor="middle", spacing=1.8))
    parts.append(text(CENTER_X, y + 82, "FROM", size=8.6, weight=700, fill=FAINT, anchor="middle", spacing=1.6))
    parts.append(text(CENTER_X, y + 101, src, size=13, weight=600, fill=INK, anchor="middle"))
    parts.append(text(CENTER_X, y + 128, "TO", size=8.6, weight=700, fill=GAP, anchor="middle", spacing=1.6))
    parts.append(text(CENTER_X, y + 147, dst, size=13, weight=700, fill=GAP, anchor="middle"))
    parts.append(line(CENTER_X - 58, y + 170, CENTER_X + 52, y + 170, GAP, 1.4, marker="gapArrow"))

# Footer
parts.append(line(48, 1590, 1872, 1590, LINE, 1.1))
parts.append(
    text(
        48,
        1619,
        "Read from source at HEAD 1b45f864. Current panel = runtime behavior observed in vc106; target panel = a design proposal, not shipped behavior.",
        size=11.6,
        fill=MUTED,
    )
)
parts.append(
    text(
        48,
        1641,
        "Keep from the current engine: deterministic frozen plans, typed refusals, kick-phase alignment, handover drift recovery, no-stem degradation and truthful telemetry.",
        size=11.6,
        fill=MUTED,
    )
)
parts.append(
    text(
        48,
        1663,
        "Primary code: djmix-core/planner · app/playback/djmix · shared/playback/smart/structure · shared/playback/loopmix",
        size=10.8,
        fill=FAINT,
        family=MONO,
    )
)

parts.append("</svg>")
OUT.write_text("\n".join(parts) + "\n", encoding="utf-8")
print(f"wrote {OUT} ({OUT.stat().st_size} bytes)")
