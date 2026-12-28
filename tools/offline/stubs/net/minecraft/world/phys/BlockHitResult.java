package net.minecraft.world.phys;
import net.minecraft.client.*; import net.minecraft.client.player.*; import net.minecraft.client.multiplayer.*; import net.minecraft.core.*; import net.minecraft.world.entity.*; import net.minecraft.world.entity.player.*; import net.minecraft.world.item.*; import net.minecraft.world.inventory.*; import net.minecraft.world.level.block.*; import net.minecraft.world.level.block.state.*; import net.minecraft.world.level.block.state.properties.*; import net.minecraft.world.phys.*; import net.minecraft.world.*; import net.minecraft.network.chat.*; import java.util.*;
public class BlockHitResult extends HitResult {
public BlockHitResult(Vec3 v,Direction d,BlockPos p,boolean b){} public BlockPos getBlockPos(){return null;} public Direction getDirection(){return Direction.UP;}
}
