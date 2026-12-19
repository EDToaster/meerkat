package com.tailscale.mclink.smoke.fabric;

import com.tailscale.mclink.smoke.SmokeTest;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

public final class SmokeFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        SmokeTest test = new SmokeTest("fabric");
        ClientTickEvents.END_CLIENT_TICK.register(test::tick);
    }
}
