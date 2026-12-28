package net.minecraft.core.component;
import net.minecraft.client.*; import net.minecraft.client.player.*; import net.minecraft.client.multiplayer.*; import net.minecraft.core.*; import net.minecraft.world.entity.*; import net.minecraft.world.entity.player.*; import net.minecraft.world.item.*; import net.minecraft.world.inventory.*; import net.minecraft.world.level.block.*; import net.minecraft.world.level.block.state.*; import net.minecraft.world.level.block.state.properties.*; import net.minecraft.world.phys.*; import net.minecraft.world.*; import net.minecraft.network.chat.*; import java.util.*;
public class DataComponents  {
public static final DataComponentType<net.minecraft.world.food.FoodProperties> FOOD=new DataComponentType<>(); public static final DataComponentType<net.minecraft.world.item.component.ItemAttributeModifiers> ATTRIBUTE_MODIFIERS=new DataComponentType<>(); public static final DataComponentType<Component> CUSTOM_NAME=new DataComponentType<>();
}
