package com.tailscale.mclink.forge;

import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.McLinkClient;
import com.tailscale.mclink.ModInventory.ModInfo;
import cpw.mods.niofs.union.UnionFileSystem;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModContainer;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.forgespi.language.IModFileInfo;
import net.minecraftforge.forgespi.language.IModInfo;
import net.minecraftforge.forgespi.locating.IDependencyLocator;
import net.minecraftforge.forgespi.locating.IModFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Mod(McLinkForge.MOD_ID)
public final class McLinkForge {
    public static final String MOD_ID = "meerkat";

    public McLinkForge() {
        // Forge constructs every mod on a dedicated server too, where the game's client
        // classes are missing. Everything that names one is in Client, which is loaded here only.
        if (FMLEnvironment.dist.isClient()) {
            Client.start(ModLoadingContext.get().getActiveContainer());
        }
    }

    private static final class Client implements LoaderPlatform {
        /** What the loader lists as mods that no player installed: the game and the loader. */
        private static final Set<String> NOT_MODS = Set.of("minecraft", "forge", "java");

        private final ModContainer container;

        private Client(ModContainer container) {
            this.container = container;
        }

        static void start(ModContainer container) {
            McLinkClient.init(new Client(container));
            // The event's class is given by name: the bus cannot always read it off a lambda.
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ScreenEvent.Init.Post.class, event ->
                    McLinkClient.afterScreenInit(Minecraft.getInstance(), event.getScreen(), event::addListener));
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent.class, event -> {
                if (event.phase == TickEvent.Phase.END) McLinkClient.endClientTick(Minecraft.getInstance());
            });
            MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, GameShuttingDownEvent.class,
                    event -> McLinkClient.clientStopping());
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
        public String loaderName() {
            return "forge";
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
         * out what a guest need not have, except Meerkat itself: a mod that another one bundles
         * (the guest gets it with that mod, which is compared itself), a mod file marked
         * {@code clientSideOnly}, and a mod whose display test says the other side need not
         * have it ({@code IGNORE_SERVER_VERSION} or {@code IGNORE_ALL_VERSION}, Forge's marker
         * for mods a remote game may lack).
         */
        private static List<ModInfo> mods(boolean serverSideOnly) {
            List<ModInfo> mods = new ArrayList<>();
            for (IModInfo mod : ModList.get().getMods()) {
                String id = mod.getModId();
                if (NOT_MODS.contains(id)
                        || (serverSideOnly && !id.equals(MOD_ID) && (bundled(mod) || clientSideOnly(mod) || optionalForGuests(id)))) {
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
            return file != null && file.getProvider() instanceof IDependencyLocator;
        }

        /** Whether the mod's file sets {@code clientSideOnly = true} in its mods.toml. */
        private static boolean clientSideOnly(IModInfo mod) {
            IModFileInfo info = mod.getOwningFile();
            return info != null && info.getConfig().<Object>getConfigElement("clientSideOnly")
                    .map(Boolean.TRUE::equals).orElse(false);
        }

        /** Whether the mod's display test lets a game without it connect, from mods.toml or set in code. */
        private static boolean optionalForGuests(String id) {
            try {
                return ModList.get().getModContainerById(id)
                        .flatMap(container -> container.getCustomExtension(IExtensionPoint.DisplayTest.class))
                        .map(test -> IExtensionPoint.DisplayTest.IGNORESERVERONLY.equals(test.suppliedVersion().get()))
                        .orElse(false);
            } catch (RuntimeException e) {
                // Another mod's display test failed; compare that mod rather than lose the list.
                return false;
            }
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
}
