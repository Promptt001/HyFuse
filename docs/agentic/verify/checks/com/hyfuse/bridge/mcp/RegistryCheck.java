package com.hyfuse.bridge.mcp;
import com.google.gson.JsonObject;
/** P-06 schema checks on the real registry (gson-only class). */
public final class RegistryCheck {
    public static void main(String[] a) {
        JsonObject list = McpToolRegistry.toolsListResult();
        int n = list.getAsJsonArray("tools").size();
        JsonObject ss = McpToolRegistry.get("standing-stop").inputSchema().getAsJsonObject("properties").getAsJsonObject("wait");
        JsonObject et = McpToolRegistry.get("enqueue-tasks").inputSchema().getAsJsonObject("properties")
            .getAsJsonObject("tasks").getAsJsonObject("items").getAsJsonObject("properties").getAsJsonObject("tool");
        int emptyEnums = 0;
        for (var t : list.getAsJsonArray("tools")) {
            String js = t.toString();
            if (js.contains("\"enum\":[]")) emptyEnums++;
        }
        System.out.println("tools=" + n + " standing-stop.wait=" + ss + " enqueueEnum=" + et.getAsJsonArray("enum").size()
            + " emptyEnums=" + emptyEnums + " listBytes=" + list.toString().length());
    }
}
