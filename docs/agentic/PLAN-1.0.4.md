# Implementation plan — v1.0.4

Companion to `ROADMAP-1.0.4.md`: this file says **how**, per change, with the
file, the line or symbol, the edit, the failure mode it removes, and the offline
pin that proves the edit. Written 2026-11-02 against the tree at checkpoint
`hyfuse-58dcc3a1-0046`.

## Working rules for every step

These come from the workspace constraints and are not negotiable per item.

- **D-102**: source changes are proposals until a JDK 25 build and the full suite
  run pass. After every step: `./gradlew build --offline` then
  `tools/mcp_smoke/run_suites.sh`, both from `HyFuse/`, and both recorded.
- **C-114**: targeted replacements on the large files, never a whole-file rewrite.
  `AgentLoop.java` is 652 lines; the edits below are all under 30 lines each.
- **C-109**: nothing that sleeps or joins runs on the render thread.
- **C-106**: the single `QUEUE_ACTIVE` gate stays single. A lease wraps it; it does
  not replace it.
- **C-113**: back up before any scripted edit, count the anchors before replacing.
- One commit per step once Phase A has landed, and a patch file generated from the
  commit, not from a generator.
- If a step fails twice, stop and record the dead end rather than trying a third
  variant.

## Phase A — History

### A1. Twelve commits

Method, all local:

1. Clone the repo git dir to a scratch tree: `git clone .work/hyfuse.git /tmp/pseries`.
2. Apply P-01…P-10 in order (clean on `bdda92e`; 13 files, 0 failed hunks —
   measured). Build and run suites after each; commit each with
   `P-0n — <patch title>` as the subject.
3. Apply P-12, then P-11. Each leaves exactly one failed hunk, both in
   `tools/mcp_smoke/run_suites.sh`, both on the `ORDER=` line. Resolve by keeping
   both new suite names in `ORDER` and in the `M=(...)` map. The current tree
   already contains the resolved form, so **diff against it** rather than deciding
   from scratch: the target is `HyFuse/tools/mcp_smoke/run_suites.sh` as it stands.
4. At HEAD, verify `git diff --no-index` between the scratch tree and the live
   `HyFuse/` shows no difference for source and suites (docs and `.work/` excluded).
5. Tag `v1.0.4-rc1` locally.

Acceptance: R1. The byte-identity check in step 4 is the whole point — a commit
series that does not reproduce today's tree is worse than no series.

Risk: if the hunk conflict turns out to touch more than `run_suites.sh`, stop and
regenerate the later patch from the resolved tree instead of hand-merging further.

### A2. Stop using the generators

Keep `docs/agentic/patches/generators/` in the tree for history. Add one line to
the patches `README.md`: new patches come from `git format-patch`. No code change.

## Phase B — The loop cannot be wedged

All four items live in `AgentLoop.java` except B3, which touches the dispatcher.
They are pinned by extending `AgentLoopTest.java`, which already injects a scripted
dispatcher and a scripted transport, so no Minecraft or network is involved.

### B1. Bound the tool wait (I-150)

- Site: `AgentLoop.java`, `dispatchTool`, the `.join()` call (line ~408 today).
- Edit: replace `.join()` with a bounded get.
  `dispatch.apply(name, args).get(waitMs, TimeUnit.MILLISECONDS)`, catching
  `TimeoutException` separately. On timeout return
  `{ok:false, reason:"tool_timeout", tool:name, waitedMs:waitMs, message:...}` and
  **do not** cancel the future: the action is still running on its lane and the
  model must be told that, or its next call will queue behind it and look like a
  failure.
- The budget: read from the agent config (`agent.json "toolWaitMs"`), default
  `300000` to match `McpHttpServer.TOOL_CALL_TIMEOUT_MS`, so the loop's patience
  equals the transport's. A static default keeps the suite deterministic; the
  instance takes the configured value through a setter, same as `setModel`.
- Failure mode removed: today one wedged tool ends the loop's thread with no
  error, `ACTIVE` stays true, and `agent-stop` sets a flag nobody reads.
- Pin: in `AgentLoopTest`, a dispatcher whose future never completes plus a 50 ms
  configured wait; assert the loop continues, the history gains a `tool` message
  whose JSON has `reason:"tool_timeout"`, and the loop ends normally.

### B2. One stop latch per run (I-151)

- Sites: `run()` line ~156 `stopRequested = false;`, the `finally` block ~204
  `stopRequested = false;`, and `requestStop()` line ~113.
- Edit: give the loop an instance field `stopLatch` (an `AtomicBoolean` created in
  `run()` and never reset by the loop). `requestStop()` sets the latch of
  `CURRENT` if present and also a static fallback for a stop that arrives between
  runs, which the next run consumes at entry. Remove both assignments inside
  `run()`. The `finally` clears `CURRENT` and `ACTIVE` only.
- Why a static fallback: an operator can press stop while the previous loop is
  between `run()` returning and the next `AgentLoop.start()`. Today that stop is
  lost (GoalSession starts the next session with a fresh loop).
- Failure mode removed: a stop is silently discarded, and the bot keeps spending
  the session budget after the operator told it to stop.
- Pin: two threads in `AgentLoopTest`; the scripted transport blocks until the test
  calls `requestStop()`, then returns a tool call. Assert the loop stops before
  executing that tool call and that `isActive()` is false afterwards.

### B3. A stop cancels the in-flight action's claim, not the action (I-157)

- Site: `ToolDispatcher`, the `agentStop` handler (~1041-1052 today) and the lease
  path (`QUEUE_ACTIVE.compareAndSet`, ~545/548).
- Edit: record the current holder (tool name, call id, start time) in the
  dispatcher when the rail is taken. On `agent-stop`, mark that holder
  `abandoned` and return the holder's identity in the stop result. Handlers that
  poll a cancel flag (the long movers already do) see it and return
  `reason:"cancelled"`; handlers that cannot be interrupted keep running but their
  result is tagged `abandoned:true` so the log does not claim success.
- This is the smallest honest version. Interrupting arbitrary handlers needs the
  rail rework in Phase D and is out of scope here.
- Pin: `QueueTest` or a new `AgentStopTest` — start a stub action that holds the
  rail, call the stop path, assert the stop result names the holder and the
  holder's next poll sees the cancel flag.

### B4. Parse the transport defensively (I-154)

- Site: `AgentLoop.java` `iteration()` ~321-324 (`get("content").getAsString()`),
  `budgetSummary()` ~581-586, and the `choices` handling in both.
- Edit: one helper that pulls `choices[0].message` and returns `null` when the
  shape is wrong; callers turn `null` into a `transport_error` result carrying the
  first 200 characters of the raw body. `content` is read only when
  `isJsonPrimitive()`; otherwise stringified.
- Failure mode removed: a `ClassCastException` or `IllegalStateException` ends the
  run with a stack trace instead of a message the model and the operator can act
  on.
- Pin: three scripted responses — missing `choices`, `message` as a string,
  `content` as an array — each must yield `transport_error` and a clean loop end.

## Phase C — Honest completion

### C1. The token must be the last line (I-152)

- Site: `GoalSession.java` `goalConfirmed` (~213-218).
- Edit: replace `lastAssistant.contains("GOAL_MET")` with a check that the last
  non-empty line equals `GOAL_MET` after trimming surrounding punctuation, **and**
  that no line in the same message contains a refusal phrase from a small fixed
  list (`could not`, `cannot`, `unable`, `failed to`). Two guards, both cheap, both
  testable.
- Why both: the substring bug lets a model succeed by quoting the instruction; the
  refusal guard stops the opposite error where a model ends with the token after
  explaining it failed.
- Pin: a new `AgentGoalTest` case with four assistant texts — token last line
  (pass), token mid-sentence (fail), token last line after "I could not" (fail),
  no token (fail). `AgentGoalTest` already exists; extend it rather than adding a
  suite, so the suite count stays 29.

### C2. World-fact completion (only with Q-111)

Design, not built yet: a `CompletionCheck` per goal kind, evaluated from a fresh
snapshot taken by the loop, returning `met | not_met | unknown`. The token becomes
a fallback used only when the check returns `unknown`. This is v1.0.5 work unless
the operator wants it in v1.0.4; the roadmap keeps C1 as the shipped behaviour and
records which rule is in force.

## Phase D — Safety under a busy rail

The mechanism is independent of Q-110. Build the mechanism, leave the table
pluggable, and let the ruling fill it.

### D1. Rail lease

- New class `dispatch/RailLease.java`: wraps `QUEUE_ACTIVE`. Fields: holder id,
  holder kind (`safety|work|maint`), acquire time, a `ReentrantLock` with
  `tryLock(timeout)`. `acquire(kind, waitMs)` returns a lease or `null`; `release`
  is idempotent and only the holder can release.
- Keep the existing `AtomicBoolean` gate as the underlying flag so every current
  call site keeps working; the lease is an added layer, not a rewrite.
- `waitForRailMs` on the worker-lane entry points: default 0 preserves today's
  behaviour exactly, so the change cannot regress anything by default.

### D2. Safety supervisor

- New class `dispatch/SafetySupervisor.java`, ticked from the existing client tick
  hook: reads the event buffer, decides `none|eat|flee|surface`, and submits the
  action to a single-thread executor with kind `safety`.
- It must never call `callOnClient` in a way that can block the tick, and it must
  not allocate per tick beyond a reused assessment object (C-109).
- The decision is logged to the policy audit ring with the reason the current
  reflex system records, so the audit trail does not fork.

### D3. Priority table

- A `priority` field on policy rows, optional, default `work`; seeds `survival:*`
  set to `safety` in `HyFuseClient.seedDefaultPolicies`.
- The preemption rule itself — whether safety may preempt an operator call — is
  Q-110. Implement it as a boolean in the lease config with the operator's answer
  as the value, defaulting to **not** preempting operator calls until answered,
  because that is today's behaviour and the safer guess to ship.

### D4. Agent-mode oxygen row (Q-113 for the value)

- Site: `AgentMode.thresholdFor` (~140 today), `case "reflect:escape-water" -> null`.
- Edit: return the configured threshold, defaulting to the same constant the seed
  row uses (`OXYGEN_ESCAPE_THRESHOLD`), so the two rows cannot drift apart again.
  The value 60 is Q-113; the shared constant is not.

### Pins for Phase D

- `RailLeaseTest` (new): acquire, bounded wait, only-holder-releases, safety
  preempts work, work never preempts safety.
- `SafetyAssessTest` (new): event → decision table, including "no assessment on an
  empty buffer" and "oxygen below threshold while underwater".
- `LaneRoutingTest` (extend): the supervisor's action belongs to the safety set.
- `Smoke2`: the snapshot gains a `safety` block; the tool count stays 84.

## Phase E — Documentation truth

- E1: a generator script `tools/mcp_smoke/gen_quirks.py` that reads the issue
  records, emits the "Known quirks" block with `Rule-ID` per line, and refuses to
  write if any line references a `resolved` or `fixed-in-source` record. That
  refusal is the check R5 needs, and it means the doc cannot drift again without a
  red run.
- E2: `tools/mcp_smoke/check_index.py` — rebuild the severity index from record
  `Status` lines and fail if the committed text differs. Run it in the suites so a
  drift is caught by the gate rather than by an audit.
- E3: five records for the legacy live defects, linked to their T5.3 comments,
  `Evidence: observed (reported live)`.

Both scripts are stdlib Python with no network, so they run in `run_suites.sh`
before the Java suites.

## Phase F — Release

- `./gradlew build --offline`, full suites, then a zip per C-108 into the release
  folder, sha256 beside it, never overwriting.
- The release note states fixed items and, separately, **unverified** items, with
  R-102 named. No claim of a live run.

## Order of execution and why

1. **B1, B2, B4** first, because they are small, pure-Java, and pinned by an
   existing suite — the fastest way to prove the gate works on this tree.
2. **C1** next, same reason.
3. **B3** after them, because it touches the dispatcher and benefits from the stop
   latch of B2 being settled first.
4. **A1** after that: by then four commits exist anyway, so the reconstruction has a
   worked example, and the scratch clone proves the order.
5. **D** after A1 so the rail work lands on committed history.
6. **E**, then **F**.

This is a deliberate deviation from the roadmap's phase order, and it is the one
judgement call in this plan: the roadmap lists history first because the audit
does, but history is mechanical and the loop fixes are the ones with an
unpinpointed failure mode. Doing the small pinned fixes first costs nothing and
de-risks the reconstruction, because a green gate on today's tree is the baseline
that step A1 step 4 compares against.
