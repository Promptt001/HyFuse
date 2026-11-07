package com.hyfuse.bridge.dispatch;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
/** Test stub exposing only what the agent package calls. */
public final class ToolDispatcher {
    public static final class ToolException extends RuntimeException {
        private final String code;
        public ToolException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
    public static JsonObject agentGoalStart(Minecraft c, JsonObject a) { JsonObject o = new JsonObject(); o.addProperty("ok", false); o.addProperty("message", "stub"); return o; }
    public static JsonObject agentModeSet(Minecraft c, JsonObject a) { JsonObject o = new JsonObject(); o.addProperty("ok", true); return o; }
    public static JsonObject getAgentSnapshotPublic(Minecraft c) { return new JsonObject(); }
    public static boolean toggleMeteorModuleByNamePublic(Minecraft c, String m, boolean e) { return false; }
}
