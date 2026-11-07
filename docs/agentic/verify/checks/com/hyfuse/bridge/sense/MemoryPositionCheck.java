package com.hyfuse.bridge.sense;
import com.google.gson.JsonObject;
/** I-140 reproduction: position query for a coordinate outside -128..127. */
public final class MemoryPositionCheck {
    public static void main(String[] a) throws Exception {
        java.nio.file.Path f = java.nio.file.Files.createTempFile("hyfuse-mem", ".json");
        java.nio.file.Files.delete(f);
        MemoryStore s = new MemoryStore(f);
        for (int[] p : new int[][]{{5, 64, -7}, {728959, 64, -1284118}, {200, 70, 300}}) {
            JsonObject rec = new JsonObject();
            rec.addProperty("id", "poi:" + p[0]);
            rec.addProperty("kind", "poi");
            JsonObject pos = new JsonObject();
            pos.addProperty("x", p[0]); pos.addProperty("y", p[1]); pos.addProperty("z", p[2]);
            rec.add("position", pos);
            s.upsert(rec);
            int hits = s.query(null, null, p[0], p[1], p[2]).size();
            System.out.println("query(" + p[0] + "," + p[1] + "," + p[2] + ") -> " + hits + (hits == 1 ? " ok" : " FAIL"));
        }
    }
}
