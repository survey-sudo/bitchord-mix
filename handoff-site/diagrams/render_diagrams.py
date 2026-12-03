#!/usr/bin/env python3
"""Draw the AutoMix explanation as SVG and PNG without a chat diagram renderer."""

from html import escape
from pathlib import Path
import subprocess
import textwrap


OUTPUT = Path(__file__).resolve().parent
INK = "#243d37"
MUTED = "#60726d"
LINE = "#bdccc5"
PAPER = "#fffdf6"
BLUE = "#e8f0f6"
GREEN = "#eef3dd"
PEACH = "#fcf0e2"
ROSE = "#f6e7e3"


def wrap(text, width, size=18):
    result = []
    for paragraph in text.split("\n"):
        result.extend(textwrap.wrap(paragraph, max(8, int(width / (size * 0.56))),
                                    break_long_words=False, break_on_hyphens=False) or [""])
    return result


class Canvas:
    def __init__(self, width, title, description):
        self.width = width
        self.title = title
        self.description = description
        self.parts = []

    def rect(self, x, y, width, height, fill=PAPER, stroke=LINE, radius=12):
        self.parts.append(f'<rect x="{x}" y="{y}" width="{width}" height="{height}" '
                          f'rx="{radius}" fill="{fill}" stroke="{stroke}"/>')

    def text(self, x, y, text, size=18, color=INK, weight=400, anchor="start", mono=False):
        face = "DejaVu Sans Mono" if mono else "DejaVu Sans"
        self.parts.append(f'<text x="{x}" y="{y}" font-family="{face}" '
                          f'font-size="{size}" font-weight="{weight}" fill="{color}" '
                          f'text-anchor="{anchor}">{escape(text)}</text>')

    def text_lines(self, x, y, lines, size=18, **kwargs):
        for i, line in enumerate(lines):
            self.text(x, y + i * (size + 7), line, size=size, **kwargs)

    def path(self, d, stroke=MUTED, arrow=False, dashed=False):
        marker = ' marker-end="url(#arrow)"' if arrow else ""
        dash = ' stroke-dasharray="7 6"' if dashed else ""
        self.parts.append(f'<path d="{d}" fill="none" stroke="{stroke}" '
                          f'stroke-width="1.7" stroke-linejoin="round"{marker}{dash}/>')

    def header(self, number, title, subtitle, tag, tag_width=260):
        self.text(48, 42, f"BITCHORD MIX  /  ENGINE MAP {number}", 13, mono=True, color=MUTED)
        self.text(48, 93, title, 34, weight=600)
        self.text_lines(48, 128, wrap(subtitle, self.width - 96, 17), size=17, color=MUTED)
        self.rect(self.width - tag_width - 48, 22, tag_width, 32, fill=GREEN, radius=16)
        self.text(self.width - tag_width / 2 - 48, 43, tag, 12, anchor="middle", mono=True)

    def save(self, name, height):
        defs = '<defs><marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" '
        defs += 'markerWidth="8" markerHeight="8" orient="auto-start-reverse">'
        defs += f'<path d="M 0 0 L 10 5 L 0 10 z" fill="{MUTED}"/></marker></defs>'
        title = f'<title id="title">{escape(self.title)}</title>'
        desc = f'<desc id="desc">{escape(self.description)}</desc>'
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.width}" height="{height}" '
               f'viewBox="0 0 {self.width} {height}" role="img" aria-labelledby="title desc">'
               + title + desc + defs
               + f'<rect width="100%" height="100%" fill="{PAPER}"/>'
               + "".join(self.parts) + '</svg>\n')
        source = OUTPUT / f"{name}.svg"
        image = OUTPUT / f"{name}.png"
        source.write_text(svg, encoding="utf-8")
        subprocess.run(["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                        "-i", str(source), "-frames:v", "1", "-threads", "1", str(image)], check=True)
        print(f"{name}: {self.width}x{height}, SVG={source.stat().st_size}, PNG={image.stat().st_size} bytes")


class Sequence:
    def __init__(self, canvas, participants):
        self.c = canvas
        self.participants = participants
        self.centers = [140 + i * ((canvas.width - 280) / (len(participants) - 1))
                        for i in range(len(participants))]
        self.y = 264
        self.number = 0
        self.lanes = []
        self.group_start = 0
        self.group_index = 0
        self.group_color = PAPER
        for x, (label, detail) in zip(self.centers, participants):
            canvas.rect(x - 104, 182, 208, 64, fill=BLUE, stroke=LINE)
            canvas.text(x, 208, label, size=17, weight=600, anchor="middle")
            canvas.text(x, 231, detail, size=12, color=MUTED, anchor="middle")
    def start(self, title, color):
        self.group_start = self.y
        self.group_index = len(self.c.parts)
        self.group_color = color
        self.c.parts.append("")
        self.c.text(48, self.y + 28, title, size=12, mono=True, weight=600, color=MUTED)
        self.y += 54

    def end(self):
        self.y += 12
        self.c.parts[self.group_index] = (
            f'<rect x="28" y="{self.group_start}" width="{self.c.width - 56}" '
            f'height="{self.y - self.group_start}" rx="12" fill="{self.group_color}" '
            f'stroke="{LINE}"/>')
        self.lanes.append((self.group_start + 42, self.y - 12))
        self.y += 14

    def message(self, source, target, label, returning=False):
        a, b = self.centers[source], self.centers[target]
        width = max(175, abs(b - a) - 34)
        lines = wrap(label, width, 17)
        text_height = len(lines) * 24
        middle = (a + b) / 2
        top = self.y
        self.c.rect(middle - width / 2 - 6, top - 2, width + 12, text_height + 7,
                    fill=self.group_color, stroke="none", radius=4)
        self.c.text_lines(middle, top + 17, lines, size=17, anchor="middle")
        arrow_y = top + text_height + 13
        self.c.path(f"M {a} {arrow_y} L {b} {arrow_y}", arrow=True, dashed=returning)
        self.number += 1
        self.c.parts.append(f'<circle cx="{a}" cy="{arrow_y}" r="10" fill="{INK}"/>')
        self.c.text(a, arrow_y + 4, str(self.number), 10, color=PAPER, anchor="middle", weight=600)
        self.y = arrow_y + 22

    def note(self, first, last, label, fill=PAPER):
        left = self.centers[first] - 100
        right = self.centers[last] + 100
        lines = wrap(label, right - left - 30, 16)
        height = 24 * len(lines) + 24
        self.c.rect(left, self.y, right - left, height, fill=fill, radius=8)
        self.c.text_lines((left + right) / 2, self.y + 25, lines, size=16, anchor="middle")
        self.y += height + 18

    def finish(self, footer):
        bottom = self.y
        # Place lifelines after each phase background, beneath that phase's messages.
        for start, end in reversed(self.lanes):
            index = next(i for i, item in enumerate(self.c.parts)
                         if item.startswith('<rect x="28"') and f'y="{start - 42}"' in item)
            lifelines = ''.join(f'<path d="M {x} {start} V {end}" stroke="{LINE}" '
                                'stroke-width="1" stroke-dasharray="4 6"/>' for x in self.centers)
            self.c.parts.insert(index + 1, lifelines)
        for x, (label, _) in zip(self.centers, self.participants):
            self.c.rect(x - 104, bottom, 208, 43, fill=BLUE)
            self.c.text(x, bottom + 27, label, size=16, weight=600, anchor="middle")
        footer_lines = wrap(footer, self.c.width - 96, 15)
        self.c.text_lines(48, bottom + 83, footer_lines, size=15, color=MUTED)
        return int(bottom + 105 + len(footer_lines) * 22)


def current():
    c = Canvas(1400, "Current AutoMix — vc103", "Current code path at commit 08647ea2. The player requests analysis, the planner evaluates recipes and placements, preparation builds a native session, and a single clock renders and hands over both decks.")
    c.header("01", "How ours works today", "Track A is playing. Track B is next. The diagram follows one transition from queue to handover.", "VC103 / 08647EA2", 208)
    s = Sequence(c, [("Player + queue", "Playback and metadata"), ("Analysis + cache", "Track understanding"),
                     ("Planner", "Recipe + cue search"), ("Preparation", "Buffers and lifecycle"),
                     ("Native renderer", "Audible output")])
    s.start("01  /  UNDERSTAND THE TWO SONGS", BLUE)
    s.message(0, 3, "Prepare A → B for the selected DJ mode")
    s.message(3, 1, "Request usable analysis for A and B")
    s.note(0, 2, "Reuse cached analysis; otherwise decode and analyse.\nNirovi: beats / downbeats · Syvenu: vocals\nDSP: energy / key / chroma / loudness · StructureV2: heuristic sections")
    s.message(1, 3, "Return early results, then fuller maps with confidence and coverage", True)
    s.end()
    s.start("02  /  SEARCH WITHIN THE RECIPE CATALOG", PEACH)
    s.message(3, 2, "Request a transition")
    s.note(1, 3, "For each eligible recipe: generate exit / entry / overlap candidates; evaluate vocals, harmony, energy and song arc; rank surviving combinations.")
    s.note(2, 3, "If normal planning refuses: try the last-resort musical exit.\nThe selector can retry after a recipe fails materialization.")
    s.message(2, 3, "Selected frozen plan, or a refusal with its reason", True)
    s.end()
    s.start("03  /  PREPARE A NATIVE SESSION", GREEN)
    s.note(2, 4, "Decode selected stereo windows. Request optional SCNet stems on CPU.\nStems ready: compile the stem version.\nStems late: use the recipe's no-stem variant when available.")
    s.note(2, 4, "Build timing geometry and apply decoded-audio kick-phase correction.\nReady / armed status requires a prepared renderer and usable PCM.")
    s.message(3, 4, "Install PCM, timing and automation")
    s.message(4, 3, "Session prepared", True)
    s.end()
    s.start("04  /  PLAY THE TRANSITION AND HAND OVER", BLUE)
    s.message(0, 4, "Start on the frozen exit cue")
    s.note(2, 4, "One clock renders both decks.\nStem gains → time stretch → EQ / FX → deck sum → true-peak limiter")
    s.message(4, 0, "Mixed audio through the playback sink", True)
    s.note(0, 3, "Adopt B's metadata at the handover point. Native audio continues while B's player is aligned; splice into B, then retire A.")
    s.message(0, 3, "Release buffers; record outcome and optional Flag capture")
    s.end()
    height = s.finish("Reading guide: arrows show requests and returns; boxes show work inside a stage. Failure and recovery paths exist. There is no general preview-and-rerank loop for the musical shortlist in this path.")
    c.save("01-current-vc103", height)


def ideal():
    c = Canvas(1580, "Ideal AutoMix — target architecture", "Proposed target, not implemented capability: perception, musical search and resource scheduling feed actual audio previews; measured results revise candidates before one plan is committed and rendered live.")
    c.header("02", "How the ideal engine would work", "Prepare early, compare musical opportunities, then verify the audio before committing to a transition.", "VC104 / V4 TARGET", 236)
    s = Sequence(c, [("Player + queue", "Context and taste"), ("Perception", "Musical timelines"),
                     ("Optimizer", "Joint musical search"), ("Scheduler", "Time / memory / compute"),
                     ("Renderer", "Preview and live audio"), ("Evidence", "Quality and feedback")])
    s.start("01  /  UNDERSTAND THE MUSIC AND THE AVAILABLE RESOURCES", BLUE)
    s.message(0, 3, "Prepare upcoming songs while A continues playing")
    s.message(3, 1, "Reuse valid maps; schedule missing analysis")
    s.note(0, 2, "Map beats, meter, vocals, local harmony and energy.\nCombine learned structure with signal evidence; retain uncertainty and coverage.\nProtect recognizable intros, phrase endings and final hooks.")
    s.message(1, 2, "Musical timelines for A and B", True)
    s.message(3, 2, "Actual stem availability and preparation budget", True)
    s.message(0, 2, "DJ mode, queue context and listening preferences")
    s.end()
    s.start("02  /  FIND THE BEST MUSICAL OPPORTUNITIES", PEACH)
    s.note(1, 3, "Jointly search exit × entry × overlap × feasible move.\nCompare vocal seams, buildup arrivals, local harmony, groove and retained song material.\nKeep several strong, distinct candidates.")
    s.message(2, 3, "Prepare only the windows the shortlist needs")
    s.note(3, 5, "Bound heavy jobs and memory. Reuse buffers.\nChoose CPU / GPU / NPU using device measurements; protect audio deadlines.")
    s.message(3, 4, "Provide PCM and available stems")
    s.end()
    s.start("03  /  PREVIEW, MEASURE AND REVISE — BEFORE LIVE PLAYBACK", GREEN)
    s.message(2, 4, "Render candidate previews off the audio thread")
    s.message(4, 5, "Preview audio + separate deck contributions")
    s.note(3, 5, "Check beat lock, vocal collision, bass ownership, level continuity, phrase landing and song material preserved.")
    s.message(5, 2, "Actual results, uncertainty and failure reasons", True)
    s.note(1, 3, "Revise timing / curves / move and compare again within the deadline.\nSelect the best verified candidate and a validated degraded variant.", fill=GREEN)
    s.message(2, 4, "Freeze one executable plan")
    s.message(4, 0, "Fully prepared transition at a known musical cue", True)
    s.end()
    s.start("04  /  EXECUTE, HAND OVER AND PRESERVE WHAT WORKED", BLUE)
    s.message(0, 4, "Start at the selected musical boundary")
    s.note(2, 4, "One sample clock executes both decks.\nPreserve vocal seams, bass ownership and phrase / tempo trajectory.\nUse only the processing this transition earns.")
    s.message(4, 0, "Continuous audio; separate metadata handover; aligned continuation into B", True)
    s.message(4, 5, "Actual timing, underruns and captured output")
    s.message(0, 5, "Listening feedback, ratings and Flag reports")
    s.note(3, 5, "Preserve successful reference mixes.\nDevelopment uses regression renders and blind auditions to protect musical quality.")
    s.end()
    height = s.finish("Target architecture, not a claim of perfection: audio measurements catch defined faults; listening establishes taste. Model, accelerator and language choices must earn their place through measured results.")
    c.save("02-ideal-target", height)


def musical():
    c = Canvas(1400, "Inside the ideal musical optimizer", "Five musical opportunities feed candidate previews. Failed timing, clash or landing checks cause revision; a verified candidate is committed and preserved as reference evidence.")
    c.header("03", "How it chooses the musical connection", "The question is what these two songs can do together. The move follows from that opportunity.", "TARGET DECISION FLOW", 266)

    def box(x, y, width, height, title, body, fill=PAPER):
        c.rect(x, y, width, height, fill=fill)
        c.text(x + 22, y + 35, title, size=20, weight=600)
        c.text_lines(x + 22, y + 66, wrap(body, width - 44, 17), size=17, color=MUTED)

    box(355, 192, 690, 104, "Read the two musical timelines", "What is happening now? What phrase, vocal or arrival comes next?", BLUE)
    c.path("M 700 296 V 324", arrow=True)
    box(355, 334, 690, 104, "Find promising pairs of windows", "A's exit ↔ B's entry, with feasible overlaps and stem / EQ options.", PEACH)

    choices = [
        (48, 500, "Vocal-pocket blend", "A finishes singing before B starts. Let A's phrase ride over B's instrumental runway."),
        (503, 500, "Instrumental swap", "A's groove fits under B's vocal. Remove A's vocal and keep its useful groove."),
        (958, 500, "Buildup / drop alignment", "Both songs build toward a release. Make the musical arrivals meet on the right phrase."),
        (275, 722, "Natural acoustic blend", "Compatible harmony and organic timing. Follow phrasing without forcing a rigid grid."),
        (730, 722, "Percussive / echo bridge", "Keys clash or the tempo gap is large. Avoid overlapping incompatible musical material."),
    ]
    c.path("M 700 438 V 470 H 248 V 488", arrow=True)
    c.path("M 700 470 H 703 V 488", arrow=True)
    c.path("M 700 470 H 1158 V 488", arrow=True)
    c.path("M 700 438 H 24 V 690 H 475 V 710", arrow=True)
    c.path("M 1045 386 H 1376 V 690 H 930 V 710", arrow=True)
    for x, y, title, body in choices:
        box(x, y, 400, 176, title, body, GREEN)

    # Keep the top-row connections in the outer gutters, away from lower-row text.
    c.path("M 248 676 V 704 H 248 V 940 H 700")
    c.path("M 703 676 V 704 H 703 V 940")
    c.path("M 1158 676 V 704 H 1158 V 940 H 700")
    c.path("M 475 898 V 940")
    c.path("M 930 898 V 940")
    c.path("M 700 940 V 968", arrow=True)
    box(355, 980, 690, 110, "Render and compare the strongest candidates", "Use the actual audio engine; retain separate deck contributions for checks.", BLUE)
    c.path("M 700 1090 V 1118", arrow=True)
    box(355, 1130, 690, 116, "Does the audio deliver the intended result?", "Check timing, clash, landing and continuity — within the resource budget.", PEACH)
    c.path("M 355 1188 H 12 V 452 H 330 V 386 H 343", arrow=True)
    c.rect(39, 1055, 265, 68, fill=ROSE, stroke="none")
    c.text(171, 1081, "REVISE", 13, mono=True, anchor="middle", weight=600)
    c.text(171, 1107, "Cues / overlap / processing", 16, anchor="middle")
    c.path("M 700 1246 V 1295", arrow=True)
    c.text(722, 1279, "PASS", 13, mono=True, color=MUTED)
    box(355, 1306, 690, 115, "Commit the transition", "Keep the successful result as regression evidence. Listening still judges taste.", GREEN)
    c.text(48, 1470, "These are candidate moves, not rigid bins: joint scoring compares their actual fit before commitment.", size=16, color=MUTED)
    c.save("03-musical-decisions", 1510)


if __name__ == "__main__":
    current()
    ideal()
    musical()
