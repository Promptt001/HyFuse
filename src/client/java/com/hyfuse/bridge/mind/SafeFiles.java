package com.hyfuse.bridge.mind;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

/** Small file helpers: whole-file replace, and append-only JSON lines. */
public final class SafeFiles {

    private SafeFiles() { }

    /** Write beside the target, then swap it in, so a crash leaves the old or the new file. */
    public static void writeAtomic(Path file, String text, boolean ownerOnly) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        if (ownerOnly) {
            try {
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
            } catch (UnsupportedOperationException windows) {
                Files.createFile(tmp); // the user profile's own permissions apply
            }
        }
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Append one object as one line. */
    public static void appendLine(Path file, JsonObject line) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, (endsMidLine(file) ? "\n" : "") + line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** The game was killed during a write. The next line must not be glued to the torn one. */
    private static boolean endsMidLine(Path file) throws IOException {
        if (!Files.exists(file) || Files.size(file) == 0) return false;
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(file.toFile(), "r")) {
            f.seek(f.length() - 1);
            return f.read() != '\n';
        }
    }

    /** Append, and move the file aside first when it has grown past the limit. */
    public static void appendRotating(Path file, JsonObject line, long maxBytes) throws IOException {
        if (Files.exists(file) && Files.size(file) > maxBytes) {
            Files.move(file, file.resolveSibling(file.getFileName() + ".old"),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        appendLine(file, line);
    }

    /** The last {@code max} readable lines. A torn final line is skipped. */
    public static List<JsonObject> readLines(Path file, int max) {
        List<JsonObject> out = new ArrayList<>();
        if (!Files.exists(file)) return out;
        try {
            for (String s : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                try {
                    if (!s.isBlank()) out.add(JsonParser.parseString(s).getAsJsonObject());
                } catch (RuntimeException torn) {
                    // a crash can cut the last line short; the others are intact
                }
            }
        } catch (IOException e) {
            return out;
        }
        return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
    }
}
