# docs/agentic — agentic-control work package (2026-10-24)

Added in the CHE-initialized workspace; nothing outside this folder was
changed. Start with the audit, then the OpenWebUI guide.

| File | What it is |
|---|---|
| [AUDIT-2026-10.md](AUDIT-2026-10.md) | Static code audit focused on agentic behaviour and OpenWebUI control: findings I-101…I-147 with severity, file:line, fix sketch, and a recommended order of work |
| [OPENWEBUI_GUIDE.md](OPENWEBUI_GUIDE.md) | How to wire OpenWebUI to HyFuse (global tool server, native function calling, timeouts), why each prompt rule exists, workaround table, acceptance scenarios A1-A8 |
| [openwebui/hyfuse_operator_system_prompt.txt](openwebui/hyfuse_operator_system_prompt.txt) | Paste-ready OpenWebUI system prompt for the model that drives HyFuse (Relay Forge turn rules + CHE memory habits, adapted) |
| [BRAIN_V2_DESIGN.md](BRAIN_V2_DESIGN.md) | Proposed CHE-inspired memory for the in-game agent: resume capsule in the snapshot, typed goal/task/lesson records, auto-notes, journal rotation, one memory router |
| [patches/](patches/README.md) | Eight proposal patches (P-01…P-08) with generators; unbuilt, partly verified offline |
| [verify/](verify/run_offline_checks.sh) | Offline harness: compiles the real agent/registry/memory classes against stubs and runs the Minecraft-free suites plus two bug reproductions |

Canonical, maintained state (tasks, issues, decisions, evidence) lives in the
workspace memory one level above the repository: `../../../CHE.md` and
`../../../che/`.
