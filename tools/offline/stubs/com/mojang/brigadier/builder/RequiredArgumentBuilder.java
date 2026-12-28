package com.mojang.brigadier.builder;

public class RequiredArgumentBuilder<S,A> extends ArgumentBuilder<S,RequiredArgumentBuilder<S,A>> {
public interface P<S>{java.util.concurrent.CompletableFuture<Object> get(com.mojang.brigadier.context.CommandContext<S> c,com.mojang.brigadier.suggestion.SuggestionsBuilder b);} public RequiredArgumentBuilder<S,A> suggests(P<S> p){return this;}
}
