# Implementation plan — v1.0.5, phase 1

Phase 1 is the headless client harness. It is finished and released as 1.0.5.
This document records what the phase had to achieve, how each piece was built,
what it proved, and what the next phase should not redo. Written 2026-11-02
against the tree at checkpoint `hyfuse-58dcc3a1-0066`.

Companion to the v1.0.4 plan and roadmap, which cover the fixes this phase
verifies. Those fixes are not re-described here.

## Why this phase existed

Every v1.0.4 release note said "fixed in source", and the note admitted no live
client had run. That is a weak claim: it says a diff compiles and a unit test
passes, not that the mod behaves. Live Minecraft work is paused by the operator
(C-118), so a player run was not available.

A headless client test closes that gap. Fabric's client game-test API boots a
real Minecraft client with a real integrated server in a virtual display, so a
test can create a world, call tools, and read the result back. No player, no
launcher, no operator client, no network beyond loopback.

Success criterion for the phase: the four behaviour classes that had zero runtime
evidence get runtime checks that fail when the behaviour is removed. "Behaviour
classes" means the behaviours a source diff cannot distinguish — the rail, the
MCP transport, world mutation, and a reflex firing.

## Working rules for every step

- **Offline only** (C-118). Gradle runs with `--offline` against the populated
  cache; no dependency or asset download.
- **Nothing on the client or render thread that blocks it** (C-109). This rule
  broke the first two attempts at a world test; see the dead ends.
- **Records before claims.** A behaviour moves from `fixed-in-source` to
  `observed` only when a run shows it, and the run is recorded with its counts.
- **Mutation first.** A green check proves nothing until it has been shown to go
  red with the behaviour removed. Every test here was mutation-checked.
- **One command to run it.** The harness has to be runnable by someone who has
  read nothing: `bash HyFuse/tools/mcp_smoke/run_gametests.sh`.

## Phase 1 — The harness

### 1.1 Make Loom build a game-test source set

`build.gradle`, inside the existing `loom { }` block, after `mods { }`:

```groovy
fabricApi {
    configureTests {
        createSourceSet = true
        enableClientGameTests = true
        eula = true
        modId = "hyfuse-gametest"
    }
}
```

`modId` is mandatory and must not be `hyfuse`. Leaving it out fails with a
"Could not find a fabric.mod.json file in the data source set" error, and setting
it to `hyfuse` fails because a `ModSettings` of that name already exists. The
gate is a separate mod id, `hyfuse-gametest`, with its own
`src/gametest/resources/fabric.mod.json` whose `fabric-client-gametest`
entrypoint lists the test classes and which `depends` on `hyfuse`.

### 1.2 Make it run offline

`downloadAssets` is part of the client task chain and fails offline. The runner
script writes a temporary Gradle init script that points `downloadAssets` at the
asset cache already populated by the normal build, so nothing is fetched.
Loom's game-test client also needs a display: the script starts `Xvfb :99` if one
is not running and runs the client with `DISPLAY=:99`.

`tools/mcp_smoke/run_gametests.sh` does both, runs
`./gradlew runClientGameTest --offline`, prints one PASS/FAIL line per check, and
ends with `GAMETESTS: all passed` or `GAMETESTS: failed`.

### 1.3 The four tests

| Test | Checks | Established |
| --- | --- | --- |
| `RailHarnessGameTest` | 11 | The rail starts free, grants one holder, refuses a second, releases and reports its holder. |
| `McpLoopbackGameTest` | 9 | The MCP HTTP server answers on loopback: registry advertised, `tools/call` returns 200 with no JSON-RPC error, unknown tool refused. |
| `WorldMutationGameTest` | 5 | `dig-block` breaks a staged block (`status=broken`), the position reads air after, a second dig answers `already_air`; without a pickaxe the honest `wrong_tool_tier` refusal. |
| `SurvivalReflexGameTest` | 7 | A `survival:eat` audit entry appears that was not there before the hunger effect; no reflex reports preempting work. |

### 1.4 The defect the harness found

The first client run passed 11 of 11 checks and then still failed: the run's exit
code was non-zero and a crash report was written at shutdown. `HyFuseClient`
started the MCP HTTP server and nothing ever closed it, so its non-daemon threads
outlived the client and the shutdown watchdog treated that as a hang.

The fix is a `ClientLifecycleEvents.CLIENT_STOPPING` hook that closes the server.
Mutation-proved both ways: with the hook the exit is clean, and removing it
restores the crash (two log hits, exit 1). This is the whole product change in
1.0.5, and it was found by running the code, not by reading it.

### 1.5 Reproducibility

P-15 carries the harness and the shutdown fix. Applying the full sixteen-patch
series to upstream `bdda92e` reproduces `src/`, `tools/` and the gradle files byte
for byte, and that fresh clone builds offline, passes 31 of 31 suites and passes
all four game tests. Verified from a clean clone, not assumed.

## What phase 1 did not do

Parked by D-117, not forgotten:

- **Worker-lane coverage.** No tool has been driven that takes the worker lane
  (`mine-blocks`, `enqueue-tasks`), so `QUEUE_BUSY` and the rail's preemption path
  remain unit-test-only. This is the largest remaining gap in runtime evidence.
- **All three survival rows.** Only `eat` is observed firing. `oxygen` and `flee`
  are checked as seeded. They share the dispatch path proved for `eat`, so the
  marginal value is lower than the worker lane, but the claim is narrower than
  "all survival reflexes work".
- **Baritone-dependent paths.** Untested in the harness.
- **A live player run.** R-102 stays open. The harness is not a substitute for a
  real multiplayer session; it is the best available evidence while live work is
  paused.

## Phase 2 — what the next plan has to cover

Not started, and not authorised beyond this list. Recorded so the shape is
visible:

1. World-fact goal completion (R3), which is gated on Q-111.
2. Worker-lane runtime coverage, if the operator wants the gap closed in the
   harness rather than in a live session.
3. The rest of the v1.0.5 scope the operator has deliberately withheld: the
   plan-owning goal runner, skills and the MCP surface. These wait on the
   operator settling the loop's honesty behaviour (D-116).
