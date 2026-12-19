package com.tailscale.mclink.smoke.forge;

import com.tailscale.mclink.smoke.SmokeTest;
import net.minecraft.client.Minecraft;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.common.Mod;

/** Development only, and only ever started as a client. */
@Mod("mclink_smoke")
public final class SmokeForge {
    public SmokeForge() {
        SmokeTest test = new SmokeTest("forge");
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent.class, event -> {
            if (event.phase == TickEvent.Phase.END) test.tick(Minecraft.getInstance());
        });
    }
}
