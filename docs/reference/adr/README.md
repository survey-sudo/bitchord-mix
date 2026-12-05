# Architecture decision records: scope and status

These records preserve architectural rationale. Their original decisions and
historical implementation claims remain readable; current source and owner
decisions determine present behaviour. Start with the
[project instructions](../../../AGENTS.md).

Known qualifications:

- ADR 0003 describes a future/add-on NPU design. Production QNN remains disabled
  in the current source (`NpuRuntime.RUNTIME_AVAILABLE = false`).
- ADR 0004's djmix53/versionCode95 release references are historical. The current
  checkout declares `1.10.1-mix+17`/112 in `build.gradle.kts`.
- ADR 0006's SQLiteOpenHelper addendum qualifies its original Room proposal.
- ADR 0010's brake/spinback rationing and Tunnel fallback policy is superseded by
  the current forbidden-FX guard and recipe state. It is not permission to restore
  those behaviours.
- ADR 0011/0012 are design/implementation-history records; acceptance prose does
  not demonstrate a current render, device result, or musical listening pass.

Other ADRs remain references to investigate, not blanket approvals to replay a
migration or overwrite an existing implementation.
