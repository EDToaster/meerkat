package com.tailscale.mclink.neoforge;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ModInventory.ModInfo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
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
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.IModInfo;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Mod(value = McLinkNeoForge.MOD_ID, dist = Dist.CLIENT)
public final class McLinkNeoForge implements LoaderPlatform {
    public static final String MOD_ID = "meerkat";
    /** What the loader lists as mods that no player installed: the game, the loader and what it bundles. */
    private static final Set<String> NOT_MODS = Set.of("minecraft", "neoforge", "java", "mixinextras");

    private final ModContainer container;

    public McLinkNeoForge(ModContainer container) {
        this.container = container;
        McLinkClient.init(this);
        // JoinMultiplayerScreenMixin handles the server list on every layout pass.
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class, event -> {
            if (event.getScreen() instanceof PauseScreen screen) {
                McLinkClient.afterScreenInit(Minecraft.getInstance(), screen, event::addListener);
            }
        });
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
        return mods(false);
    }

    @Override
    public List<ModInfo> serverSideMods() {
        return mods(true);
    }

    /**
     * The mods the loader lists, without the game and the loader. A host's list also leaves
     * out a mod that another one bundles (jar-in-jar), except Meerkat itself: the guest gets
     * it with the mod that bundles it, which is compared itself. NeoForge's metadata cannot
     * tell a client-only mod apart, so those stay in.
     */
    private static List<ModInfo> mods(boolean serverSideOnly) {
        List<ModInfo> mods = new ArrayList<>();
        for (IModInfo mod : ModList.get().getMods()) {
            String id = mod.getModId();
            if (NOT_MODS.contains(id) || (serverSideOnly && !id.equals(MOD_ID) && bundled(mod))) {
                continue;
            }
            mods.add(new ModInfo(id, mod.getDisplayName(), mod.getVersion().toString()));
        }
        return mods;
    }

    /** Whether the mod came out of another mod's JAR (jar-in-jar) rather than the mods folder. */
    private static boolean bundled(IModInfo mod) {
        IModFileInfo info = mod.getOwningFile();
        IModFile file = info == null ? null : info.getFile();
        ModFileDiscoveryAttributes attributes = file == null ? null : file.getDiscoveryAttributes();
        return attributes != null && attributes.parent() != null;
    }

    // No classPathEntry override: FML 10 loads each mod from its JarContents primary path,
    // a file on the default filesystem (jar-in-jar libraries are extracted to disk first),
    // so code sources are already paths a plain JVM can open.
}
