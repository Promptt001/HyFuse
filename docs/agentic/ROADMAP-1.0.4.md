# Roadmap to v1.0.4

Status: proposed, awaiting the operator's acceptance. Written 2026-11-02 against
checkpoint `hyfuse-58dcc3a1-0046`.

Basis: the goals in `CHE.md` (G-101 OpenWebUI-driven reliability, G-103 CHE-style
memory), the 2026-11-02 outside audit (`OUTSIDE-AUDIT-2026-11-02.md`), and the
issue records I-101…I-169. Nothing here is authorized by the audit; the audit is
evidence, and each item below cites the record it comes from.

## The point

v1.0.4 is not a feature release. Its job is to make the current capability
**trustworthy**: a build whose history can be reviewed, whose worst failure modes
are fixed, whose agent cannot claim success it did not achieve, and whose safety
reflexes still work while the bot is busy. New capability (a plan-owning goal
runner, skills, an MCP surface clients can reason about) belongs to v1.0.5 and
later, because on the current evidence those would be built on sand.

Two facts set the shape of this release.

1. **Nothing is verified at runtime.** Every fix rests on reading source and
   offline pins, never on a running client ([R-102](che/issues.md#r-102)). If the
   operator allows a headless test client (Q-108), that changes; until then
   v1.0.4 can be *offline-complete* but not *live-verified*.
2. **Five items depend on rulings only the operator can give** (Q-110, Q-111,
   Q-112, Q-113, and Q-108 for the harness). Each is written so the ruling
   chooses a default or a policy, not the design. The design and most of the code
   can proceed while the answer is pending.

## Release criteria

v1.0.4 is releasable when all six hold. Each is a command or a file, not an
opinion.

| # | Criterion | How it is checked |
|---|---|---|
| R1 | The twelve landed patches have reviewable history: one commit each, in an order that applies cleanly, with the tree at HEAD byte-identical to today's `HyFuse/src` | `git log --oneline` shows twelve commits; `git diff --stat HEAD` against the saved tree is empty; build and all suites pass at HEAD |
| R2 | No offline path can wedge the agent loop or lose a stop request | `AgentLoopTest` pins a tool call that never returns (the loop must give up at its timeout and report `tool_timeout`) and a stop issued mid-call (the loop must not clear it) |
| R3 | A goal cannot be reported met on a substring of prose | `AgentSessionTest` pins the acceptance rule: the completion token must be the last line and must follow a world-state check; "GOAL_MET" appearing inside a sentence does not count |
| R4 | Safety reflexes can act while a long action holds the rail, and work can never preempt safety | `RailLeaseTest` and `SafetyAssessTest` pass offline; the priority table is driven by Q-110 |
| R5 | The operator prompt stops teaching workarounds for defects already fixed | a check greps every "Known quirks" line against its record status; no line may name a `resolved` or `fixed-in-source` issue |
| R6 | Release archive per C-108: full self-contained zip, sha256, never overwritten | the zip and its checksum exist and match |

Criteria R2, R3, R5 and R6 need no ruling. R4 needs Q-110 for the priority table
(the lease and supervisor themselves do not). R1 needs nothing but care.

## Phases

Order matters. Each phase ends at a green build and a full suite run, and nothing
in a later phase is designed against an earlier phase that has not landed.

### Phase A — History and discipline (no ruling; fully offline)

The audit's first finding, and the one I agree with most: twelve patches sit on
one commit, produced by string-replacement scripts, and one such script already
silently reverted a landed fix while the gate printed green ([R-108](che/issues.md#r-108),
[L-122](che/decisions.md#l-122)). With no commits there is no diff to review and
no rollback point.

- A1. Reconstruct P-01…P-12 as one commit each on a local branch, building and
  running the suites after each. The apply order is **not** numeric: P-11 and
  P-12 both rewrite the single `ORDER=` line in `tools/mcp_smoke/run_suites.sh`
  and the second one fails in either order. The patch header documents this.
  Resolution: land P-01…P-10, then P-12, then P-11 with its one `run_suites.sh`
  hunk resolved by hand so the file carries both new suites, which is what the
  current tree contains. Each commit gets the patch ID in its subject.
- A2. A local tag `v1.0.4-rc1` at that HEAD. Pushing is Q-109 and is not part of
  this phase.
- A3. From now on, produce patch files with `git format-patch` from commits, not
  the generators. The generators stay in the tree as history and are not run
  again.

Exit: R1.

### Phase B — The loop cannot be wedged (no ruling; offline pins)

The two S1 defects in the agent loop. Both are cheap, both are pure Java with no
Minecraft dependency, and both are pinnable in the existing smoke suite, so this
is the right place to start writing code.

- B1. [I-150](che/issues/agent-loop.md#i-150): `dispatchTool` calls
  `.join()` with no timeout, so one tool that never returns ends the loop's
  thread silently and `agent-stop` cannot reach it. Fix: bound the wait, return a
  truthful `tool_timeout` result to the model, and leave the tool running on its
  own lane rather than pretending it finished.
- B2. [I-151](che/issues/agent-loop.md#i-151): `run()` sets `stopRequested=false`
  on entry and again in `finally`, so a stop issued between iterations is erased.
  Fix: one stop latch per run, never cleared by the loop; a new run takes the
  latch from the operator's lifecycle call.
- B3. [I-157](che/issues/dispatch-tools.md#i-157): `stop` does not cancel the
  in-flight tool, only the next iteration. Fix: the stop path marks the running
  action abandoned, and the result the model sees says so.
- B4. [I-154](che/issues/agent-loop.md#i-154): transport parsing assumes
  `choices[0].message` exists and that `content` is a string. Fix: read the shape
  defensively and report a transport-shaped error instead of an exception that
  ends the run.

Exit: R2.

### Phase C — Honest completion (R3 needs no ruling; Q-111 firms it up)

- C1. [I-152](che/issues/agent-loop.md#i-152): "done" is decided by
  `lastAssistant.contains("GOAL_MET")`, a substring match on the model's own
  prose, so a model that quotes the instruction, or explains why it failed, is
  recorded as having succeeded. The tightening that needs no ruling: require the
  token as the final line, alone, and never inside a sentence that says it could
  not be done.
- C2. The full version of C1 — judge completion from a fresh world read with the
  token as a fallback — is Q-111. If the operator says yes, C2 replaces the
  string check with an acceptance check per goal type. Until then C1 stands, and
  the record says which one is in force.

Exit: R3.

### Phase D — Safety that survives a busy rail (structure now; Q-110 for the table)

The defect that matters most for G-101: a bot that cannot flee or eat while it
works is not an agent, it is a script ([I-149](che/issues/dispatch-tools.md#i-149),
[I-156](che/issues/agent-loop.md#i-156)).

- D1. A rail lease around the existing single `QUEUE_ACTIVE` gate. The gate
  stays single (C-106); it gains a holder identity and a bounded wait so a worker
  call queues honestly instead of failing with `queue_busy`.
- D2. A safety supervisor that detects on the client tick and acts on its own
  thread, never blocking the render thread (C-109).
- D3. Priority on the lease: safety over work over maintenance. The assignment of
  individual rows is Q-110; the mechanism is not.
- D4. [I-166](che/issues/memory-policy.md#i-166): agent mode's oxygen row has no
  threshold, so P-12 fixed only the seed row. The value is Q-113; the code path is
  the same as the seed row's.

Exit: R4 with the ruling, or R4 minus the table with a recorded guess if the
operator prefers to defer.

### Phase E — Documentation truth (no ruling)

- E1. [I-160](che/issues/docs.md#i-160) / T-129: regenerate the operator prompt's
  "Known quirks" from the issue records, each line carrying the record ID it
  describes, so a fixed defect cannot keep teaching a workaround.
- E2. [I-169](che/issues/docs.md#i-169): the severity index is rebuilt from record
  statuses by script, never by hand. This session showed why.
- E3. [I-161](che/issues/docs.md#i-161): the five live-run defects from the last
  session get records with `Evidence: observed (reported live)` and a line in the
  harness test list.

Exit: R5.

### Phase F — Release (needs R1–R5; no ruling)

- F1. Full build, all suites, archive per C-108, checksum recorded.
- F2. A short release note that states what is fixed and, in the same document,
  what is still unverified. The second half is not optional: the release must not
  imply a live run that did not happen.

Exit: R6.

## What is deliberately not in v1.0.4

- **The headless runtime harness (T-130).** It is the single most valuable item in
  the audit, because it turns every "fixed in source" claim into evidence, and it
  is the only way to verify anything while live work is paused. It is not in this
  release because it needs Q-108 answered, and because it should be built on the
  committed series, not the uncommitted one. If the operator says yes it becomes
  Phase B0 and everything after it gets runtime evidence for free.
- **The plan-owning goal runner, skills and curriculum (T-134 and the audit's
  Phases 3–5).** These are the v1.0.5 milestone, and they should not start until
  the loop's honesty and stop behaviour are settled — a better planner on top of a
  loop that can report a false success would make the false report harder to see.
- **The MCP protocol surface (T-131) and the Open WebUI transport comparison
  (T-132).** Additive and low-risk, but they change what clients can do and belong
  after the core is trustworthy. T-132 also needs the operator's Open WebUI
  instance, which the pause precludes.
- **The code-enforced chat guards (T-128).** High value for C-103, but it can
  refuse an action the operator asked for, so it needs Q-112 rather than a guess.

## Later milestones, in one line each

- **v1.0.5 — the agent owns its plan.** GoalRunner with typed records, world-fact
  verification, budgets that end in a report; memory router and the eviction fixes
  underneath it ([I-138](che/issues/memory-policy.md#i-138),
  [I-163](che/issues/memory-policy.md#i-163), [I-162](che/issues/memory-policy.md#i-162),
  [I-164](che/issues/memory-policy.md#i-164)).
- **v1.0.6 — clients can trust the surface.** MCP instructions, annotations,
  structured errors and resources (T-131), then the transport comparison (T-132).
- **v1.1.0 — the operator sees the work.** Guard valves (T-128), the operator
  inbox and scorecard from the audit's Phase 6, and the autonomy ladder run on a
  private server once live work reopens ([R-103](che/issues.md#r-103)).

## Risks that would change this plan

- **If Q-108 is yes**, Phase B0 (harness) goes first and every later acceptance
  gains a runtime check. This is the best outcome and I would re-order for it.
- **If the operator wants a live session sooner than the plan allows**, the plan
  is still the right order: R2 and R3 exist to stop a live session producing
  misleading results.
- **If the P-11/P-12 hunk conflict proves wider than `run_suites.sh`**, Phase A1
  stops and regenerates one patch from the resolved tree rather than hand-merging
  more than one file.
