package net.fabricmc.fabric.api.client.message.v1;

public class ClientReceiveMessageEvents  {
public interface C{void r(net.minecraft.network.chat.Component m,Object s,com.mojang.authlib.GameProfile p,Object b,java.time.Instant t);} public interface G{void r(net.minecraft.network.chat.Component m,boolean o);} public static final net.fabricmc.fabric.api.event.Event<C> CHAT=new net.fabricmc.fabric.api.event.Event<>(); public static final net.fabricmc.fabric.api.event.Event<G> GAME=new net.fabricmc.fabric.api.event.Event<>();
}
