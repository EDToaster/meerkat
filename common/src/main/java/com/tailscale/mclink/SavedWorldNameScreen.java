package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.io.IOException;

/** Asks for the name under which a world is kept in the saved worlds list. */
public final class SavedWorldNameScreen extends McScreen {
    private static final int PAD = 16;
    private static final int CONTENT_HEIGHT = 118;
    private final Screen parent;
    /** The ID of the saved world to rename, or null to save the world behind {@link #invite}. */
    private final String id;
    private final String invite;
    private final String initialName;
    private SavedWorlds.Entry editable;
    private GuideEditBox name;
    private Button save;
    private int left;
    private int top;
    private int contentWidth;
    private Component status = Component.empty();

    private SavedWorldNameScreen(Component title, Screen parent, String id, String invite, String initialName) {
        super(title);
        this.parent = parent;
        this.id = id;
        this.invite = invite;
        this.initialName = initialName;
    }

    /** Saves the world behind {@code invite}, suggesting {@code suggestedName}. */
    public static SavedWorldNameScreen save(Screen parent, String invite, String suggestedName) {
        return new SavedWorldNameScreen(Component.translatable("mclink.saved.save.title"), parent, null, invite, suggestedName);
    }

    /**
     * Renames a world that is already saved. It is found again by its ID, so that a world
     * which was forgotten or given another code meanwhile is not saved anew under its old code.
     */
    public static SavedWorldNameScreen rename(Screen parent, SavedWorlds.Entry entry) {
        return new SavedWorldNameScreen(Component.translatable("mclink.saved.rename.title"), parent,
                entry.id(), null, entry.name());
    }

    static SavedWorldNameScreen edit(Screen parent, SavedWorlds.Entry entry) {
        SavedWorldNameScreen screen = new SavedWorldNameScreen(Component.translatable("mclink.browser.edit"),
                parent, entry.id(), null, entry.name());
        screen.editable = entry;
        return screen;
    }

    @Override
    protected void init() {
        String typed = name == null ? initialName : name.getValue();
        contentWidth = Math.min(244, width - 2 * PAD - 16);
        left = (width - contentWidth) / 2;
        top = (height - CONTENT_HEIGHT) / 2;
        name = new GuideEditBox(font, left + 1, top + 57, contentWidth - 2, 22, Component.translatable("mclink.saved.name"));
        name.setMaxLength(SavedWorlds.MAX_NAME_LENGTH);
        name.setValue(typed);
        addRenderableWidget(name);
        if (editable != null) {
            addRenderableWidget(FieldGuide.button(Component.translatable("mclink.update_code"),
                    b -> openScreen(new UpdateCodeScreen(this, editable, updated -> editable = updated)),
                    left + contentWidth - 80, top + 34, 80, 19, FieldGuide.Tone.LINK));
        }
        int buttonWidth = (contentWidth - 6) / 2;
        int row = top + CONTENT_HEIGHT - 21;
        save = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.save"),
                b -> submit(), left, row, buttonWidth, 21, FieldGuide.Tone.PRIMARY));
        save.active = SavedWorlds.isUsableName(name.getValue());
        name.setResponder(value -> save.active = SavedWorlds.isUsableName(value));
        addRenderableWidget(FieldGuide.button(CommonComponents.GUI_CANCEL, b -> onClose(),
                left + contentWidth - buttonWidth, row, buttonWidth, 21, FieldGuide.Tone.SECONDARY));
        setInitialFocus(name);
    }

    private void submit() {
        if (!SavedWorlds.isUsableName(name.getValue())) {
            return;
        }
        try {
            if (id == null) {
                SavedWorlds.Entry saved = McLinkClient.savedWorlds().save(name.getValue(), invite, McCompat.epochMillis());
                if (SaveWorldPrompt.isGuest(minecraft)) SnapshotCapture.schedule(saved);
            } else if (McLinkClient.savedWorlds().renameById(id, name.getValue()).isEmpty()) {
                status = Component.translatable("mclink.saved.rename.missing");
                return;
            }
            onClose();
        } catch (IOException e) {
            status = SavedWorldsScreen.describe(e);
        }
    }

    @Override
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) {
        if (name.isFocused() && (keyCode == McKeys.ENTER || keyCode == McKeys.KP_ENTER)) {
            submit();
            return true;
        }
        return false;
    }

    @Override
    public void onClose() {
        openScreen(parent);
    }

    @Override
    public Component getNarrationMessage() {
        return CommonComponents.joinForNarration(title, status);
    }

    @Override
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        var lines = font.split(status, contentWidth);
        int extra = lines.isEmpty() ? 0 : 8 + 11 * lines.size();
        FieldGuide.panel(graphics, left - PAD, top - PAD, contentWidth + 2 * PAD, CONTENT_HEIGHT + 2 * PAD + extra);
        FieldGuide.heading(graphics, font, FieldGuide.brand(), title, left, top, contentWidth);
        FieldGuide.rule(graphics, left, top + 32, contentWidth);
        FieldGuide.text(graphics, font, name.getMessage(), left, top + 43, contentWidth, FieldGuide.INK);
        graphics.outline(left, name.getY() - 1, contentWidth, name.getHeight() + 2, FieldGuide.LINE);
        FieldGuide.rule(graphics, left, save.getY() - 9, contentWidth);
        int y = McCompat.bottom(save) + 8;
        for (FormattedCharSequence line : lines) {
            graphics.drawString(font, line, left, y, FieldGuide.RED, false);
            y += 11;
        }
    }
}
