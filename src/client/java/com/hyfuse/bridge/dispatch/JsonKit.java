package com.hyfuse.bridge.dispatch;

import static com.hyfuse.bridge.dispatch.ToolDispatcher.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/** Argument parsing, JSON building and identifier helpers. Pure functions over their arguments (no client state, no static mutable state), shared by all tool classes. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class JsonKit {

    static String blockRegistryName(BlockState state) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return key != null ? key.toString(): "minecraft:air";
    }

    static String entityRegistryName(Entity entity) {
        Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        return key != null ? key.toString(): "unknown";
    }

    static String itemRegistryName(ItemStack stack) {
        Identifier key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return key != null ? key.toString(): "minecraft:air";
    }

    /** Strip the namespace ("minecraft:iron_ingot" → "iron_ingot") — the legacy craft-resolver
     * uses bare names, so the craft-with-deps path normalizes to simple names. */
    static String simpleName(String namespaced) {
        if (namespaced == null) return null;
        int idx = namespaced.indexOf(':');
        return idx >= 0 ? namespaced.substring(idx + 1) : namespaced;
    }

    static String normalizeResourceId(String name) {
        if (name == null || name.isEmpty()) return "";
        String trimmed = name.trim();
        if (trimmed.contains(":")) {
            return trimmed;
        }
        return "minecraft:" + trimmed;
    }

    static int requiredInt(JsonObject args, String name) {
        JsonElement value = args.get(name);
        Double parsed = numberOrNull(value);
        if (parsed == null) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be an integer");
        }
        double number = parsed;
        if (!Double.isFinite(number) || number != Math.rint(number) || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a 32-bit integer");
        }
        return (int) number;
    }

    static double requiredDouble(JsonObject args, String name) {
        JsonElement value = args.get(name);
        Double parsed = numberOrNull(value);
        if (parsed == null) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a number");
        }
        double number = parsed;
        if (!Double.isFinite(number)) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a finite number");
        }
        return number;
    }

    static String requiredString(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a string");
        }
        return value.getAsString();
    }

    static String optionalString(JsonObject args, String name, String defaultValue) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull()) return defaultValue;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            return value.getAsString();
        }
        return defaultValue;
    }

    static int optionalInt(JsonObject args, String name, int defaultValue) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull()) return defaultValue;
        Double parsed = numberOrNull(value);
        if (parsed == null) {
            if (isBlankString(value)) return defaultValue;
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be an integer");
        }
        double number = parsed;
        if (!Double.isFinite(number) || number != Math.rint(number)
                || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a 32-bit integer");
        }
        return (int) number;
    }

    static double optionalDouble(JsonObject args, String name, double defaultValue) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull()) return defaultValue;
        Double parsed = numberOrNull(value);
        if (parsed == null) {
            if (isBlankString(value)) return defaultValue;
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a number");
        }
        if (!Double.isFinite(parsed)) {
            throw new ToolException("INVALID_ARGUMENT", "Argument '" + name + "' must be a finite number");
        }
        return parsed;
    }

    /**
     * Numeric value of a JSON primitive, accepting numeric strings (I-121, T-125).
     * Weaker models send {"count":"20"}; the parser used to replace that with the
     * default (optional*) or reject it outright (required*). Silently substituting a
     * default turns a wrong number into a plausible-looking tool call, which is
     * worse than refusing it.
     *
     * Returns null when the element is absent, JSON null, non-primitive, blank, or
     * not parseable as a number — callers decide whether that is a default or an
     * INVALID_ARGUMENT, because required and optional arguments differ.
     *
     * Same precedent as optionalBool below (N5/T-020 accepted "true"/"false").
     */
    private static Double numberOrNull(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()) return null;
        var primitive = value.getAsJsonPrimitive();
        if (primitive.isNumber()) return value.getAsDouble();
        if (primitive.isString()) {
            String text = value.getAsString().trim();
            if (text.isEmpty()) return null;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException notANumber) {
                return null;
            }
        }
        return null;
    }

    /** True for a present but blank string, which callers treat as "argument not set". */
    private static boolean isBlankString(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && value.getAsString().trim().isEmpty();
    }

    static boolean optionalBool(JsonObject args, String name, boolean defaultValue) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull()) return defaultValue;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
            return value.getAsBoolean();
        }
        // N5 (T-020, live run 2): standing-stop {wait:"true"} sent by some
        // callers was silently treated as wait:false (immediate RUNNING
        // return, no bounded wait). Accept boolean strings too.
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String s = value.getAsString().trim();
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return defaultValue;
    }

    /** Integer or null — position filters for memory-read. */
    static Integer optionalInteger(JsonObject args, String name) {
        JsonElement value = args.get(name);
        if (value == null || value.isJsonNull()) return null;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            double number = value.getAsDouble();
            if (Double.isFinite(number) && number == Math.rint(number)) {
                return (int) number;
            }
        }
        return null;
    }

    /** Strip the "minecraft:" namespace from a registry name. */
    static String stripNamespace(String name) {
        if (name == null) return "";
        String t = name.trim();
        int idx = t.indexOf(':');
        return idx >= 0 ? t.substring(idx + 1) : t;
    }

    /** Simple (namespace-stripped) block name from a BlockState. */
    static String simpleBlockName(BlockState state) {
        String name = blockRegistryName(state);
        return stripNamespace(name);
    }

    /** Simple (namespace-stripped) item name from an ItemStack. */
    static String simpleItemName(ItemStack stack) {
        if (stack.isEmpty()) return null;
        return stripNamespace(itemRegistryName(stack));
    }

    /** Simple (namespace-stripped) entity type name. */
    static String simpleEntityName(Entity entity) {
        return stripNamespace(entityRegistryName(entity));
    }

    /** Convert a List<JsonObject> to a JsonArray. */
    static JsonArray toJsonArray(java.util.List<JsonObject> list) {
        JsonArray arr = new JsonArray();
        for (JsonObject o : list) arr.add(o);
        return arr;
    }

    static JsonObject errorJson(String message) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", message);
        return result;
    }

    static JsonObject posJson(BlockPos pos) {
        JsonObject p = new JsonObject();
        p.addProperty("x", pos.getX());
        p.addProperty("y", pos.getY());
        p.addProperty("z", pos.getZ());
        return p;
    }
}
