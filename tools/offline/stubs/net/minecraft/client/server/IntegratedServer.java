package net.minecraft.client.server;

public class IntegratedServer  {
final String s; public IntegratedServer(String s){this.s=s;} public net.minecraft.world.level.storage.WorldData getWorldData(){return new net.minecraft.world.level.storage.WorldData(s);}
}
