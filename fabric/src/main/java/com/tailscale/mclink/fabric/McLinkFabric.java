package com.tailscale.mclink.fabric;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;

public final class McLinkFabric implements ClientModInitializer, LoaderPlatform {
    public static final String MOD_ID = "tailcat-for-minecraft";

    @Override
    public void onInitializeClient() {
        McLinkClient.init(this);
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) ->
                McLinkClient.afterScreenInit(client, screen, button -> Screens.getButtons(screen).add(button)));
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
}
