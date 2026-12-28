package com.mojang.brigadier.arguments;

public class StringArgumentType  {
public static StringArgumentType greedyString(){return null;} public static StringArgumentType string(){return null;} public static String getString(com.mojang.brigadier.context.CommandContext<?> c,String n){return n;}
}
