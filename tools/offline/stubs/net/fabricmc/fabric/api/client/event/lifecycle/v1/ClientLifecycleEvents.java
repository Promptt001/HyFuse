package net.fabricmc.fabric.api.client.event.lifecycle.v1;

public class ClientLifecycleEvents  {
public interface T{void on(net.minecraft.client.Minecraft c);} public static final net.fabricmc.fabric.api.event.Event<T> CLIENT_STOPPING=new net.fabricmc.fabric.api.event.Event<>(),CLIENT_STARTED=new net.fabricmc.fabric.api.event.Event<>();
}
