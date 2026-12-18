package com.tailscale.mclink.neoforge;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import cpw.mods.niofs.union.UnionFileSystem;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;

import java.nio.file.Path;

@Mod(value = McLinkNeoForge.MOD_ID, dist = Dist.CLIENT)
public final class McLinkNeoForge implements LoaderPlatform {
    /** NeoForge mod IDs cannot contain hyphens, so this differs from the Fabric ID. */
    public static final String MOD_ID = "meerkat";

    private final ModContainer container;

    public McLinkNeoForge(ModContainer container) {
        this.container = container;
        McLinkClient.init(this);
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class, event ->
                McLinkClient.afterScreenInit(Minecraft.getInstance(), event.getScreen(), event::addListener));
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event ->
                McLinkClient.endClientTick(Minecraft.getInstance()));
        NeoForge.EVENT_BUS.addListener(GameShuttingDownEvent.class, event -> McLinkClient.clientStopping());
    }

    @Override
    public boolean isDevelopmentEnvironment() {
        return !FMLEnvironment.production;
    }

    @Override
    public Path gameDirectory() {
        return FMLPaths.GAMEDIR.get();
    }

    @Override
    public String modVersion() {
        return container.getModInfo().getVersion().toString();
    }

    @Override
    public Path classPathEntry(Path source) {
        // A union: URI identifies a filesystem in this JVM, not a path the worker can open.
        while (source.getFileSystem() instanceof UnionFileSystem union) {
            source = union.getPrimaryPath();
        }
        return source;
    }
}
