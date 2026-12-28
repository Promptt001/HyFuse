package net.minecraft.resources;

public class ResourceKey<T>  {
final String s; public ResourceKey(String s){this.s=s;} public Identifier identifier(){return new Identifier(s);} public String toString(){return "ResourceKey[minecraft:dimension / "+s+"]";}
}
