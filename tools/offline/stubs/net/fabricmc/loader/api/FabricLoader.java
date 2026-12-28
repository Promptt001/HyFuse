package net.fabricmc.loader.api;

public class FabricLoader  {
static final FabricLoader I=new FabricLoader(); public static java.util.Set<String> MODS=new java.util.HashSet<>(); public static FabricLoader getInstance(){return I;} public java.nio.file.Path getConfigDir(){return java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),"hyfuse-stub-config");} public boolean isModLoaded(String s){return MODS.contains(s);} public java.util.Optional<ModContainer> getModContainer(String s){return java.util.Optional.empty();}
}
