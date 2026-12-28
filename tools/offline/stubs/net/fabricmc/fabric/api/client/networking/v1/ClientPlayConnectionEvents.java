package net.fabricmc.fabric.api.client.networking.v1;

public class ClientPlayConnectionEvents  {
public interface D{void onPlayDisconnect(net.minecraft.client.multiplayer.ClientPacketListener h,net.minecraft.client.Minecraft c);} public static final net.fabricmc.fabric.api.event.Event<D> DISCONNECT=new net.fabricmc.fabric.api.event.Event<>();
}
