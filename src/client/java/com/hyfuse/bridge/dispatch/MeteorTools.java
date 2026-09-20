package com.hyfuse.bridge.dispatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.util.List;

import static com.hyfuse.bridge.dispatch.JsonKit.*;

/** Meteor Client integration (all reflective: Meteor may be absent). Module toggles, keybinds and module listing resolve Meteor classes by name at runtime and return a clean meteor-absent JSON when the client is not installed; nothing here may hard-depend on Meteor types. Extracted from ToolDispatcher with bodies kept byte-identical. */
final class MeteorTools {

    /** True when the named Meteor module exists and is active (false when
     *  Meteor is absent, the module is missing, or reflection fails).
     *  Uses the same reflection as list-meteor-modules ({name, isActive}). */
    static boolean isMeteorModuleActive(Minecraft client, String moduleName) {
        try {
            JsonObject args = new JsonObject();
            args.addProperty("filter", moduleName);
            JsonObject r = listMeteorModules(client, args);
            if (r == null || !r.has("modules")) return false;
            for (JsonElement el : r.getAsJsonArray("modules")) {
                if (!el.isJsonObject()) continue;
                JsonObject m = el.getAsJsonObject();
                String name = m.has("name") ? m.get("name").getAsString(): "";
                boolean active = m.has("isActive") && m.get("isActive").getAsBoolean();
                if (active && (name.toLowerCase().contains(moduleName.toLowerCase())
                        || name.toLowerCase().contains(moduleName.toLowerCase().replace('-', '_')))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** True when the named class is on the classpath (mod presence probe). */
    static boolean classExists(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Enable/disable a Meteor module by name (best-effort, swallows errors). */
    static void toggleMeteorModuleByName(Minecraft client, String module, boolean enable) {
        JsonObject tArgs = new JsonObject();
        tArgs.addProperty("module", module);
        tArgs.addProperty("action", enable ? "enable": "disable");
        try {
            toggleMeteorModule(client, tArgs);
        } catch (Throwable ignored) {
            // Best-effort; hunt-hostile continues even if KillAura toggle fails.
        }
    }

    /** Cached Meteor Modules singleton (resolved once via reflection). */
    static volatile Object cachedMeteorModules = null;

    static volatile boolean meteorChecked = false;

    /** True when Meteor Client is installed and the Modules system is reachable. */
    static boolean meteorPresent() {
        if (meteorChecked) return cachedMeteorModules != null;
        meteorChecked = true;
        try {
            Class<?> systemsClass = Class.forName("meteordevelopment.meteorclient.systems.Systems");
            java.lang.reflect.Method getMethod = systemsClass.getMethod("get", Class.class);
            Class<?> modulesClass = Class.forName("meteordevelopment.meteorclient.systems.modules.Modules");
            cachedMeteorModules = getMethod.invoke(null, modulesClass);
        } catch (Throwable ignored) {
            cachedMeteorModules = null;
        }
        return cachedMeteorModules != null;
    }

    /**
     * toggle-meteor-module: Toggle (or explicitly enable/disable) a Meteor Client
     * module by name. Non-blocking — the module's own tick handler does the work.
     *
     * Args:
     * module (required) — module name, e.g. "KillAura", "AutoEat"
     * action (optional) — "toggle" (default), "enable", "disable"
     *
     * Returns: { ok, module, wasActive, isActive, action }
     */
    static JsonObject toggleMeteorModule(Minecraft client, JsonObject args) {
        String moduleName = requiredString(args, "module");
        String action = optionalString(args, "action", "toggle");

        if (!meteorPresent()) {
            return meteorAbsentJson("toggle-meteor-module");
        }

        Object module = resolveMeteorModule(moduleName);
        if (module == null) {
            return errorJson("No Meteor module named '" + moduleName + "' found. "
                    + "Use list-meteor-modules to see available modules.");
        }

        try {
            java.lang.reflect.Method isActiveMethod = module.getClass().getMethod("isActive");
            boolean wasActive = (boolean) isActiveMethod.invoke(module);

            String effectiveAction = action.toLowerCase();
            java.lang.reflect.Method targetMethod;
            switch (effectiveAction) {
                case "enable":
                    targetMethod = module.getClass().getMethod("enable");
                    break;
                case "disable":
                    targetMethod = module.getClass().getMethod("disable");
                    break;
                case "toggle":
                default:
                    targetMethod = module.getClass().getMethod("toggle");
                    effectiveAction = "toggle";
                    break;
            }
            targetMethod.invoke(module);

            boolean nowActive = (boolean) isActiveMethod.invoke(module);

            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("module", moduleName);
            result.addProperty("action", effectiveAction);
            result.addProperty("wasActive", wasActive);
            result.addProperty("isActive", nowActive);
            result.addProperty("status", nowActive ? "on": "off");
            return result;
        } catch (Throwable error) {
            return errorJson("Failed to toggle Meteor module '" + moduleName + "': " + error.getMessage());
        }
    }

    /**
     * set-meteor-keybind: Assign a keyboard hotkey to a Meteor module.
     * Persists the keybind via Systems.save() so it survives restarts.
     *
     * Args:
     * module (required) — module name, e.g. "KillAura"
     * key (required) — key name (single char "C", or named: "F5", "SPACE",
     * "LEFT_SHIFT", "NUM_1", etc.) — case-insensitive
     * modifiers (optional) — array of modifier names: "shift", "ctrl", "alt", "super"
     * (default: none)
     *
     * Returns: { ok, module, key, keybindLabel, modifiers }
     */
    static JsonObject setMeteorKeybind(Minecraft client, JsonObject args) {
        String moduleName = requiredString(args, "module");
        String keyName = requiredString(args, "key");

        if (!meteorPresent()) {
            return meteorAbsentJson("set-meteor-keybind");
        }

        Object module = resolveMeteorModule(moduleName);
        if (module == null) {
            return errorJson("No Meteor module named '" + moduleName + "' found.");
        }

        int glfwKey = parseGlfwKey(keyName);
        if (glfwKey < 0) {
            return errorJson("Unknown key name '" + keyName + "'. Use a single letter (A-Z, 0-9), "
                    + "or a named key like SPACE, LEFT_SHIFT, F1-F12, NUM_0-NUM_9.");
        }

        int modifierFlags = parseModifiers(args);

        try {
            // Module.keybind is a public field of type Keybind
            java.lang.reflect.Field keybindField = module.getClass().getField("keybind");
            Object keybind = keybindField.get(module);

            // Keybind.set(boolean isKey, int value, int modifiers)
            java.lang.reflect.Method setMethod = keybind.getClass().getMethod("set", boolean.class, int.class, int.class);
            setMethod.invoke(keybind, true, glfwKey, modifierFlags);

            String keybindLabel = keybind.toString();

            // Persist to Meteor's config so the keybind survives restarts
            persistMeteorSystems();

            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("module", moduleName);
            result.addProperty("key", keyName.toUpperCase());
            result.addProperty("glfwCode", glfwKey);
            result.addProperty("keybindLabel", keybindLabel);
            result.addProperty("modifiers", modifierFlags);
            return result;
        } catch (Throwable error) {
            return errorJson("Failed to set keybind for '" + moduleName + "': " + error.getMessage());
        }
    }

    /**
     * list-meteor-modules: List all available Meteor modules with their active
     * state and current keybind. Useful for discovery and verification.
     *
     * Args:
     * filter (optional) — substring filter on module name (case-insensitive)
     *
     * Returns: { ok, count, modules: [{ name, isActive, keybind }] }
     */
    static JsonObject listMeteorModules(Minecraft client, JsonObject args) {
        String filter = optionalString(args, "filter", "").toLowerCase();

        if (!meteorPresent()) {
            return meteorAbsentJson("list-meteor-modules");
        }

        try {
            Object modules = cachedMeteorModules;
            // Modules.getAll() → Collection<Module>
            java.lang.reflect.Method getAllMethod = modules.getClass().getMethod("getAll");
            @SuppressWarnings("unchecked")
            java.util.Collection<Object> allModules = (java.util.Collection<Object>) getAllMethod.invoke(modules);

            JsonArray moduleArray = new JsonArray();
            int count = 0;
            for (Object mod : allModules) {
                String name = readMeteorModuleName(mod);
                if (name == null) continue;
                if (!filter.isEmpty() && !name.toLowerCase().contains(filter)) continue;

                java.lang.reflect.Method isActiveMethod = mod.getClass().getMethod("isActive");
                boolean active = (boolean) isActiveMethod.invoke(mod);

                java.lang.reflect.Field keybindField = mod.getClass().getField("keybind");
                Object keybind = keybindField.get(mod);
                String keybindLabel = keybind != null ? keybind.toString(): "None";

                JsonObject entry = new JsonObject();
                entry.addProperty("name", name);
                entry.addProperty("isActive", active);
                entry.addProperty("keybind", keybindLabel);
                moduleArray.add(entry);
                count++;
            }

            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("count", count);
            result.add("modules", moduleArray);
            return result;
        } catch (Throwable error) {
            return errorJson("Failed to list Meteor modules: " + error.getMessage());
        }
    }

    /**
     * Read a Meteor Module's name as a String, handling both legacy (plain String
     * field) and newer Meteor versions (StringSetting field). In newer Meteor,
     * Module.name is a StringSetting; calling.get() on it returns the actual
     * String value.
     */
    static String readMeteorModuleName(Object mod) {
        try {
            java.lang.reflect.Field nameField = mod.getClass().getField("name");
            Object nameVal = nameField.get(mod);
            if (nameVal instanceof String) return (String) nameVal;
            // StringSetting (or any Setting<String>) — call.get() to extract the value
            java.lang.reflect.Method getMethod = nameVal.getClass().getMethod("get");
            Object result = getMethod.invoke(nameVal);
            return result != null ? result.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Resolve a Meteor Module by name (case-insensitive).
     * Iterates over all modules manually so we are independent of Meteor's
     * internal Modules.get(String) implementation, which may also be broken
     * when Module.name is a StringSetting rather than a plain String.
     */
    static Object resolveMeteorModule(String name) {
        try {
            // First try Meteor's own lookup (works on older Meteor versions)
            Object modules = cachedMeteorModules;
            try {
                java.lang.reflect.Method getMethod = modules.getClass().getMethod("get", String.class);
                Object result = getMethod.invoke(modules, name);
                if (result != null) return result;
            } catch (Throwable ignored) {
                // Fall through to manual iteration
            }
            // Manual iteration fallback (handles StringSetting name fields)
            java.lang.reflect.Method getAllMethod = modules.getClass().getMethod("getAll");
            @SuppressWarnings("unchecked")
            java.util.Collection<Object> allModules = (java.util.Collection<Object>) getAllMethod.invoke(modules);
            String lowerName = name.toLowerCase();
            for (Object mod : allModules) {
                String modName = readMeteorModuleName(mod);
                if (modName != null && modName.toLowerCase().equals(lowerName)) return mod;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Call Systems.save() to persist Meteor module config (keybinds, active state). */
    static void persistMeteorSystems() {
        try {
            Class<?> systemsClass = Class.forName("meteordevelopment.meteorclient.systems.Systems");
            java.lang.reflect.Method saveMethod = systemsClass.getMethod("save");
            saveMethod.invoke(null);
        } catch (Throwable ignored) {
            // Best-effort persistence; keybind still works in-session without it.
        }
    }

    /** Standard error response when Meteor Client is not installed. */
    static JsonObject meteorAbsentJson(String toolName) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("meteorInstalled", false);
        result.addProperty("error", "Meteor Client is not installed. Install the Meteor Client mod "
                + "to use " + toolName + ". The bridge declares `suggests: meteor-client` — it is optional.");
        return result;
    }

    /**
     * Parse a key name to its GLFW key code.
     * Accepts: single letters A-Z, digits 0-9, function keys F1-F25,
     * named keys (SPACE, ENTER, LEFT_SHIFT, etc.), and numeric keypad NUM_0-NUM_9.
     * Returns -1 for unrecognized keys.
     */
    static int parseGlfwKey(String keyName) {
        if (keyName == null || keyName.isEmpty()) return -1;
        String upper = keyName.trim().toUpperCase();

        // GLFW constant names: GLFW_KEY_<NAME>
        // We map common names to their GLFW constants.
        switch (upper) {
            case "SPACE": case "SPACEBAR": return org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE;
            case "APOSTROPHE": case "APOS": return org.lwjgl.glfw.GLFW.GLFW_KEY_APOSTROPHE;
            case "COMMA": return org.lwjgl.glfw.GLFW.GLFW_KEY_COMMA;
            case "MINUS": case "DASH": return org.lwjgl.glfw.GLFW.GLFW_KEY_MINUS;
            case "PERIOD": case "DOT": return org.lwjgl.glfw.GLFW.GLFW_KEY_PERIOD;
            case "SLASH": return org.lwjgl.glfw.GLFW.GLFW_KEY_SLASH;
            case "SEMICOLON": case "SEMI": return org.lwjgl.glfw.GLFW.GLFW_KEY_SEMICOLON;
            case "EQUAL": case "EQUALS": return org.lwjgl.glfw.GLFW.GLFW_KEY_EQUAL;
            case "LEFT_BRACKET": case "LBRACKET": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_BRACKET;
            case "RIGHT_BRACKET": case "RBRACKET": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_BRACKET;
            case "BACKSLASH": return org.lwjgl.glfw.GLFW.GLFW_KEY_BACKSLASH;
            case "GRAVE": case "BACKTICK": return org.lwjgl.glfw.GLFW.GLFW_KEY_GRAVE_ACCENT;
            case "ENTER": case "RETURN": return org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;
            case "TAB": return org.lwjgl.glfw.GLFW.GLFW_KEY_TAB;
            case "BACKSPACE": case "BACK": return org.lwjgl.glfw.GLFW.GLFW_KEY_BACKSPACE;
            case "INSERT": return org.lwjgl.glfw.GLFW.GLFW_KEY_INSERT;
            case "DELETE": case "DEL": return org.lwjgl.glfw.GLFW.GLFW_KEY_DELETE;
            case "RIGHT": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT;
            case "LEFT": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT;
            case "DOWN": return org.lwjgl.glfw.GLFW.GLFW_KEY_DOWN;
            case "UP": return org.lwjgl.glfw.GLFW.GLFW_KEY_UP;
            case "PAGE_UP": case "PAGEUP": return org.lwjgl.glfw.GLFW.GLFW_KEY_PAGE_UP;
            case "PAGE_DOWN": case "PAGEDOWN": return org.lwjgl.glfw.GLFW.GLFW_KEY_PAGE_DOWN;
            case "HOME": return org.lwjgl.glfw.GLFW.GLFW_KEY_HOME;
            case "END": return org.lwjgl.glfw.GLFW.GLFW_KEY_END;
            case "CAPS_LOCK": case "CAPSLOCK": return org.lwjgl.glfw.GLFW.GLFW_KEY_CAPS_LOCK;
            case "SCROLL_LOCK": case "SCROLLLOCK": return org.lwjgl.glfw.GLFW.GLFW_KEY_SCROLL_LOCK;
            case "NUM_LOCK": case "NUMLOCK": return org.lwjgl.glfw.GLFW.GLFW_KEY_NUM_LOCK;
            case "ESCAPE": case "ESC": return org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;
            // Modifier keys (can be bound, not just used as modifiers)
            case "LEFT_SHIFT": case "LSHIFT": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SHIFT;
            case "RIGHT_SHIFT": case "RSHIFT": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_SHIFT;
            case "LEFT_CONTROL": case "LCTRL": case "LEFT_CTRL": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_CONTROL;
            case "RIGHT_CONTROL": case "RCTRL": case "RIGHT_CTRL": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_CONTROL;
            case "LEFT_ALT": case "LALT": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_ALT;
            case "RIGHT_ALT": case "RALT": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_ALT;
            case "LEFT_SUPER": case "LSUPER": case "LEFT_CMD": return org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SUPER;
            case "RIGHT_SUPER": case "RSUPER": case "RIGHT_CMD": return org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT_SUPER;
            default: break;
        }

        // Function keys F1-F25
        if (upper.matches("F([1-9]|1[0-9]|2[0-5])")) {
            int num = Integer.parseInt(upper.substring(1));
            return org.lwjgl.glfw.GLFW.GLFW_KEY_F1 + (num - 1);
        }

        // Numeric keypad NUM_0-NUM_9
        if (upper.matches("NUM_([0-9])")) {
            int num = Integer.parseInt(upper.substring(4));
            return org.lwjgl.glfw.GLFW.GLFW_KEY_KP_0 + num;
        }

        // Single letter A-Z → GLFW_KEY_A through GLFW_KEY_Z
        if (upper.length() == 1) {
            char c = upper.charAt(0);
            if (c >= 'A' && c <= 'Z') return org.lwjgl.glfw.GLFW.GLFW_KEY_A + (c - 'A');
            // Single digit 0-9 → GLFW_KEY_0 through GLFW_KEY_9
            if (c >= '0' && c <= '9') return org.lwjgl.glfw.GLFW.GLFW_KEY_0 + (c - '0');
        }

        return -1; // unrecognized
    }

    /**
     * Parse the optional "modifiers" array into GLFW modifier bit flags.
     * Accepts: "shift", "ctrl" (or "control"), "alt", "super" (or "cmd", "win")
     */
    static int parseModifiers(JsonObject args) {
        JsonElement modsElement = args.get("modifiers");
        if (modsElement == null || modsElement.isJsonNull() || !modsElement.isJsonArray()) {
            return 0;
        }
        JsonArray modsArray = modsElement.getAsJsonArray();
        int flags = 0;
        for (JsonElement el : modsArray) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) continue;
            String mod = el.getAsString().trim().toLowerCase();
            switch (mod) {
                case "shift": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_SHIFT; break;
                case "ctrl": case "control": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_CONTROL; break;
                case "alt": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_ALT; break;
                case "super": case "cmd": case "win": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_SUPER; break;
                case "capslock": case "caps_lock": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_CAPS_LOCK; break;
                case "numlock": case "num_lock": flags |= org.lwjgl.glfw.GLFW.GLFW_MOD_NUM_LOCK; break;
                default: break;
            }
        }
        return flags;
    }
}
