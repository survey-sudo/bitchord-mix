# BitChord Mix: start here

This is the project's documentation entrypoint. Read [REPOSITORY.md](../../REPOSITORY.md) for
repository identity and [CURRENT_STATE.md](CURRENT_STATE.md) for the scoped evidence snapshot. Then
open only the reference material needed for the task. The owner's current request
and applicable runtime instructions take precedence over historical documents.

## Owner intent

- Preserve vc94's user-attested musical strengths while improving identified
  weaknesses. Mainstream EDM, house, dubstep, future bass, R&B, pop, and acoustic
  music are the intended breadth; the owner is not requesting one universal move.
- Musical placement, phrasing, natural instrumental/vocal handovers, and mode
  character matter. A recipe name, beatmatched flag, test count, or suite average
  does not establish that those behaviours survived.
- Investigate the failure class and check established behaviours. Do not convert
  one complaint into an untested global veto, bonus, genre exclusion, or FX rule.
- Distinguish an intentional simple transition from degraded execution. Report
  actual stems, cues, processing, resource failures, and alternatives considered.
- Preserve device data, source history, original documents, and signing material.
  Follow the DVB-only Android-development rule in `../../AGENTS.md`.

## Reading order and authority

1. [Repository identity](../../REPOSITORY.md) and [agent instructions](../../AGENTS.md).
2. [Current evidence and outstanding decisions](CURRENT_STATE.md). Its commit and
   scope limit every statement. Recheck relevant source when the checkout changes.
3. [Document register](DOCUMENT_REGISTER.md): choose a relevant reference rather
   than loading all handoffs. The register is an inventory, not an instruction set.
4. Source, raw artifacts, and original owner feedback for the specific question.

Optional source reviews:
[Apple Music Understanding](APPLE_MUSIC_UNDERSTANDING_REVIEW.md) records the live
API/sample findings, potential relevance, and unproven connections to AutoMix.
It is research, not an approved engine replacement.

`CURRENT_TRUTH.md` at the repository root is now a compatibility redirect. The old
vc102/vc103 ledger is retained as a historical report; it is not release approval.

## Material that must not become a fresh task automatically

| Location | Status and use |
| --- | --- |
| `ai-studio-transcript/` | Verbatim historical conversation. Preserve it; independently check its technical claims. |
| `vc102-spec/` | Historical vc102 work orders. Their old HEAD, paths, PR sequence, and approval instructions do not restart work. |
| `/home/boxes/handoff/vc103-spec/` | Historical vc103 work orders, not a fresh vc104 plan. |
| `.pipeline/plans/`, old `.pipeline/to-spec.md` | Previous task plans and budgets. Original approval applied to the earlier run. |
| `.slim/deepwork/` old resume notes | Historical context; old task IDs and `active` labels do not establish a running task. |
| `archive/`, old handoff packs, old orchestrator prompts | History on demand. Use version-bound evidence without replaying obsolete instructions. |
| `docs/adr/` | Architectural rationale. Check its directory index and current code; do not treat every old decision as still active. |
| `docs/ARCHITECTURE.md`, `QUALITY.md`, `RECIPES.md`, `RELEASE.md`, `TUNING.md` | AE3-era references with known stale details. They are neither current release facts nor automatic remediation orders. |
| `handoff-site/` | Presentation of older documents and proposals; presentation quality does not increase evidentiary authority. |

## Updating knowledge

Separate observed source, device measurements, owner listening judgments,
historical claims, hypotheses, and proposals. Include commit/artifact and scope.
Supersede a claim explicitly and retain its original evidence. Do not rewrite the
AI Studio originals to make old claims appear corrected or newly verified.

V4 and later proposals are discussion material allocated to vc104 work. Engine
selection, Rust integration, neural structure, accelerated stems, and new musical
policies remain decisions to validate. This entrypoint authorizes documentation
bookkeeping; it is not an implementation, build, install, publish, or release order.

The shared Obsidian vault is not connected. [Obsidian setup](../../OBSIDIAN_SETUP.md)
documents local-file and optional sync routes. Keep this repository entrypoint
usable without a subscription, account login, or vault server.

To refresh the register and check preservation, run:

```sh
python3 tools/docs/context_audit.py inventory
python3 tools/docs/context_audit.py check
```
