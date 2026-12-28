package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonObject;
import com.hyfuse.bridge.HyFuseClient;
import com.hyfuse.bridge.mind.ActionGuard;
import com.hyfuse.bridge.mind.WorldFacts;
import com.hyfuse.bridge.sense.BrainStore;
import com.hyfuse.bridge.sense.MemoryStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hyfuse.bridge.dispatch.ClientGate.callOnClientBounded;
import static com.hyfuse.bridge.dispatch.JsonKit.simpleBlockName;
import static com.hyfuse.bridge.dispatch.JsonKit.simpleItemName;

/** Reads the live world into the plain records that the mind package works with. */
public final class WorldSense {

    private static final long HOP_MS = 5000L;

    private WorldSense() { }

    /** What the client can prove right now. Any thread. Never null. */
    public static WorldFacts facts(Minecraft client) {
        return callOnClientBounded(client, () -> read(client), HOP_MS, WorldFacts.empty());
    }

    private static WorldFacts read(Minecraft client) {
        LocalPlayer me = client.player;
        if (me == null || client.level == null) return WorldFacts.empty();
        Inventory inv = me.getInventory();
        Map<String, Integer> items = new HashMap<>();
        Set<String> worn = new HashSet<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            String name = simpleItemName(stack);
            items.merge(name, stack.getCount(), Integer::sum);
            // 36-39 are the armour slots and 40 is the off hand.
            if (i == inv.getSelectedSlot() || (i >= 36 && i <= 40)) worn.add(name);
        }
        int hostiles = 0;
        List<String> players = new ArrayList<>();
        for (Entity e : client.level.entitiesForRendering()) {
            if (e == me) continue;
            if (e instanceof Player p) players.add(p.getGameProfile().name());
            else if (e instanceof Enemy && e.isAlive() && e.distanceToSqr(me) < 12 * 12) hostiles++;
        }
        BlockPos at = me.blockPosition();
        return new WorldFacts(items, worn, at.getX(), at.getY(), at.getZ(), BrainStore.dimensionOf(client),
                me.getHealth(), me.getFoodData().getFoodLevel(), me.getAirSupply(),
                me.isInWater() || me.isUnderWater(), hostiles, players, System.currentTimeMillis());
    }

    private static volatile Set<String> itemIds;

    /** Is there an item with this bare id ("iron_ingot")? */
    public static boolean itemExists(String bare) {
        Set<String> ids = itemIds;
        if (ids == null) {
            ids = new HashSet<>();
            for (net.minecraft.world.item.Item i : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
                String key = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(i));
                ids.add(key.substring(key.indexOf(':') + 1));
            }
            itemIds = ids;
        }
        return ids.contains(bare);
    }

    /** The guard's view of the world, read once for one decision. */
    static ActionGuard.Scene scene(Minecraft client) {
        WorldFacts now = facts(client);
        if (now.dimension().equals("unknown")) return ActionGuard.Scene.NONE;
        MemoryStore store = HyFuseClient.worldStore();
        int[] home = home(store, now.dimension());
        List<String> friends = new ArrayList<>();
        for (JsonObject r : store.query(null, null, null, null, null)) {
            if (r.has("doNotAttack") && r.get("doNotAttack").getAsString().equalsIgnoreCase("true")) {
                String id = r.get("id").getAsString();
                friends.add(id.substring(id.indexOf(':') + 1));
            }
        }
        return new ActionGuard.Scene() {
            public String blockAt(int x, int y, int z) {
                String name = callOnClientBounded(client, () -> client.level == null ? null
                        : simpleBlockName(client.level.getBlockState(new BlockPos(x, y, z))), HOP_MS, null);
                // An unattended driver may not break what the guard could not look at.
                if (name == null) throw new IllegalStateException("block not readable");
                return name;
            }
            public int[] playerPos() { return new int[] {now.x(), now.y(), now.z()}; }
            public int[] home() { return home; }
            public List<String> players() { return now.players(); }
            public List<String> friends() { return friends; }
        };
    }

    /** The saved base, home or bed in this dimension, or null. */
    static int[] home(MemoryStore store, String dimension) {
        for (String id : new String[] {"base", "home", "bed"}) {
            for (JsonObject r : store.query(null, id, null, null, null)) {
                if (!r.has("position") || !here(r, dimension)) continue;
                JsonObject p = r.getAsJsonObject("position");
                return new int[] {p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt()};
            }
        }
        return null;
    }

    /**
     * May this record be used as a destination now? Not when it came from the old shared
     * store, and not when it is in another dimension. Records from before dimensions were
     * saved count as the overworld.
     */
    static boolean here(JsonObject record, String dimension) {
        if (record.has("evidence") && "unverified".equals(record.get("evidence").getAsString())) return false;
        String saved = record.has("dimension") ? record.get("dimension").getAsString() : "minecraft:overworld";
        return dimension == null || dimension.equals("unknown") || saved.equals(dimension);
    }

    /**
     * Would this reflex do something useful right now? Work is interrupted only when it
     * would: a fall with no monster near must not stop a mining run.
     */
    static boolean urgent(Minecraft client, String tool, int criticalFood) {
        return callOnClientBounded(client, () -> {
            LocalPlayer me = client.player;
            if (me == null || client.level == null || me.isDeadOrDying()) return false;
            switch (tool) {
                case "escape-water":
                    return me.isInWater() || me.isUnderWater();
                case "eat-food": {
                    if (me.getFoodData().getFoodLevel() > criticalFood) return false;
                    Inventory inv = me.getInventory();
                    for (int i = 0; i < inv.getContainerSize(); i++) {
                        ItemStack s = inv.getItem(i);
                        if (!s.isEmpty() && s.get(DataComponents.FOOD) != null) return true;
                    }
                    return false;
                }
                case "flee-from": {
                    for (Entity e : client.level.entitiesForRendering()) {
                        if (e instanceof Enemy && e.isAlive() && e.distanceToSqr(me) < 16 * 16) return true;
                    }
                    return false;
                }
                default:
                    return true;
            }
        }, 1000L, true);
    }
}
