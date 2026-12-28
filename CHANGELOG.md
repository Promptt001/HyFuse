# Changelog

## 1.1.0

### Fixed
- Without Baritone, movement and mining posted commands such as `#goto 120 64 -300` in public chat. They now fail with `BARITONE_MISSING` and send nothing.
- A policy cooldown worked once and then never again, so reflexes could fire on every event.
- A stop that was pressed while nothing ran ended the next goal before its first turn.
- `place-block` in a task list waited on the game's own thread and froze it.
- A standing process without a known chest walked to 0, -1, 0. It now keeps the items, says so, and parks after 3 cycles.
- `cancel-current-action` did not reach a standing cycle until its leg had ended.
- MCP: a call longer than 300 s was cancelled and its work lost. It now goes on, and `get-current-action` returns the result.
- MCP: one client's cancel stopped whatever was running. It now stops only the call it names.
- Mining an empty vein used its whole minute after the first item.
- A standing cycle that was put off erased the record of the running action, and counted as a failure.
- Events were removed by the first reader. Each reader now gets every event once.
- A second monster of the same kind was not reported.
- "fell out of the world" was recorded as a fall. Deaths now survive a restart.
- Chests, standing processes and goals were shared between worlds and dimensions.
- 512 chests filled the memory and pushed out everything else, including new records.
- `agent.json`, which holds the API key, could be left half written and was readable by others.
- Reflex rows of `agent_mode` stayed active after a restart although the mode was off.

### Added
- Goals end by what the game shows, not by the model writing GOAL_MET. Endings: met, blocked, stalled, out of budget, stopped, needs operator, error. `/hyfuse resume`, `answer` and `confirm`.
- The conversation is cut to fit the model's context window (`contextWindow` in `agent.json`).
- A guard and an audit file for unattended callers; `-Dhyfuse.agent.token` for an outside agent; `config/hyfuse/settings.json`.
- Lessons and skills that earn trust through results. `enqueue-tasks` takes `skill` and `params`.
- `/mcp/lean`, server instructions and read-only hints.
- `/hyfuse set preempt on`: a survival reflex may interrupt a running action. Off by default.
- `tools/offline/run.sh`: compiles the mod and runs every suite without Gradle and Minecraft.

### Changed
- `get-events` no longer empties the queue; pass `sinceVersion` to keep your own position.
- Records copied from the old shared memory are marked `unverified` and are not used as destinations until they are seen again.
- `maxIterations` now applies to `agent-start`. For goals use `goalTurns`.
- Standing processes and the embedded agent follow the guard: no breaking chests or beds, no attacks on players, no travel past `maxDistanceFromHome`.
