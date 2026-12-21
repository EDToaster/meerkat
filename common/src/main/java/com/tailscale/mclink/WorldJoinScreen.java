package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Progress and recovery for a browser join. Never read the clipboard to rejoin a world. */
public final class WorldJoinScreen extends McScreen {
    private final Screen parent;
    private final SavedWorlds.Entry world;
    private Component message;
    private boolean failed;
    private boolean fixable;
    private boolean cancelled;

    private WorldJoinScreen(Screen parent, SavedWorlds.Entry world) {
        super(Component.literal(world.name()));
        this.parent = parent;
        this.world = world;
        message = Component.translatable("mclink.saved.joining", world.name());
    }

    static void start(Screen parent, SavedWorlds.Entry world) {
        WorldJoinScreen progress = new WorldJoinScreen(parent, world);
        Minecraft client = Minecraft.getInstance();
        McCompat.setScreen(client, progress);
        McLinkClient.state().join(client, parent, world.invite()).whenComplete((ignored, error) -> {
            if (error != null) client.execute(() -> progress.failure(error));
        });
    }

    private void failure(Throwable error) {
        if (HelperFailure.isCancellation(error)) {
            cancelled = true;
            return;
        }
        message = SavedWorldsScreen.describe(error, world.name());
        failed = true;
        fixable = UpdateCode.mayHelp(error);
        if (McCompat.currentScreen(minecraft) == this) rebuildWidgets();
    }

    @Override
    public void tick() {
        // The mod-mismatch dialog returns here after cancelling the attempt.
        if (cancelled) openScreen(parent);
    }

    @Override
    protected void init() {
        int x = width / 2;
        int y = height / 2 + 20;
        if (failed) {
            int w = fixable ? 96 : 196;
            addRenderableWidget(FieldGuide.button(Component.translatable("mclink.browser.retry"),
                    b -> start(parent, world), x - 98, y, w, 20, FieldGuide.Tone.PRIMARY));
            if (fixable) {
                addRenderableWidget(FieldGuide.button(Component.translatable("mclink.update_code"),
                        b -> openScreen(UpdateCodeScreen.andJoin(this, world, updated -> start(parent, updated))),
                        x + 2, y, w, 20, FieldGuide.Tone.SECONDARY));
            }
            y += 24;
        }
        addRenderableWidget(FieldGuide.button(failed ? Component.translatable("mclink.join.back") : CommonComponents.GUI_CANCEL,
                b -> onClose(), x - 98, y, 196, 20, FieldGuide.Tone.SECONDARY));
    }

    @Override
    public void onClose() {
        McLinkClient.state().stop();
        openScreen(parent);
    }

    @Override
    public Component getNarrationMessage() { return message; }

    @Override
    protected void drawBackground(McCanvas g, int mouseX, int mouseY, float delta) {
        int x = width / 2;
        int y = height / 2;
        FieldGuide.panel(g, x - 144, y - 72, 288, failed ? 150 : 126);
        FieldGuide.heading(g, font, FieldGuide.brand(), title, x - 130, y - 58, 260);
        Notices.drawCentered(g, font, message, x, y - 22, 260, failed ? FieldGuide.RED : FieldGuide.GREEN);
    }
}
