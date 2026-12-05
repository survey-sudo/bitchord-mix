#!/usr/bin/env python3
"""Inventory Markdown context and verify this cleanup's preservation receipts.

No dependencies, network calls, package installation, or engine/build actions.
`inventory` rewrites only the generated document register. `check` is read-only.
"""

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
from urllib.parse import quote


ROOT = Path(__file__).resolve().parents[2]
HANDOFF = ROOT.parent / "handoff"
KNOWLEDGE = ROOT / "docs" / "knowledge"
BACKUP = HANDOFF / "archive" / "context-cleanup-20261128T143103Z"
SKIP_DIRS = {".git", ".gradle", ".kotlin", ".cxx", ".externalNativeBuild",
             "build", "node_modules", "third_party", ".venv", "venv",
             "__pycache__", "vendor", "target", "dist", "_deps"}
GENERATED = {KNOWLEDGE / "DOCUMENT_REGISTER.md"}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def markdown_files(base):
    if not base.is_dir():
        return
    for directory, children, files in os.walk(base):
        children[:] = sorted(name for name in children
                             if name not in SKIP_DIRS
                             and not name.startswith("context-cleanup-"))
        for name in sorted(files):
            path = Path(directory) / name
            if path.suffix.lower() == ".md" and path not in GENERATED:
                yield path


def classify(path):
    if path.is_relative_to(ROOT):
        rel = path.relative_to(ROOT).as_posix()
        if rel in {"AGENTS.md", "CLAUDE.md", "GEMINI.md", "REPOSITORY.md"}:
            return "ENTRY / POLICY", "Shared startup instructions and repository identity."
        if rel == "docs/knowledge/START_HERE.md":
            return "CURRENT ENTRY", "Documentation reading order and owner intent."
        if rel == "docs/knowledge/CURRENT_STATE.md":
            return "SCOPED SNAPSHOT", "Facts and limits tied to the recorded source commit."
        if rel == "docs/knowledge/APPLE_MUSIC_UNDERSTANDING_REVIEW.md":
            return "SOURCE REVIEW", "Official API/sample review with explicit platform and evidence limits; not an implementation order."
        if rel == "CURRENT_TRUTH.md":
            return "REDIRECT", "Old ledger retained in the cleanup archive."
        if rel.startswith(("ai-studio-transcript/", "vc102-spec/")):
            return "HISTORICAL SOURCE", "Original numbered documents are preserved verbatim; not fresh orders."
        if rel.startswith(".pipeline/"):
            return "HISTORICAL PLAN", "Prior run; approval labels do not authorize a new task."
        if rel.startswith(".slim/deepwork/"):
            return "RETIRED RESUME", "Former task/session record, not current activity."
        if rel.startswith(("archive/", "docs/validation/")):
            return "HISTORICAL EVIDENCE", "Use only with original version, provenance, and scope."
        if rel in {"docs/adr/0004-version-scheme.md", "docs/adr/0010-musicality-first-and-brake-rationing.md"}:
            return "SUPERSEDED POLICY", "Current version declaration or FX guard supersedes this old policy."
        if rel.startswith("docs/adr/"):
            return "ADR REFERENCE", "Architectural rationale; read directory status and verify current code."
        if rel == "docs/NPU.md":
            return "FUTURE DESIGN", "Withdrawal banner qualifies the proposed add-on design."
        if rel.startswith("docs/") and path.name in {
            "ARCHITECTURE.md", "ENGINE_CONTRACTS.md", "MIXMACHINE.md", "QUALITY.md",
            "RECIPES.md", "RELEASE.md", "TUNING.md"}:
            return "AE3 REFERENCE", "Known stale details; not present release/acceptance evidence."
        if rel == "docs/web-app-build-prompt.md":
            return "OTHER-SCOPE BRIEF", "Web-player brief; not an AutoMix Android work order."
        if rel.startswith("handoff-site/"):
            return "DERIVED PRESENTATION", "Presentation of source claims, not independent verification."
        if rel == "OBSIDIAN_SETUP.md":
            return "SETUP REFERENCE", "Local connector setup and optional sync routes; no vault connected."
        return "TASK REFERENCE", "Open only when relevant; verify commands and capability claims."
    if path.is_relative_to(HANDOFF):
        rel = path.relative_to(HANDOFF).as_posix()
        if path.name == "START_HERE.md" and path.parent == HANDOFF:
            return "ENTRY REDIRECT", "Points to the repository reading order."
        if path.parent == HANDOFF and path.name in {
            "ORCHESTRATOR_PROMPT.md", "ORCHESTRATOR_PROMPT_NEXT.md",
            "AUTOMIX_RESTART_BRIEF_2026-11-27.md"}:
            return "RETIRED PROMPT", "Compatibility notice; original retained in archive."
        if rel.startswith("gate-a-vc101/"):
            return "SCOPED DIAGNOSTIC", "vc101 experiment evidence; keep report limitations."
        if rel.startswith("research/"):
            return "RESEARCH CAPTURE", "Dated external source/capture; read the curated review before importing raw context."
        if rel.startswith("vc103-spec/"):
            return "HISTORICAL SOURCE", "Earlier vc103 prompt retained; not a vc104 work order."
        return "HISTORICAL HANDOFF", "Earlier version/task; use source evidence without replaying instructions."
    return "HOST REFERENCE", "Host setup/consolidation history; recheck present state."


def paths():
    found = set(markdown_files(ROOT)) | set(markdown_files(HANDOFF))
    found.update(p for p in ROOT.parent.glob("*.md")
                 if any(word in p.read_text(errors="replace").lower()
                        for word in ("bitchord", "automix", "vc94", "vc103")))
    return sorted(found)


def inventory():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    rows = []
    counts = Counter()
    for path in paths():
        status, reason = classify(path)
        counts[status] += 1
        label = path.relative_to(ROOT).as_posix() if path.is_relative_to(ROOT) else str(path)
        href = os.path.relpath(path, KNOWLEDGE) if path.is_relative_to(ROOT) else str(path)
        rows.append(f"| [{label}]({quote(href, safe='/.-_')}) | {status} | {reason} | `{digest(path)[:16]}` |")
    stamp = datetime.now(timezone.utc).isoformat(timespec="seconds")
    text = ["# Document register", "", "Generated inventory; do not preload the entire register into every task.",
            "Read [START_HERE.md](START_HERE.md) and select references by scope.", "",
            f"Observed source HEAD: `{head}`. Generated: `{stamp}`.",
            "Classification applies to documentation, not execution/test success.",
            "Original preservation receipts are in the cleanup archive's MANIFEST.json.",
            "The archive's backup copies are omitted from this register to avoid duplicate context.", "",
            f"Indexed Markdown files: **{len(rows)}**.", "",
            "| Status | Files |", "| --- | ---: |"]
    text += [f"| {status} | {count} |" for status, count in sorted(counts.items())]
    text += ["", "| Document | Status | Use / limit | SHA-256 prefix |",
             "| --- | --- | --- | --- |", *rows, ""]
    KNOWLEDGE.mkdir(parents=True, exist_ok=True)
    (KNOWLEDGE / "DOCUMENT_REGISTER.md").write_text("\n".join(text))
    print(json.dumps({"indexed_files": len(rows), "statuses": dict(counts),
                      "register": str(KNOWLEDGE / "DOCUMENT_REGISTER.md")}, indent=2))


def check():
    errors = []
    for relative in ["AGENTS.md", "CLAUDE.md", "GEMINI.md", "CURRENT_TRUTH.md",
                     "docs/knowledge/START_HERE.md", "docs/knowledge/CURRENT_STATE.md",
                     "docs/knowledge/DOCUMENT_REGISTER.md"]:
        path = ROOT / relative
        if not path.is_file():
            errors.append(f"missing entrypoint: {relative}")
    manifest_path = BACKUP / "MANIFEST.json"
    backups = protected = 0
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text())
        for record in manifest["records"]:
            backup = Path(record["backup"])
            if not backup.is_file() or digest(backup) != record["sha256"]:
                errors.append(f"backup changed/missing: {backup}")
            else:
                backups += 1
            if record["preserve_verbatim"]:
                original = Path(record["original"])
                if not original.is_file() or digest(original) != record["sha256"]:
                    errors.append(f"verbatim source changed/missing: {original}")
                else:
                    protected += 1
        ledger = BACKUP / "repo/CURRENT_TRUTH.ledger.md"
        before = next(r for r in manifest["records"] if r["original"] == str(ROOT / "CURRENT_TRUTH.md"))
        if not ledger.is_file() or digest(ledger) != before["sha256"]:
            errors.append("retired ledger no longer matches original")
    else:
        print("NOTE: machine-local preservation archive is not available on this checkout.")
    for relative in [".slim/deepwork/bitchord-mix1/progress.md",
                     ".slim/deepwork/ses_de9ee2d51ffeoFCAD97GsQ08Mp.md"]:
        path = ROOT / relative
        if path.is_file() and not path.read_text().startswith("status: archived\n"):
            errors.append(f"stale resume record is not retired: {relative}")
    print(json.dumps({"backup_hashes_verified": backups, "verbatim_sources_verified": protected,
                      "errors": errors}, indent=2))
    return 1 if errors else 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["inventory", "check"])
    args = parser.parse_args()
    if args.command == "inventory":
        inventory()
    else:
        raise SystemExit(check())
