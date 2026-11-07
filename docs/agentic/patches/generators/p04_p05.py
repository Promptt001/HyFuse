import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from patchlib import Tree

# ── P-04 nearest-first block search ───────────────────────────────────
t = Tree("P-04-nearest-first-block-search")
W = "src/client/java/com/hyfuse/bridge/dispatch/WorldTools.java"
Q = "src/client/java/com/hyfuse/bridge/dispatch/QueueLegs.java"

t.rep(W, """    static final int MAX_FIND_BLOCK_COUNT = 256;
""", """    static final int MAX_FIND_BLOCK_COUNT = 256;

    /**
     * I-123 (CHE): nearest-first block search. The old scans walked the cube
     * in x-major order and stopped at the hit cap BEFORE sorting, so
     * find-blocks (default count 1) returned the west-most match in range,
     * not the nearest. This walks Chebyshev shells r = 0..radius, visiting
     * only the shell surface (O(r^2) per shell), keeps at most maxCount best
     * hits, and stops as soon as no unvisited cell can be closer than the
     * current maxCount-th hit (every cell in shell r is at least r away).
     * Call on the client thread (it reads the level directly).
     */
    static List<BlockPos> nearestMatchingBlocks(ClientLevel level, BlockPos origin, int radius,
            int maxCount, java.util.function.Predicate<BlockState> match) {
        List<BlockPos> hits = new ArrayList<>();
        if (maxCount < 1) maxCount = 1;
        java.util.Comparator<BlockPos> byDistance =
                java.util.Comparator.comparingDouble(p -> p.distSqr(origin));
        double cutoff = Double.MAX_VALUE;
        for (int r = 0; r <= radius; r++) {
            if (hits.size() >= maxCount && (double) r * r > cutoff) break;
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    boolean onFace = Math.abs(dx) == r || Math.abs(dy) == r;
                    int step = onFace ? 1 : Math.max(1, 2 * r);
                    for (int dz = -r; dz <= r; dz += step) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (match.test(level.getBlockState(pos))) hits.add(pos);
                    }
                }
            }
            if (hits.size() >= maxCount) {
                hits.sort(byDistance);
                if (hits.size() > maxCount) hits.subList(maxCount, hits.size()).clear();
                cutoff = hits.get(maxCount - 1).distSqr(origin);
            }
        }
        hits.sort(byDistance);
        return hits.size() > maxCount ? new ArrayList<>(hits.subList(0, maxCount)) : hits;
    }
""")

t.rep(W, """        List<JsonObject> found = new ArrayList<>();
        for (int dx = -radius; dx <= radius && found.size() < maxCount; dx++) {
            for (int dy = -radius; dy <= radius && found.size() < maxCount; dy++) {
                for (int dz = -radius; dz <= radius && found.size() < maxCount; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);
                    String name = blockRegistryName(state);
                    if (name.equals(targetName) || name.endsWith(":" + targetName)) {
                        JsonObject entry = new JsonObject();
                        entry.addProperty("x", pos.getX());
                        entry.addProperty("y", pos.getY());
                        entry.addProperty("z", pos.getZ());
                        entry.addProperty("block", name);
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        entry.addProperty("distance", dist);
                        found.add(entry);
                    }
                }
            }
        }
        found.sort((a, b) -> Double.compare(a.get("distance").getAsDouble(), b.get("distance").getAsDouble()));""",
"""        List<JsonObject> found = new ArrayList<>();
        // I-123: nearest-first (was: first hits in x-major order).
        for (BlockPos pos : nearestMatchingBlocks(level, origin, radius, maxCount, state -> {
            String n = blockRegistryName(state);
            return n.equals(targetName) || n.endsWith(":" + targetName);
        })) {
            JsonObject entry = new JsonObject();
            entry.addProperty("x", pos.getX());
            entry.addProperty("y", pos.getY());
            entry.addProperty("z", pos.getZ());
            entry.addProperty("block", blockRegistryName(level.getBlockState(pos)));
            entry.addProperty("distance", Math.sqrt(pos.distSqr(origin)));
            found.add(entry);
        }""")

t.rep(Q, """        java.util.List<BlockPos> found = callOnClient(client, () -> {
            ClientLevel level = client.level;
            java.util.List<BlockPos> hits = new ArrayList<>();
            for (int dx = -maxDistance; dx <= maxDistance && hits.size() < 64; dx++) {
                for (int dy = -maxDistance; dy <= maxDistance && hits.size() < 64; dy++) {
                    for (int dz = -maxDistance; dz <= maxDistance && hits.size() < 64; dz++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        String simple = simpleBlockName(level.getBlockState(pos));
                        if (matchNames.contains(simple)) hits.add(pos);
                    }
                }
            }
            return hits;
        });""",
"""        // I-123: nearest-first shell scan (the old 64-hit x-major scan could
        // miss the closest target when many matches were in range).
        java.util.List<BlockPos> found = callOnClient(client, () ->
                nearestMatchingBlocks(client.level, origin, maxDistance, 8,
                        state -> matchNames.contains(simpleBlockName(state))));""")

t.diff("""# P-04 — find-blocks and get-to-block return the NEAREST match (CHE I-123, T-108)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply with patch -p1 from the
# repo root, then build + 21 suites.
#
# Adds WorldTools.nearestMatchingBlocks (Chebyshev-shell scan with an exact
# early exit) and uses it in find-blocks and queueGetToBlock. Results are
# sorted by Euclidean distance; get-to-block keeps its Manhattan re-sort.
# Cost: never worse than the old full scan; much cheaper when a match is
# close. The full-radius worst case (no match, radius 128) still runs in
# one client-thread hop — that is I-124 / T-123 (scan budgets), not fixed here.
# Suggested offline check: a fake level predicate with matches at (10,0,0)
# and (1,0,0) must return (1,0,0) first for count 1.
""")

# ── P-05 KillAura state restore after combat tools ────────────────────
t = Tree("P-05-killaura-restore")
C = "src/client/java/com/hyfuse/bridge/dispatch/CombatTools.java"
t.rep(C, """        try {
            // ── Defect 2: KillAura-led combat (hunt-hostile pattern,""",
"""        // I-126 (CHE): remember whether KillAura was already on (agent_mode
        // arms it for the whole session) so the finally below restores the
        // prior state instead of disarming it unconditionally.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        try {
            // ── Defect 2: KillAura-led combat (hunt-hostile pattern,""")
t.rep(C, """            // Defect 2: never leave KillAura active between calls.
            toggleMeteorModuleByName(client, "kill-aura", false);""",
"""            // Defect 2: never leave KillAura active between calls — unless
            // it was on before this call (I-126: agent_mode / operator).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);""")
t.rep(Q, """        // Enable KillAura before approach — its tick handler will attack the target
        // as soon as it enters range, even while Baritone is pathing toward it.
        toggleMeteorModuleByName(client, "kill-aura", true);""",
"""        // Enable KillAura before approach — its tick handler will attack the target
        // as soon as it enters range, even while Baritone is pathing toward it.
        // I-126: remember the prior state so the finally restores it.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        toggleMeteorModuleByName(client, "kill-aura", true);""")
t.rep(Q, """            // Disable KillAura after the hunt — don't leave it active between tasks.
            toggleMeteorModuleByName(client, "kill-aura", false);""",
"""            // Disable KillAura after the hunt — don't leave it active between
            // tasks, unless it was already on before (I-126: agent_mode).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);""")
t.rep(Q, """        // when Meteor/kill-aura is absent or targeting something else.
        toggleMeteorModuleByName(client, "kill-aura", true);""",
"""        // when Meteor/kill-aura is absent or targeting something else.
        // I-126: remember the prior state so the finally restores it.
        final boolean keepKillAura = isMeteorModuleActive(client, "kill-aura")
                || com.hyfuse.bridge.agent.AgentMode.isOn();
        toggleMeteorModuleByName(client, "kill-aura", true);""")
t.rep(Q, """            // Always disable KillAura on exit — don't leave it active between
            // tasks (same cleanup discipline as queueHuntHostile).
            toggleMeteorModuleByName(client, "kill-aura", false);""",
"""            // Disable KillAura on exit — don't leave it active between tasks
            // (same discipline as queueHuntHostile), unless it was already on
            // before this call (I-126: agent_mode / operator choice).
            if (!keepKillAura) toggleMeteorModuleByName(client, "kill-aura", false);""")
t.diff("""# P-05 — combat tools restore KillAura instead of disarming agent_mode (CHE I-126, T-113)
#
# Status: PROPOSED, UNBUILT. Generated 2026-10-24 against upstream
# HyFuse-main.zip (sha256 1de23adb...f40e). Apply with patch -p1 from the
# repo root, then build + 21 suites.
#
# attack-entity, hunt-hostile and guard-area enabled KillAura and disabled
# it in finally even when agent_mode had armed it. They now record whether
# it was already on (Meteor state, or AgentMode.isOn()) and only switch it
# off when it was off before. isMeteorModuleActive lives in MeteorTools,
# which CombatTools and QueueLegs already import statically (grep-checked
# 2026-10-24).
# Live check: /hyfuse set agent_mode on; attack-entity zombie; afterwards
# list-meteor-modules filter kill shows kill-aura still active.
""")
