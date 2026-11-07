# HyFuse Brain v2 — CHE-inspired memory for the in-game agent

Status: **proposed design** (CHE decision D-112), 2026-10-24 UTC. Not
implemented. Tier A is usable today through the operator prompt; Tiers B
and C need code and, for C, an operator ruling on the 84-tool pin.

## 1. Problem

HyFuse already has a "two-layer brain": a server-agnostic playbook
(`INTELLIGENCE.md`), a per-server markdown journal (10 sections, 100 KB)
and a JSON memory store (512 flat records). It is good at *storing* facts.
It is weak at *resuming work*:

- Each OpenWebUI chat and each goal session starts cold. There is no
  "current goal / active task / next step" anyone maintains, so the model
  re-derives intent from prose.
- Records have no status, IDs, evidence or origin; a lesson ("don't mine
  below y=-50 here, lava lakes") is indistinguishable from a random note.
- Nothing is ever compacted: the journal stops accepting entries at 100 KB
  (I-143); the memory store evicts the oldest-created record, typically a
  policy seed or the `base` POI (I-141).
- Memory is split between per-server and global stores (I-138); singleplayer
  has no journal at all (I-142).

The Context Handover Engine (CHE) solves the same problem for a coding
agent: a small always-read root with a resume capsule, typed records with
stable IDs, cheap working notes between checkpoints, an append-only trace
so nothing is silently lost, and an explicit trust boundary for external
text. Brain v2 maps those ideas onto HyFuse's existing stores.

## 2. Concept mapping

| CHE concept | HyFuse Brain v2 equivalent |
|---|---|
| Root file + resume capsule (≤ 600 words, read first) | `brief` block in `get-agent-snapshot` (≤ 1 500 chars): current goal, active task + next step, last 5 notes, running standing processes, last 3 reflex firings, last death, open blockers |
| Typed records with stable IDs (G, T, I, L, D) | Memory-store kinds `goal`, `task`, `lesson`, `issue` with ids `goal:<slug>`, `task:<n>`, `lesson:<slug>`, `issue:<n>`; fields `status`, `next`, `acceptance`, `evidence`, `origin`, `updated` |
| `session.md` working notes (cheap, no ceremony) | Journal §9 one-line notes, written by the agent *and* automatically by the mod (death, standing DONE/PARKED, goal-session start/end, reflex firing summaries) |
| Micro-checkpoint (update records, then the capsule) | Convention: after a meaningful step, update the `task:` record and journal §1; Tier C adds one atomic call |
| Ledger + history ("nothing leaves without a trace") | Journal rotation to `journals/<id>.history-YYYY-MM.md` instead of `journal_full`; memory evictions logged to the same history |
| Evidence / Origin labels and the promotion gate | `origin`: `operator` / `agent` / `game` / `chat`; `evidence`: `observed` / `inferred` / `unverified`. Records of origin `chat` can never become a `lesson`, goal or policy without operator confirmation |
| Delivery loop (orient → select → execute → verify → reconcile → checkpoint) | Operator prompt "Turn discipline" + goal-session directive |
| Consolidation pass | Periodic maintenance: merge duplicate POIs, drop container records for blocks that are no longer containers, rotate journal |
| One writer at a time | `goal:` and `task:` records carry `owner` (`operator-chat` or `goal-session`); the embedded loop does not overwrite an operator-owned goal |
| Untrusted content stays data | Chat-derived notes are prefixed `[chat:<sender>]` and never written to §1 or §8 |

## 3. Tiers

### Tier A — conventions only (works with the current build)

Already encoded in
[`openwebui/hyfuse_operator_system_prompt.txt`](openwebui/hyfuse_operator_system_prompt.txt):
journal §9 session notes, §1/§8 checkpoints, `lesson:` notes via
`memory-save`, `poi` records with positions, chat content quoted as data.
Limits: singleplayer has no journal; position lookups are broken (I-140);
the standing engine cannot see per-server POIs (I-138).

### Tier B — code, no new tools (keeps the 84-tool pin)

1. **One memory router** (fixes I-138, I-142): every game-state record goes
   to the per-world store; world id = sanitized server address, or
   `sp-<save name>` in singleplayer. Policy rows stay global. Migration on
   first connect: copy global container/process records whose position lies
   in this world's known area (or leave them with `scope: legacy-global`).
2. **Protected LRU** (I-141): refresh order on upsert; never evict kinds
   `policy`, `process`, `goal`, `task`; log evictions to history.
3. **Journal rotation** (I-143): when an append would exceed 100 KB, move
   the oldest §9 then §10 entries verbatim to `journals/<id>.history-YYYY-MM.md`
   and append a one-line trace in §10; never refuse the append.
4. **Snapshot `brief`**: built from the active `goal:` and `task:` records,
   journal §9 head, `StandingProcessEngine.status()`, the policy audit tail,
   `DeathMemory.last()`, and open `issue:` records. Hard cap 1 500 chars;
   `includeBrief` (default true).
5. **Auto-notes**: the mod appends §9 lines for death (cause, position),
   standing process DONE/PARKED/STOPPED, goal-session start/end with the
   GOAL_MET verdict, and a rate-limited reflex summary (at most one line per
   policy per 5 minutes).
6. **Embedded loop uses the brief**: the goal seed carries the brief instead
   of the raw snapshot + global memory digest; each goal session writes or
   updates its `task:` record (status, next) before it ends; the carry-over
   becomes the task's `next` field, so it survives restarts.
7. **Kind-aware `memory-save`**: for `goal`/`task`/`lesson` kinds, missing
   `status`/`evidence`/`origin` fields are filled with honest defaults
   (`status: active`, `evidence: unverified`, `origin: agent`) and reported
   back, so the model learns the shape without a new tool.

### Tier C — new tools (needs an operator ruling: invariant "84-tool pin")

Only if Tier B proves insufficient:

- `brain-brief` — the capsule alone (cheaper than a snapshot).
- `brain-checkpoint {goal?, task?, note, next}` — one atomic write of task
  status, §1 goal line, a §9 note and the capsule.

Adding tools means updating Smoke2, OpenApiTest, `gen_tool_catalog.py`,
the README counts and `AGENT_TOOLSET.md`; prefer Tier B.

## 4. Data shapes

```json
{ "id": "goal:iron-armor", "kind": "goal", "status": "active",
  "owner": "operator-chat", "origin": "operator", "evidence": "user-stated",
  "note": "Full iron armor; bank spare iron in base chest",
  "acceptance": "helmet+chest+legs+boots iron equipped",
  "updated": 1793000000 }

{ "id": "task:7", "kind": "task", "goal": "goal:iron-armor", "status": "active",
  "next": "smelt 16 raw_iron at furnace 102,64,-37", "evidence": "observed",
  "origin": "agent", "log": ["mined 18 raw_iron (mine-blocks ok)"] }

{ "id": "lesson:deep-lava", "kind": "lesson", "origin": "agent",
  "evidence": "observed", "note": "mining below y=-50 near base hits lava lakes -> strip-mine at y=-40",
  "applies": "this world, base area" }
```

Snapshot `brief` (example, ~600 chars):

```json
"brief": {
  "goal": "goal:iron-armor — Full iron armor (active, operator)",
  "task": "task:7 — next: smelt 16 raw_iron at furnace 102,64,-37",
  "notes": ["21:02 mined 18 raw_iron", "20:55 died: lava at 98,-52,-30", "..."],
  "processes": ["iron-farm RUNNING cycle 3, items 24"],
  "reflexes": ["survival:eat fired 20:58 ok"],
  "lastDeath": {"cause": "lava", "ageSeconds": 412},
  "blockers": []
}
```

## 5. Acceptance

Offline suites (no client needed): brief never exceeds 1 500 chars; router
maps server and singleplayer ids; rotation moves entries verbatim and the
total of live + history text is unchanged; protected kinds survive 600
upserts; chat-origin records are refused as `lesson`.

Live (OpenWebUI scenario A7 plus): set a goal, work 10 minutes, close the
chat; a new chat's first `get-agent-snapshot` shows the goal, the task's
next step and the last notes, and the model resumes without re-asking.
Death auto-note appears in §9 with cause and position.

## 6. Risks

- Persisted-format change (per-server files already exist on users'
  machines): migrate additively, never rewrite in place; back up first.
- Persist I/O currently runs under the store lock on the calling thread
  (including the client thread via policy reads): move writes to a
  coalescing background writer before adding auto-notes.
- Auto-notes can spam: rate-limit per source.
