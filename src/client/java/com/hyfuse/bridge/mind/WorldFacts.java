package com.hyfuse.bridge.mind;

import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the game says is true at one moment. Goal checks and the guard read this and
 * never the model's own account. Item names carry no namespace ("iron_ingot").
 */
public record WorldFacts(Map<String, Integer> inventory, Set<String> equipped,
                         int x, int y, int z, String dimension,
                         double health, int food, int air, boolean inWater,
                         int hostilesNear, List<String> players, long atMs) {

    public WorldFacts {
        inventory = Map.copyOf(inventory);
        equipped = Set.copyOf(equipped);
        players = List.copyOf(players);
    }

    /** Facts for a player that is not in a world: nothing can be proven from it. */
    public static WorldFacts empty() {
        return new WorldFacts(Map.of(), Set.of(), 0, 0, 0, "unknown", 0, 0, 0, false, 0,
                List.of(), System.currentTimeMillis());
    }

    /** Total held of every item that matches one of the patterns ("*_log" allowed). */
    public int count(List<String> patterns) {
        int total = 0;
        for (Map.Entry<String, Integer> e : inventory.entrySet()) {
            if (matchesAny(e.getKey(), patterns)) total += e.getValue();
        }
        return total;
    }

    /** Somewhere a goal may end: healthy, dry and with no hostile close by. */
    public boolean safe() {
        return health >= 8 && !inWater && hostilesNear == 0;
    }

    public double distanceTo(double px, double py, double pz) {
        double dx = px - x, dy = py - y, dz = pz - z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Exact name, or a pattern with one leading or trailing star. */
    public static boolean matches(String item, String pattern) {
        String p = bare(pattern);
        String i = bare(item);
        if (p.startsWith("*")) return i.endsWith(p.substring(1));
        if (p.endsWith("*")) return i.startsWith(p.substring(0, p.length() - 1));
        return i.equals(p);
    }

    public static boolean matchesAny(String item, List<String> patterns) {
        for (String p : patterns) if (matches(item, p)) return true;
        return false;
    }

    public static String bare(String name) {
        if (name == null) return "";
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        int colon = n.indexOf(':');
        return colon < 0 ? n : n.substring(colon + 1);
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        JsonObject inv = new JsonObject();
        new java.util.TreeMap<>(inventory).forEach(inv::addProperty);
        o.add("inventory", inv);
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.addProperty("dimension", dimension);
        o.addProperty("health", health);
        o.addProperty("food", food);
        o.addProperty("atMs", atMs);
        return o;
    }

    /** Restores the parts a goal baseline needs; the rest is neutral. */
    public static WorldFacts fromJson(JsonObject o) {
        Map<String, Integer> inv = new LinkedHashMap<>();
        if (o.has("inventory")) {
            for (var e : o.getAsJsonObject("inventory").entrySet()) inv.put(e.getKey(), e.getValue().getAsInt());
        }
        return new WorldFacts(inv, Set.of(), o.get("x").getAsInt(), o.get("y").getAsInt(),
                o.get("z").getAsInt(), o.get("dimension").getAsString(),
                o.get("health").getAsDouble(), o.get("food").getAsInt(), 300, false, 0,
                List.of(), o.get("atMs").getAsLong());
    }
}
