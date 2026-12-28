package net.fabricmc.fabric.api.client.event.lifecycle.v1;

public class ClientTickEvents  {
public interface T{void onTick(net.minecraft.client.Minecraft c);} public static final net.fabricmc.fabric.api.event.Event<T> END_CLIENT_TICK=new net.fabricmc.fabric.api.event.Event<>(),START_CLIENT_TICK=new net.fabricmc.fabric.api.event.Event<>();
}
