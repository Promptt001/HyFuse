import sys, os, re, textwrap, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

t = Tree("P-06-registry-truth-pass")
R = "src/client/java/com/hyfuse/bridge/mcp/McpToolRegistry.java"
S2 = "tools/mcp_smoke/Smoke2.java"

LIT = r'"(?:[^"\\]|\\.)*"'


def java_lits(text, first_indent="                ", cont_indent="                        + "):
    """Wrap text into Java string-literal concatenation lines (<= ~100 chars each)."""
    esc = text.replace("\\", "\\\\").replace('"', '\\"')
    chunks = textwrap.wrap(esc, 92, drop_whitespace=False, break_long_words=False, break_on_hyphens=False)
    out = []
    for i, c in enumerate(chunks):
        out.append((first_indent if i == 0 else cont_indent) + '"' + c + '"')
    return "\n".join(out)


def set_description(tool, new_text):
    p = t.path(R)
    src = open(p, encoding="utf-8").read()
    pat = re.compile(r'(register\("' + re.escape(tool) + r'",\s*\n)(\s*' + LIT + r'(?:\s*\+\s*' + LIT + r')*)(,\s*\n\s*objectSchema)', re.S)
    m = list(pat.finditer(src))
    if len(m) != 1:
        sys.exit("description for %s matched %d times" % (tool, len(m)))
    m = m[0]
    src = src[:m.start(2)] + java_lits(new_text) + src[m.end(2):]
    open(p, "w", encoding="utf-8", newline="\n").write(src)


# ── Schema fixes ──
t.rep(R, '.enumeration("wait", "true to wait for a clean stop (default false)")));',
      '.bool("wait", "true = block up to 120 s until the process is STOPPED (default false: '
      'return at once, then poll standing-status)")));')
t.rep(R, '''        for (String t: new String[]{"mine-blocks", "build-structure", "get-to-block", "explore",
                "follow-player", "guard-area", "hunt-hostile", "drop-items", "break-entity",
                "replace-blocks", "place-block"}) {''',
      '''        // I-116 (CHE): keep in sync with ToolDispatcher.QUEUE_SUPPORTED_TOOLS (16 legs).
        for (String t: new String[]{"mine-blocks", "build-structure", "get-to-block", "explore",
                "follow-player", "guard-area", "hunt-hostile", "drop-items", "break-entity",
                "replace-blocks", "place-block", "craft-item", "smelt-item", "deposit-items",
                "withdraw-items", "goto-coords"}) {''')
t.rep(R, '.raw("doNotAttack", "mob records: true to encode \'never attack this named mob\'")));',
      '.bool("doNotAttack", "mob records: true to encode \'never attack this named mob\'")));')
t.rep(R, '.integer("maxMs", "Maximum milliseconds to wait for the result (100-55000)"));',
      '.integer("maxMs", "Cap on this call in ms (100-55000). When it elapses the action is STOPPED and "\n'
      '                        + "the partial result returned (reason wait_max_ms_elapsed); nothing keeps running."));')
t.rep(R, '.waitObject("Bounded-slice wait (agent idiom); omit for instant-ack (chat)")',
      '.waitObject("Optional cap on this call; omit to run to the tool\'s own deadline (the call always blocks)")',
      count=7)
t.rep(R, '.number("maxDistance", "Max scan radius (default: 64, max: 512)")',
      '.number("maxDistance", "Max scan radius (default: 64, max: 128; larger values are clamped)")', count=2)
t.rep(R, '.number("maxDistance", "Max scan radius (blocks) from the bot (default: 64, max: 512)")',
      '.number("maxDistance", "Max scan radius (blocks) from the bot (default: 64, max: 128)")')
t.rep(R, '.integer("torchEvery", "Place a torch every N blocks of progress if dark (0=off)")',
      '.integer("torchEvery", "Not implemented in this build (ignored)")')
t.rep(R, '.integer("maxChunks", "Max chunks to explore before conceding (default: 256, max: 1024)")',
      '.integer("maxChunks", "Ignored by this build; use maxDurationMs")\n'
      '.integer("maxDurationMs", "How long to walk and scan in ms (default 30000, min 1000)")')
t.rep(R, '.integer("maxDurationMs", "Max guard duration in ms (default no cap)")',
      '.integer("maxDurationMs", "Guard duration in ms (default 30000, min 1000)")')
t.rep(R, '.integer("maxDurationMs", "Max follow duration in ms (default no cap)")',
      '.integer("maxDurationMs", "Give up after this many ms (default 30000, min 1000)")')
t.rep(R, '.integer("maxDigBlocks", "Maximum blocks to dig to clear an exit (default: 3)")\n'
         '.integer("maxDurationMs", "Hard deadline in ms (default: 10000)")',
      '.integer("maxDigBlocks", "0 disables the head-block dig tap (default: 2)")\n'
      '.integer("maxDurationMs", "Hard deadline in ms for the optional retry goto (default: 8000)")')
t.rep(R, '.integer("maxDurationMs", "Hard deadline in ms (default: 8000)")\n'
         '.integer("oxygenThreshold", "Oxygen level below which the reflex is considered urgent "\n'
         '                                + "(default: 12)")\n'
         '.integer("ringMax", "Maximum ring-search radius for a dry cell (default: 24)")',
      '.integer("maxDurationMs", "Hard deadline in ms (default: 8000)")\n'
      '.integer("oxygenThreshold", "Accepted but unused in this build")\n'
      '.integer("ringMax", "Maximum ring-search radius for a dry cell (default: 8, max 64)")')
t.rep(R, '.number("radius", "Search radius for dropped items (default: 8)")\n'
         '.integer("timeoutMs", "Overall deadline in ms (default: 8000)")',
      '.number("radius", "Search radius for dropped items (default: 16)")\n'
      '.integer("timeoutMs", "Overall deadline in ms (default: 30000)")')
t.rep(R, '.raw("args", "Process args: mine-and-deposit {block|filter, item, countPerCycle, chest}, guard {x,y,z,radius}")',
      '.raw("args", "Process args: mine-and-deposit {block | filter, item (deposit name; defaults to block), "\n'
      '                                + "countPerCycle (default 8), maxDistance (default 96), mode, chestX/chestY/chestZ "\n'
      '                                + "or chestAnchor {x,y,z} (recommended: else base POI / nearest container)}, "\n'
      '                                + "guard {x,y,z,radius}")')
t.rep(R, " * Registry of all 79 tools (everything the", " * Registry of all 84 tools (everything the")

# ── Description truth pass (I-114) ──
D = {
 "navigate-v2": "Fire-and-forget Baritone #goto to x/y/z. Returns immediately with status 'dispatched' and "
   "completionObserved:false: it does NOT wait, detect stalls, segment routes or report arrival, and this "
   "build ignores goal, profile, range, timeoutMs, stallMs, minimumProgress, segmentLength and retryPolicy. "
   "Use goto-coords to travel and confirm arrival.",
 "goto-coords": "Travel to exact x/y/z via Baritone #goto and wait for arrival within ~2.5 blocks (deadline "
   "scales ~2 s per block, at least 60 s, at most 5 min; wait.maxMs caps it). If the bot does not move for "
   "5 s the #goto is re-issued once, then the call concedes (reason goto_not_executing or arrival_timeout). "
   "Blocking. Usable standalone and as an enqueue-tasks leg. Returns {ok, reason?, movedBlocks, "
   "targetDistanceBlocks}.",
 "path-safely": "Report hazards (lava, fire, cactus...) and hostile mobs along the straight line to x/y/z, "
   "then #goto there and wait for arrival within 1 block or timeoutMs. Pathing is Baritone's own: nothing "
   "is actively avoided, and avoidHazards/maxRetries are ignored. Returns {arrived, finalPosition, dangerReport}.",
 "recover-stuck": "Stuck reflex: sends #stop, holds jump for 0.3 s, taps the block above the head when "
   "boxed in (one start/stop dig, so only instantly-breakable blocks clear), and if previousTarget is given "
   "re-issues #goto to it and waits up to maxDurationMs. Reports honestly: recovered, boxedIn, blocksCleared, "
   "movedBlocks. It does not change the movement profile or dig a tunnel.",
 "escape-water": "Drowning reflex: if in water, ring-searches up to ringMax blocks for a dry standable cell, "
   "#goto's it and holds jump until out of water or maxDurationMs. The reactive policy layer normally runs "
   "this automatically on oxygen loss; this is the manual override. Returns {escaped, reason, startOxygen, "
   "endOxygen, durationMs, shore?}.",
 "attack-entity": "Attack an entity: equips the best sword/axe, enables Meteor KillAura when present, paths to "
   "the target (#goto) for up to half the timeout, then melee-attacks until it dies, disappears or the timeout "
   "expires. Melee only in this build: 'ranged' and 'hit_and_retreat' behave as melee. KillAura is switched "
   "off afterwards. Returns {target, weapon, attacks, outcome, approached, finalDistance, botHealth}.",
 "set-movement-profile": "Apply Baritone settings via #set: allowSprint (clamped false when food <= 6), "
   "allowParkour, allowBreak (canDig) and maxFallHeight (maxDropDown). The other fields (blocksToAvoid, "
   "digCost, placeCost, liquidCost, entityCost, populateScaffold) are accepted but NOT applied in this build. "
   "Returns {applied, gates}.",
 "collect-drops": "Collect dropped items near the bot: repeatedly #goto the nearest item entity within radius "
   "(optionally only expectedItems) and wait for pickup, up to 24 passes or timeoutMs. Reports what actually "
   "entered the inventory (inventory delta) and drops still on the ground. Returns {collected, remainingDrops, "
   "success, iterations, durationMs}.",
 "sleep-in-bed": "Sleep in a bed that is within 4 blocks (this tool does NOT walk: goto-coords next to the bed "
   "first). Without x/y/z it searches 16 blocks for a bed head. Fails in daytime unless thundering, or when the "
   "server refuses (e.g. monsters nearby). Returns {sleeping, bed, error?}.",
 "get-block-info": "Information about the block at x/y/z: name, isAir, canBeReplaced, destroySpeed (hardness), "
   "lightEmission, blockLight, skyLight and block-state properties (facing, open, powered, age, waterlogged...).",
 "follow-player": "Walk to a player (or a custom-named mob) with Baritone #follow and return as soon as the bot "
   "is within range (ok:true, reason in_range), when the target leaves (target_left), or after maxDurationMs "
   "(default 30000; reason timeout). Blocking; it does not keep following after it returns. Returns {ok, "
   "followed, reason, finalDistance, position}.",
 "get-to-block": "Walk to the nearest loaded block matching block/filter (local scan up to maxDistance, max "
   "128) via Baritone #goto, wait up to 45 s for arrival, then optionally right-click it (opens chests, "
   "crafting tables, doors). Blocking. There is no blacklist or world cache, and the explore flag is not "
   "implemented. Returns {ok, arrived, rightClicked, target, position, reason}; reason no_known_targets when "
   "nothing matches in range (try explore).",
 "explore": "Walk maxRadius chunks (16 blocks each) in direction (default diagonal) via #goto for up to "
   "maxDurationMs (default 30 s), scanning a 4-block radius for notable blocks (ores, logs) as it goes. "
   "Blocking; stops at the deadline or on arrival. maxChunks and maintainY are ignored in this build. Returns "
   "{ok, chunksExplored, notablesFound, reason, durationMs}.",
 "guard-area": "Hold a post for maxDurationMs (default 30 s): attack hostiles that come within radius of the "
   "post (Meteor KillAura when present plus direct melee), then walk back to the post. Blocking. Ranged "
   "strategy is not implemented. KillAura is switched off afterwards. Returns {ok, threatsEngaged, attacks, "
   "returnedToPost, reason}.",
 "mine-blocks": "Mine count of a block (or filter list) with Baritone #mine, polling the inventory for the "
   "target's own drops (iron_ore counts raw_iron, stone counts cobblestone), then collect nearby drops. "
   "Blocking, up to 60 s (wait.maxMs caps it). Concedes when the bot leaves the maxDistance sphere "
   "(roam_bound / no_targets_within_max_distance) or nothing is gained for 20 s (no_known_targets / "
   "no_more_targets). Modes: mine-blocks (default); chop-tree (same as mine-blocks, pass log names); "
   "strip-mine (walk length blocks north at yLevel). Returns {ok, mined, requested, reason, "
   "consumedAsScaffold, exitDistanceFromOrigin}.",
 "scan-volume": "Scan a box (x1,y1,z1)-(x2,y2,z2) into a compact 2-bit grid (AIR/SOLID/WATER/AVOID) plus a "
   "notableBlocks list of ores/logs/containers. Caps at 32x16x32 cells. resolution compressed returns a "
   "base64 grid; block returns raw per-cell classes for small boxes.",
 "find-ore-veins": "Find ore veins (connected groups of a tracked block) near the bot: scans every block within "
   "maxDistance (max 128; large radii freeze the client briefly, prefer 32-48), flood-fills 26-connected "
   "groups and returns [{type, center, count, exposed, nearestStand}] nearest-first. exposedOnly keeps veins "
   "touching air.",
 "enqueue-tasks": "Run a linear list of legs server-side, one after another, in a single blocking call. Legs: "
   "mine-blocks, build-structure, get-to-block, explore, follow-player, guard-area, hunt-hostile "
   "(find + goto + KillAura + collect loot), drop-items, break-entity, replace-blocks (Baritone #sel), "
   "place-block, craft-item, smelt-item, deposit-items, withdraw-items, goto-coords. Per-leg onFail: "
   "continue (default) or abort. Name a leg to reference its result later as $name.field (e.g. "
   "$boat.position.x). returnToOrigin (default true) walks back to the starting point afterwards (up to "
   "45 s). wait.maxMs caps the whole list: remaining legs are skipped once it elapses. Returns {ok, "
   "completed, skipped, total, results, reason, returnedToOrigin}.",
 "agent-start": "Start the embedded agent loop: the mod calls the OpenAI-compatible endpoint in "
   "config/hyfuse/agent.json (url, apiKey, model, maxIterations) with the playbook and a snapshot as the "
   "seed and the lean Ring-1 tool set (docs/AGENT_TOOLSET.md), dispatches the model's tool calls, and loops "
   "until it replies without tool calls or the budget is spent. No goal argument: for goals use /hyfuse set "
   "goal at the keyboard. Requires agent.json (absent or blank url = agent_disabled). Poll agent-status.",
}
for name, text in D.items():
    set_description(name, text)

# Targeted sentence fixes inside longer descriptions
t.rep(R, '"`out_of_reach` until the navigation process is live. This is the missing half of "',
      '"`out_of_reach` (it does not walk there). This is the missing half of "')
t.rep(R, '''+ "explicit `x,y,z`. Out-of-reach containers error `out_of_reach` until navigation is live. "
                        + "This resolves MineProcess's inventory_full (deposit + resume, no bare FAIL). Returns "''',
      '''+ "explicit `x,y,z` (preferred: containerName search can match furnaces or crafting tables). "
                        + "If the chest is out of reach the bot first walks to it (bounded). Returns "''')
t.rep(R, '''or explicit `x,y,z`. Out-of-reach containers error "
                        + "`out_of_reach` until navigation is live. The long-term base loop's retrieval half (restock "
                        + "from the base chest). Returns {ok, moved, requested, remaining, reason}.",''',
      '''or explicit `x,y,z` (preferred). "
                        + "The bot must stand within 4.5 blocks: out-of-reach containers error `out_of_reach` (it "
                        + "does not walk). Returns {ok, moved, requested, remaining, reason}.",''')
t.rep(R, '''"Upsert a record into the persistent memory store (config/hyfuse_memory.json — owned by "
                        + "the mod, survives client restarts).''',
      '''"Upsert a record into the persistent memory store (per-server config/hyfuse_memory_<server>.json "
                        + "when connected to a server, else the global config/hyfuse_memory.json; survives restarts).''')

# Smoke2 pin follows the enum
t.rep(S2, '''            check("enqueue-tasks tasks.items has tool enum (11)",
                    taskItems.getAsJsonObject("properties").getAsJsonObject("tool")
                            .getAsJsonArray("enum").size() == 11, taskItems.toString());''',
      '''            // I-116 (CHE): enum mirrors ToolDispatcher.QUEUE_SUPPORTED_TOOLS (16 legs).
            check("enqueue-tasks tasks.items has tool enum (16)",
                    taskItems.getAsJsonObject("properties").getAsJsonObject("tool")
                            .getAsJsonArray("enum").size() == 16, taskItems.toString());''')

# The OpenWebUI guide's "prompt workarounds" table tells the model to route
# around defects. Three of those rows are fixed by this same patch (the wait
# enum, the enqueue-legs enum) or already by P-02 (memory-read position
# filters), so they must come out together with the schema change: a prompt
# that still works around a fixed defect wastes calls and hides regressions.
G = "docs/agentic/OPENWEBUI_GUIDE.md"
t.rep(G, """| memory-read: filter by id/kind, not position | [I-140](../../../che/issues/memory-policy.md#i-140) | [T-104](../../../che/work.md#t-104) |
| standing-stop: leave out `wait` | [I-115](../../../che/issues/transport.md#i-115) | [T-106](../../../che/work.md#t-106) |
""", "")
t.rep(G, """| Only cancel when something runs | [I-122](../../../che/issues/dispatch-tools.md#i-122) | [T-105](../../../che/work.md#t-105) |
| enqueue-tasks extra legs | [I-116](../../../che/issues/transport.md#i-116) | [T-106](../../../che/work.md#t-106) |
| Singleplayer has no journal | [I-142](../../../che/issues/memory-policy.md#i-142) | [T-107](../../../che/work.md#t-107) |

(Links resolve inside the full workspace, where `che/` sits next to the
`HyFuse/` repository folder.)
""", """| Only cancel when something runs | [I-122](../../../che/issues/dispatch-tools.md#i-122) | [T-105](../../../che/work.md#t-105) |
| Singleplayer has no journal | [I-142](../../../che/issues/memory-policy.md#i-142) | [T-107](../../../che/work.md#t-107) |

Removed 2026-10-25 once the fixes were merged and building:
memory-read position filters (I-140/T-104, patched MemoryStore) and
standing-stop `wait` + the enqueue-tasks 16-leg enum (I-115, I-116/T-106,
patched registry). The prompt no longer needs to work around them.

(Links resolve inside the full workspace, where `che/` sits next to the
`HyFuse/` repository folder.)
""")

# docs/TOOL_CATALOG.md is generated from this registry (tools/gen_tool_catalog.py).
# The header below used to tell the applier to regenerate it by hand, which is a
# step that gets skipped: the catalog then describes the pre-patch registry while
# the code ships the new one. Run the generator here so the patch carries the
# catalog instead, and the two cannot drift.
gen = t.path("tools/gen_tool_catalog.py")
subprocess.run([sys.executable, gen], check=True, cwd=t.root,
               stdout=subprocess.DEVNULL)

t.diff("""# P-06 — truthful tool schemas and descriptions (CHE I-114, I-115, I-116, T-106)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply with patch -p1 from the
# repo root, then build + 21 suites. docs/TOOL_CATALOG.md is regenerated by
# this patch (not left as a manual step).
#
# No tool is added or removed (84-tool pin intact). Changes:
# - standing-stop.wait: empty string enum -> boolean (I-115).
# - enqueue-tasks leg enum: 11 -> 16, matching QUEUE_SUPPORTED_TOOLS (I-116);
#   Smoke2 pin updated to 16.
# - memory-save.doNotAttack: free-form object -> boolean.
# - explore gains a documented maxDurationMs (the handler already reads it).
# - Descriptions rewritten to match the handlers as read on 2026-10-24
#   (navigate-v2 is fire-and-forget; goto-coords, path-safely, recover-stuck,
#   escape-water, attack-entity, set-movement-profile, collect-drops,
#   sleep-in-bed, get-block-info, follow-player, get-to-block, explore,
#   guard-area, mine-blocks, scan-volume, find-ore-veins, enqueue-tasks,
#   agent-start, plus container and memory-save sentences). Wording that
#   P-05 changes (KillAura restore) is NOT reflected here: if P-05 lands,
#   replace "KillAura is switched off afterwards" with "KillAura is restored
#   to its previous state".
# Review each description against the code before merging; the OpenWebUI
# model plans from these strings.
""")
