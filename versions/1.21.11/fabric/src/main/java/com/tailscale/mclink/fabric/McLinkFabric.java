package com.tailscale.mclink.fabric;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ModInventory.ModInfo;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModEnvironment;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.minecraft.client.gui.screens.PauseScreen;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class McLinkFabric implements ClientModInitializer, LoaderPlatform {
    public static final String MOD_ID = "meerkat";
    /** What the loader lists as mods that no player installed: the game, Java and the loader with what it bundles. */
    private static final Set<String> NOT_MODS = Set.of("minecraft", "java", "fabricloader", "mixinextras");

    @Override
    public void onInitializeClient() {
        McLinkClient.init(this);
        // JoinMultiplayerScreenMixin handles the server list on every layout pass.
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof PauseScreen) {
                McLinkClient.afterScreenInit(client, screen, button -> Screens.getButtons(screen).add(button));
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(McLinkClient::endClientTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> McLinkClient.clientStopping());
    }

    @Override
    public boolean isDevelopmentEnvironment() {
        return FabricLoader.getInstance().isDevelopmentEnvironment();
    }

    @Override
    public Path gameDirectory() {
        return FabricLoader.getInstance().getGameDir();
    }

    @Override
    public String modVersion() {
        return FabricLoader.getInstance().getModContainer(MOD_ID).orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
    }

    @Override
    public String loaderName() {
        return "fabric";
    }

    @Override
    public String minecraftVersion() {
        return FabricLoader.getInstance().getModContainer("minecraft")
                .map(game -> game.getMetadata().getVersion().getFriendlyString())
                .orElseGet(LoaderPlatform.super::minecraftVersion);
    }

    @Override
    public List<ModInfo> installedMods() {
        return mods(false);
    }

    @Override
    public List<ModInfo> serverSideMods() {
        return mods(true);
    }

    /**
     * The mods a player put into the mods folder. A mod that another one bundles is left out,
     * and so are the modules of Fabric API, which are bundled in an installed game and are
     * mods of their own in a development run; {@code fabric-api} itself stays. A host's
     * list also leaves out the mods that run on the client only, which a guest need not
     * have, except Meerkat itself.
     */
    private static List<ModInfo> mods(boolean serverSideOnly) {
        List<ModInfo> mods = new ArrayList<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            ModMetadata data = mod.getMetadata();
            String id = data.getId();
            boolean apiModule = id.startsWith("fabric-") && !id.equals("fabric-api")
                    && data.containsCustomValue("fabric-api:module-lifecycle");
            if (NOT_MODS.contains(id) || data.getType().equals("builtin") || apiModule
                    || mod.getContainingMod().isPresent()
                    || (serverSideOnly && data.getEnvironment() == ModEnvironment.CLIENT && !id.equals(MOD_ID))) {
                continue;
            }
            mods.add(new ModInfo(id, data.getName(), data.getVersion().getFriendlyString()));
        }
        return mods;
    }
}
