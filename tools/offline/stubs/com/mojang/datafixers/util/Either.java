package com.mojang.datafixers.util;

public class Either<A,B>  {
public java.util.Optional<A> left(){return java.util.Optional.empty();} public java.util.Optional<B> right(){return java.util.Optional.empty();} public Either<A,B> ifLeft(java.util.function.Consumer<A> c){return this;} public Either<A,B> ifRight(java.util.function.Consumer<B> c){return this;} public <T> T map(java.util.function.Function<A,T> a,java.util.function.Function<B,T> b){return null;}
}
