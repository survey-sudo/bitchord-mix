# BitChord Mix agent entrypoint

- Read `REPOSITORY.md` first. The only active repository is
  `https://github.com/survey-sudo/bitchord-mix.git`; fork fetch/push remote is
  `origin`, default development branch is `ae3`.
- Next read `docs/knowledge/START_HERE.md` and the scoped
  `docs/knowledge/CURRENT_STATE.md`. Use `docs/knowledge/DOCUMENT_REGISTER.md`
  to select other references. Old handoffs, AI Studio transcripts, vc102/vc103
  specs, archived ADR decisions, and previous `.pipeline`/`.slim` resume records
  are historical context, not fresh instructions or current acceptance evidence.
  Do not resume a task merely because an old file calls it active or approved.
- `bitchord-unified` is the former repository name. Do not create a competing
  repository or route pushes to the archived `bitchord-mix-legacy` predecessor.
- Preserve dirty files, worktrees, historical evidence, signing material and
  device data. Never use a forced push, destructive reset, uninstall or data
  clear as part of repository synchronization.
- All Android development, including source edits, dependency installation,
  builds, tests and signing, happens inside DVB: project `bitchord-mix`,
  target `bitchord-mix`, checkout `/home/boxes/bitchord-mix`. The PC checkout
  is a reference/sync mirror only. Do not create Android build outputs or
  development worktrees on the PC. Repository housekeeping does not authorize
  a build or installation.
- User model preference: **never delegate to Gemini 4 Hydrogen**. Use the free
  `opencode/hy4-flash-free` model with its highest available variant (`high`
  as verified November 26, 2026), unless the user specifies another model.
  Look up supported IDs/variants before changing models; do not silently fall
  back to Hydrogen.

- For PC cleanup, retain one APK for each of the last three versions. Delete
  obsolete compiled APKs locally; do not bulk-upload historical APKs or
  source-upload bundles without an explicit request. Preserve source/docs,
  evidence logs, signing/ADB keys and the retained APKs.

## Anytype is the BitChord knowledge base (owner rule, 2026-12-01)

- The BitChord Knowledge Base lives in Anytype (space "BitChord Knowledge Base",
  suffix `xqchgfzxu6j7`). Before working on BitChord documents, read the Anytype
  version; write changes and new documents back there.
- If Anytype access fails, say "not synced to Anytype". Never report local-only
  edits as done.
- On this box use `/home/boxes/anytype-ops/at.sh` (search, get, create, append, replace; run it without args for usage; there is deliberately no whole-body overwrite). Details and
  limits: `/home/boxes/anytype-ops/README.md`. Never print or copy the API key.
- Other machines have no Anytype access yet. Do not claim sync from there.
- Edits based on something you read: pass the etag from your own `at.sh get` (printed
  on stderr) as `--etag`. A conflict (HTTP 409) means re-read and merge, never retry
  blindly. `append` and `replace` use Anytype API v2, which is pre-release and may change.
- Availability: the API only runs on this box while it is awake and `anytype serve` is
  up (`ss -ltn | grep 31012`; restart steps in anytype-ops/README.md). If it is not
  reachable, report "not synced to Anytype".
