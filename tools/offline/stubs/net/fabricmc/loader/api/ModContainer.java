package net.fabricmc.loader.api;

public interface ModContainer  {
ModMetadata getMetadata(); interface ModMetadata{ V getVersion(); } interface V{String getFriendlyString();}
}
