# Archive material

Historical reference only — not current instructions, task lists or acceptance
evidence. Old approvals, "active" labels, paths and release claims apply to their
original run; they do not resume work or override the owner. See the repository
[AGENTS.md](../AGENTS.md) for current guidance.

This folder holds historical documentation and forensic evidence, kept in the
repository so the material stays discoverable without entering the default agent
context. Nothing here is loaded automatically.

| Folder | Contents |
| --- | --- |
| `docs/` | Original handovers, diagnoses, build reports, release notes and agent instructions |
| `patches/` | djmix / expanded / paused / graceful-exit patches |
| `tools/` | Telemetry diff, dataviz, APK audit and device verification scripts |
| `refs/` | Apple Music AutoMix research (md + pdf) and the engineering zip |
| `screenshots/` | Device screenshots from the original archive |
| `knowledge/` | Retired `START_HERE` / `CURRENT_STATE` / `DOCUMENT_REGISTER` entrypoints (Dec 2026 sanitation) |
| `deep-dives/` | vc108/vc109 technical deep dives and the AutoMix comparison diagram |
| `validation/` | Loop-character validation evidence |
| `specs/` | vc102 work orders and the old orchestrator rules |
| `transcripts/` | AI Studio transcripts (verbatim historical conversation) |
| `pipeline-run-2026-11/`, `slim-run-2026-11/` | Retired DVC plans/wayfinder and resume notes |
| `root-docs/` | Retired root `CURRENT_TRUTH.md`, `REPOSITORY.md`, `OBSIDIAN_SETUP.md` |
| `other-scope/` | Web-app build brief and the old handoff presentation site |
| `tools/docs-sync/` | Retired document-register and Obsidian export scripts |
| `agent-forensics/` | Agent session, event and version-history forensics |

Notes:

- Some docs contain stale absolute paths such as `/home/hfzhkn/bitchord-device-evidence/...`; the files they refer to were reorganised in the original archive.
- Passwords embedded in one handover document were redacted in this copy. The real signing keystore and credentials are deliberately not in this repository.
- Built APKs, device evidence dumps and session exports are deliberately not included — they are large generated artefacts, not source.
