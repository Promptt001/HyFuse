package com.hyfuse.bridge.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/** A model whose answers are written down in the test. */
public final class GoalScript {

    public final List<JsonObject> requests = new ArrayList<>();

    /** Becomes the model for the next goal. */
    public GoalScript(IntFunction<String> answers) {
        GoalSession.TRANSPORTS = (url, key) -> request -> {
            requests.add(JsonParser.parseString(request.toString()).getAsJsonObject());
            return answers.apply(requests.size() - 1);
        };
    }

    public static String say(String text) {
        JsonObject m = new JsonObject();
        m.addProperty("role", "assistant");
        m.addProperty("content", text);
        return wrap(m.toString());
    }

    public static String call(String tool, String args) {
        JsonObject f = new JsonObject();
        f.addProperty("name", tool);
        f.addProperty("arguments", args);
        return wrap("{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"c\",\"type\":\"function\",\"function\":" + f + "}]}");
    }

    private static String wrap(String message) {
        return "{\"choices\":[{\"message\":" + message + "}],\"usage\":{\"prompt_tokens\":900,\"completion_tokens\":20}}";
    }

    /** As after a restart of the game: only the files are left. */
    public static void forgetSession() throws Exception {
        var f = GoalSession.class.getDeclaredField("CURRENT");
        f.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicReference<?>) f.get(null)).set(null);
    }
}
