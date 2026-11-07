package net.fabricmc.loader.api;
/** Test stub: config dir under java.io.tmpdir/hyfuse-stub-config (no agent.json -> agent disabled). */
public class FabricLoader {
    private static final FabricLoader I = new FabricLoader();
    public static FabricLoader getInstance() { return I; }
    public java.nio.file.Path getConfigDir() { return java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "hyfuse-stub-config"); }
}
