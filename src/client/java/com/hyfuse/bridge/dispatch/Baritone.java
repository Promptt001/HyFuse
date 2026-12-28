package com.hyfuse.bridge.dispatch;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import static com.hyfuse.bridge.dispatch.MeteorTools.classExists;

/**
 * The only place that sends a Baritone command.
 *
 * <p>Baritone reads commands out of the player's own chat messages and stops them from
 * being sent. When it is not installed nothing stops them, and "#goto 120 64 -300" goes to
 * everyone on the server. So a command is sent only when Baritone is known to be there.
 *
 * <p>If your Baritone build is not recognised, start the game with
 * {@code -Dhyfuse.baritone=assume}.
 */
final class Baritone {

    private static volatile Boolean present;

    private Baritone() { }

    static boolean present() {
        Boolean known = present;
        if (known == null) {
            known = "assume".equalsIgnoreCase(System.getProperty("hyfuse.baritone", ""))
                    || modLoaded("baritone") || modLoaded("baritone-meteor")
                    || classExists("baritone.api.BaritoneAPI");
            present = known;
        }
        return known;
    }

    private static boolean modLoaded(String id) {
        try {
            return FabricLoader.getInstance().isModLoaded(id);
        } catch (Throwable outsideTheGame) {
            return false;
        }
    }

    /** Tests only. */
    static void presentForTests(Boolean value) {
        present = value;
    }

    /** Send one command, from any thread. */
    static void command(Minecraft client, String command) {
        if (!command.startsWith("#")) throw new IllegalArgumentException("not a Baritone command: " + command);
        if (!present()) {
            // Clean-up runs in finally blocks. With no Baritone there is nothing to stop.
            if (command.equals("#stop") || command.equals("#sel clear")) return;
            throw new ToolDispatcher.ToolException("BARITONE_MISSING",
                    "This action needs Baritone, which is not loaded. Nothing was sent.");
        }
        ClientGate.callOnClient(client, () -> {
            client.player.connection.sendChat(command);
            return null;
        });
    }
}
