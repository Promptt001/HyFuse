package com.hyfuse.bridge.mind;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Operator settings in config/hyfuse/settings.json. Only the keyboard and a text
 * editor change them; no tool does. A missing file means the defaults below. A file
 * that cannot be read also means the defaults, and {@link #problem()} says why.
 */
public final class Settings {

    /**
     * A drowning, starving or badly hurt bot may interrupt the action it is running. Off
     * until the operator decides (Q-110): /hyfuse set preempt on.
     */
    public final boolean safetyPreempt;
    /** Food level at or below which eating may interrupt work. */
    public final int criticalFood;
    /** Farthest an unattended driver may travel from home; 0 means no limit. */
    public final int maxDistanceFromHome;
    /** Slash commands an unattended driver may send, without the slash. */
    public final List<String> allowedCommands;
    /** Items an unattended driver may not drop. Patterns with one star are allowed. */
    public final List<String> protectedItems;
    /** Unattended drivers may break chests, beds and similar blocks. */
    public final boolean allowBreakProperty;
    /** Unattended drivers may attack players. */
    public final boolean allowPvp;

    private final String problem;

    private Settings(JsonObject o, String problem) {
        this.problem = problem;
        safetyPreempt = bool(o, "safetyPreempt", false);
        criticalFood = integer(o, "criticalFood", 6);
        maxDistanceFromHome = Math.max(0, integer(o, "maxDistanceFromHome", 3000));
        allowedCommands = strings(o, "allowedCommands", List.of("home", "bed", "spawn"));
        protectedItems = strings(o, "protectedItems", List.of("diamond*", "netherite*", "elytra",
                "totem_of_undying", "enchanted_*", "*_shulker_box", "shulker_box", "beacon"));
        allowBreakProperty = bool(o, "allowBreakProperty", false);
        allowPvp = bool(o, "allowPvp", false);
    }

    public static Settings defaults() {
        return new Settings(new JsonObject(), null);
    }

    public static Settings load(Path file) {
        if (!Files.exists(file)) return defaults();
        try {
            return new Settings(JsonParser.parseString(
                    Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject(), null);
        } catch (Exception e) {
            return new Settings(new JsonObject(), "settings.json could not be read ("
                    + e.getClass().getSimpleName() + "); the defaults are in use");
        }
    }

    /** Why the file was ignored, or null. */
    public String problem() {
        return problem;
    }

    /** Change one key and keep every other key in the file. */
    public static void save(Path file, String key, JsonElement value) throws java.io.IOException {
        JsonObject o = new JsonObject();
        if (Files.exists(file)) {
            o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        o.add(key, value);
        SafeFiles.writeAtomic(file, new GsonBuilder().setPrettyPrinting().create().toJson(o), false);
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        return o.has(k) && o.get(k).isJsonPrimitive() && o.getAsJsonPrimitive(k).isBoolean()
                ? o.get(k).getAsBoolean() : d;
    }

    private static int integer(JsonObject o, String k, int d) {
        return o.has(k) && o.get(k).isJsonPrimitive() && o.getAsJsonPrimitive(k).isNumber()
                ? o.get(k).getAsInt() : d;
    }

    private static List<String> strings(JsonObject o, String k, List<String> d) {
        if (!o.has(k) || !o.get(k).isJsonArray()) return d;
        List<String> out = new ArrayList<>();
        JsonArray arr = o.getAsJsonArray(k);
        for (JsonElement e : arr) if (e.isJsonPrimitive()) out.add(e.getAsString());
        return List.copyOf(out);
    }
}
