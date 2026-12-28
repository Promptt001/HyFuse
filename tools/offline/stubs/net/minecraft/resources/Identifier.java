package net.minecraft.resources;

public class Identifier  {
final String s; public Identifier(String s){this.s=s;} public String toString(){return s;} public String getPath(){return s.substring(s.indexOf(58)+1);} public String getNamespace(){return "minecraft";} public static Identifier parse(String s){return new Identifier(s);} public static Identifier tryParse(String s){return new Identifier(s);} public static Identifier withDefaultNamespace(String s){return new Identifier("minecraft:"+s);} public static Identifier fromNamespaceAndPath(String a,String b){return new Identifier(a+":"+b);}
}
