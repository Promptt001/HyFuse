package net.minecraft.client.multiplayer;
import net.minecraft.client.*; import net.minecraft.client.player.*; import net.minecraft.client.multiplayer.*; import net.minecraft.core.*; import net.minecraft.world.entity.*; import net.minecraft.world.entity.player.*; import net.minecraft.world.item.*; import net.minecraft.world.inventory.*; import net.minecraft.world.level.block.*; import net.minecraft.world.level.block.state.*; import net.minecraft.world.level.block.state.properties.*; import net.minecraft.world.phys.*; import net.minecraft.world.*; import net.minecraft.network.chat.*; import java.util.*;
public class ClientPacketListener  {
public static final List<String> SENT=Collections.synchronizedList(new ArrayList<>()); public void sendChat(String s){SENT.add(s);} public void sendCommand(String s){SENT.add("/"+s);} public void send(Object o){} public Object recipes(){return null;} public Object getServerData(){return null;}
}
