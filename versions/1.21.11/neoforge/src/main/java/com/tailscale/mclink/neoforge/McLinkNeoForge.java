package com.tailscale.mclink.neoforge;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ModInventory.ModInfo;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforgespi.language.IModInfo;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Mod(value = McLinkNeoForge.MOD_ID, dist = Dist.CLIENT)
public final class McLinkNeoForge implements LoaderPlatform {
    /** NeoForge mod IDs cannot contain hyphens, so this differs from the Fabric ID. */
    public static final String MOD_ID = "meerkat";
    /** What the loader lists as mods that no player installed: the game, the loader and what it bundles. */
    private static final Set<String> NOT_MODS = Set.of("minecraft", "neoforge", "java", "mixinextras");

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
        return !FMLEnvironment.isProduction();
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
    public String loaderName() {
        return "neoforge";
    }

    @Override
    public String minecraftVersion() {
        return ModList.get().getModContainerById("minecraft")
                .map(game -> game.getModInfo().getVersion().toString())
                .orElseGet(LoaderPlatform.super::minecraftVersion);
    }

    @Override
    public List<ModInfo> installedMods() {
        List<ModInfo> mods = new ArrayList<>();
        for (IModInfo mod : ModList.get().getMods()) {
            if (!NOT_MODS.contains(mod.getModId())) {
                mods.add(new ModInfo(mod.getModId(), mod.getDisplayName(), mod.getVersion().toString()));
            }
        }
        return mods;
    }

    // No classPathEntry override: FML 10 loads each mod from its JarContents primary path,
    // a file on the default filesystem (jar-in-jar libraries are extracted to disk first),
    // so code sources are already paths a plain JVM can open.
}
