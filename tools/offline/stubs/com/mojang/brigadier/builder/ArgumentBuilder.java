package com.mojang.brigadier.builder;

public class ArgumentBuilder<S,T>  {
public interface C<S>{int run(com.mojang.brigadier.context.CommandContext<S> c);} public T then(ArgumentBuilder<S,?> b){return (T)this;} public T executes(C<S> c){return (T)this;}
}
