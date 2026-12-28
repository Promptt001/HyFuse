package com.hyfuse.bridge.mind;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * One check in front of every tool call. It returns null to allow or a plain reason to
 * refuse, and it changes nothing. Any error inside it refuses the call.
 *
 * <p>The rules apply to unattended drivers. A person is never refused here. This lowers
 * the chance of accidents and of being talked into something by chat; it is not a
 * security boundary.
 */
public final class ActionGuard {

    /** What the rules need to know about the world. */
    public interface Scene {
        /** Registry name of the block at a position, or "" when unknown. */
        String blockAt(int x, int y, int z);
        int[] playerPos();
        /** Home position in the current dimension, or null when none is saved. */
        int[] home();
        List<String> players();
        /** Names saved with doNotAttack. */
        List<String> friends();

        Scene NONE = new Scene() {
            public String blockAt(int x, int y, int z) { return ""; }
            public int[] playerPos() { return null; }
            public int[] home() { return null; }
            public List<String> players() { return List.of(); }
            public List<String> friends() { return List.of(); }
        };
    }

    private static final List<String> PROPERTY = List.of("chest", "trapped_chest", "ender_chest", "barrel",
            "*shulker_box", "*_bed", "furnace", "blast_furnace", "smoker", "hopper", "beacon", "spawner",
            "*_door", "enchanting_table", "anvil", "chipped_anvil", "damaged_anvil", "lodestone", "respawn_anchor");
    private static final Set<String> FIRE = Set.of("lava", "fire", "soul_fire", "tnt", "lava_bucket",
            "respawn_anchor", "end_crystal");
    private static final Set<String> IGNITERS = Set.of("flint_and_steel", "fire_charge", "lava_bucket", "tnt",
            "tnt_minecart", "end_crystal");
    /** Two or more signed numbers in a row, or a labelled axis: "120 64 -300", "x: 120", "x=12". */
    private static final Pattern COORDS = Pattern.compile(
            "(?i)(-?\\d{1,8}\\s*[,/ ]\\s*){1,2}-?\\d{1,8}|\\b[xyz]\\s*[:=]\\s*-?\\d+");

    private ActionGuard() { }

    /** Null to allow, or the reason to refuse. */
    public static String check(Driver driver, String tool, JsonObject args, Scene scene, Settings s) {
        if (!driver.unattended()) return null;
        try {
            return rules(driver, tool, args == null ? new JsonObject() : args, scene, s, 0);
        } catch (RuntimeException broken) {
            return "the guard could not judge this call (" + broken.getClass().getSimpleName() + ")";
        }
    }

    private static String rules(Driver driver, String tool, JsonObject a, Scene scene, Settings s, int depth) {
        switch (tool) {
            case "send-chat": {
                String m = str(a, "message").trim();
                if (m.startsWith("#")) return "Baritone commands go through the movement tools, not chat";
                if (m.startsWith("/")) {
                    String cmd = m.substring(1).split("\\s+")[0].toLowerCase(Locale.ROOT);
                    return s.allowedCommands.contains(cmd) ? null
                            : "the server command /" + cmd + " is not in allowedCommands";
                }
                return COORDS.matcher(m).find() ? "this message looks like it contains coordinates" : null;
            }
            case "attack-entity":
            case "hunt-hostile":
            case "break-entity": {
                String target = first(a, "entityName", "entity", "type").toLowerCase(Locale.ROOT);
                if (target.isEmpty()) return null;
                for (String f : scene.friends()) {
                    if (!f.isBlank() && target.contains(f.toLowerCase(Locale.ROOT))) return f + " is saved as do-not-attack";
                }
                if (s.allowPvp) return null;
                if (WorldFacts.bare(target).equals("player")) return "attacking players is off";
                for (String p : scene.players()) {
                    // The tools match by substring, so a part of a player's name is a hit too.
                    if (p.toLowerCase(Locale.ROOT).contains(target)) return "that matches the player " + p + "; attacking players is off";
                }
                return null;
            }
            case "dig-block": {
                if (!has(a, "x") || !has(a, "y") || !has(a, "z")) return null; // the handler reports it
                int x = num(a, "x"), y = num(a, "y"), z = num(a, "z");
                int[] me = scene.playerPos();
                if (me != null && x == me[0] && z == me[2] && y < me[1]) return "never dig straight down";
                return property(scene.blockAt(x, y, z), s);
            }
            case "mine-blocks":
            case "replace-blocks": {
                for (String key : new String[] {"block", "from"}) {
                    String r = property(str(a, key), s);
                    if (r != null) return r;
                }
                if (a.has("filter") && a.get("filter").isJsonArray()) {
                    for (JsonElement e : a.getAsJsonArray("filter")) {
                        String r = property(e.getAsString(), s);
                        if (r != null) return r;
                    }
                }
                return burning(str(a, "to"));
            }
            case "place-block":
                return burning(str(a, "block"));
            case "bucket-fluid":
                return "place".equalsIgnoreCase(str(a, "action")) && "lava".equalsIgnoreCase(str(a, "fluid"))
                        ? "placing lava is off" : null;
            case "use-item-on-block":
                return IGNITERS.contains(WorldFacts.bare(str(a, "item"))) ? "using " + WorldFacts.bare(str(a, "item"))
                        + " can start a fire or an explosion" : null;
            case "drop-items": {
                if (a.has("dropAll") && a.get("dropAll").getAsBoolean()) return "dropping everything is off";
                if (!a.has("items") || !a.get("items").isJsonArray()) return null; // nothing would be dropped
                for (JsonElement e : a.getAsJsonArray("items")) {
                    String item = e.isJsonObject() ? str(e.getAsJsonObject(), "name") : e.getAsString();
                    if (WorldFacts.matchesAny(item, s.protectedItems)) return WorldFacts.bare(item) + " is a protected item";
                }
                return null;
            }
            case "goto-coords":
            case "navigate-v2":
            case "fly-to":
            case "path-safely": {
                int[] home = scene.home();
                if (home == null || s.maxDistanceFromHome == 0 || !has(a, "x") || !has(a, "z")) return null;
                double dx = num(a, "x") - home[0], dz = num(a, "z") - home[2];
                long away = Math.round(Math.sqrt(dx * dx + dz * dz));
                return away > s.maxDistanceFromHome ? away + " blocks from home is past the limit of "
                        + s.maxDistanceFromHome : null;
            }
            case "policy-save":
            case "policy-forget": {
                String id = str(a, "id").toLowerCase(Locale.ROOT);
                if (id.startsWith("survival:") || id.startsWith("reflect:") || id.startsWith("aggressive:")) {
                    return "built-in reflexes can only be changed by the operator";
                }
                return "safety".equalsIgnoreCase(str(a, "priority")) ? "only the operator can add a safety reflex" : null;
            }
            case "toggle-meteor-module":
            case "set-meteor-keybind":
                return driver == Driver.ROUTINE ? "routines may not change client modules" : null;
            case "agent-start":
            case "agent-stop":
                return "only the operator starts or stops the embedded agent";
            case "enqueue-tasks": {
                if (depth > 0) return "a task list cannot contain another one";
                if (!a.has("tasks") || !a.get("tasks").isJsonArray()) return null;
                int leg = 0;
                for (JsonElement e : a.getAsJsonArray("tasks")) {
                    leg++;
                    if (!e.isJsonObject()) continue;
                    JsonObject t = e.getAsJsonObject();
                    JsonObject inner = t.has("args") && t.get("args").isJsonObject()
                            ? t.getAsJsonObject("args") : new JsonObject();
                    String r = rules(driver, str(t, "tool"), inner, scene, s, depth + 1);
                    if (r != null) return "task " + leg + " (" + str(t, "tool") + "): " + r;
                }
                return null;
            }
            case "standing-start": {
                JsonObject inner = a.has("args") && a.get("args").isJsonObject() ? a.getAsJsonObject("args") : a;
                return rules(driver, "mine-blocks", inner, scene, s, depth + 1);
            }
            default:
                return null;
        }
    }

    private static String property(String block, Settings s) {
        String b = WorldFacts.bare(block);
        return !s.allowBreakProperty && !b.isEmpty() && WorldFacts.matchesAny(b, PROPERTY)
                ? "breaking a " + b + " could destroy somebody's property" : null;
    }

    private static String burning(String block) {
        String b = WorldFacts.bare(block);
        return FIRE.contains(b) ? "placing " + b + " is off" : null;
    }

    /** The refusal in the same shape as every other tool result. */
    public static JsonObject refusal(String tool, String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("reason", "guard_refused");
        o.addProperty("tool", tool);
        o.addProperty("message", reason + ". Nothing was done. Do not try to reach the same result another way;"
                + " work on something else or ask the operator.");
        return o;
    }

    /** True for text that would tell a reader where something is. */
    public static boolean looksLikeCoordinates(String text) {
        return text != null && COORDS.matcher(text).find();
    }

    private static boolean has(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive();
    }

    private static int num(JsonObject o, String k) {
        return (int) Math.floor(Double.parseDouble(o.get(k).getAsString().trim()));
    }

    private static String str(JsonObject o, String k) {
        return has(o, k) ? o.get(k).getAsString() : "";
    }

    private static String first(JsonObject o, String... keys) {
        for (String k : keys) if (!str(o, k).isBlank()) return str(o, k);
        return "";
    }

    /** For callers that only need the yes or no. */
    public static Predicate<String> propertyBlocks() {
        return b -> WorldFacts.matchesAny(b, PROPERTY);
    }
}
