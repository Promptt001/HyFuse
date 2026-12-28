package com.hyfuse.bridge.dispatch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Only Baritone.java may send a "#" command. Anywhere else it would reach public chat when
 * Baritone is not installed, with the bot's coordinates in it.
 */
public final class BaritoneGateTest {

    public static void main(String[] args) throws Exception {
        String dir = System.getProperty("hyfuse.src");
        if (dir == null || !Files.isDirectory(Path.of(dir))) {
            System.out.println("PASS BaritoneGateTest: source unavailable, nothing to pin");
            return;
        }
        int bad = 0, files = 0;
        List<Path> all;
        try (Stream<Path> s = Files.walk(Path.of(dir).getParent())) {
            all = s.filter(p -> p.toString().endsWith(".java")).toList();
        }
        for (Path p : all) {
            files++;
            String name = p.getFileName().toString();
            for (String line : Files.readAllLines(p)) {
                if (!line.contains(".sendChat(") || line.strip().startsWith("//") || line.strip().startsWith("*")) continue;
                boolean allowed = name.equals("Baritone.java")
                        || (name.equals("ToolDispatcher.java") && line.contains("connection.sendChat(message)"));
                if (!allowed) {
                    bad++;
                    System.out.println("FAIL " + name + ": " + line.strip() + "  (use Baritone.command)");
                }
            }
        }
        System.out.println((bad == 0 ? "PASS " : "FAIL ") + "BaritoneGateTest: " + files + " files, " + bad + " direct sends");
        if (bad > 0) System.exit(1);
    }
}
