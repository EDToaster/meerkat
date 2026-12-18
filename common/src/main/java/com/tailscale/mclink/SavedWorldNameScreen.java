package com.tailscale.mclink;

import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;

/** Asks for the name under which a world is kept in the saved worlds list. */
public final class SavedWorldNameScreen extends Screen {
    private final Screen parent;
    private final String invite;
    private final String initialName;
    private EditBox name;
    private Button save;
    private Component status = Component.empty();

    private SavedWorldNameScreen(Component title, Screen parent, String invite, String initialName) {
        super(title);
        this.parent = parent;
        this.invite = invite;
        this.initialName = initialName;
    }

    /** Saves the world behind {@code invite}, suggesting {@code suggestedName}. */
    public static SavedWorldNameScreen save(Screen parent, String invite, String suggestedName) {
        return new SavedWorldNameScreen(Component.translatable("mclink.saved.save.title"), parent, invite, suggestedName);
    }

    /** Renames a world that is already saved. */
    public static SavedWorldNameScreen rename(Screen parent, SavedWorlds.Entry entry) {
        return new SavedWorldNameScreen(Component.translatable("mclink.saved.rename.title"), parent,
                entry.invite(), entry.name());
    }

    @Override
    protected void init() {
        String typed = name == null ? initialName : name.getValue();
        name = new EditBox(font, width / 2 - 102, height / 2 - 22, 204, 20, Component.translatable("mclink.saved.name"));
        name.setMaxLength(SavedWorlds.MAX_NAME_LENGTH);
        name.setValue(typed);
        name.setResponder(value -> save.active = SavedWorlds.isUsableName(value));
        addRenderableWidget(name);
        save = addRenderableWidget(Button.builder(Component.translatable("mclink.saved.save"), b -> submit())
                .bounds(width / 2 - 102, height / 2 + 12, 100, 20).build());
        save.active = SavedWorlds.isUsableName(typed);
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(width / 2 + 2, height / 2 + 12, 100, 20).build());
        setInitialFocus(name);
    }

    private void submit() {
        if (!SavedWorlds.isUsableName(name.getValue())) {
            return;
        }
        try {
            McLinkClient.savedWorlds().save(name.getValue(), invite, Util.getEpochMillis());
            onClose();
        } catch (IOException e) {
            status = SavedWorldsScreen.describe(e);
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
            submit();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);
        graphics.drawCenteredString(font, title, width / 2, height / 2 - 58, 0xffffff);
        graphics.drawString(font, Component.translatable("mclink.saved.name"), width / 2 - 102, height / 2 - 34, 0xa0a0a0);
        int y = height / 2 + 46;
        for (FormattedCharSequence line : font.split(status, width - 40)) {
            graphics.drawCenteredString(font, line, width / 2, y, 0xffaaaa);
            y += 10;
        }
    }
}
