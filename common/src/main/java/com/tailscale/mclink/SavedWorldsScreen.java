package com.tailscale.mclink;

import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;

/**
 * The worlds the player saved after joining them, with buttons to join one again, rename it
 * or forget it. Invitations are never drawn: a row shows the name and when it was last joined.
 */
public final class SavedWorldsScreen extends Screen {
    private static final int LIST_TOP = 32;
    private static final int ROW_HEIGHT = 24;
    private static final int ROW_WIDTH = 300;
    private static final int STATUS_LINES = 2;
    private static final int INFO = 0xdddddd;
    private static final int PROBLEM = 0xffaaaa;

    private final Screen parent;
    private final SavedWorlds worlds = McLinkClient.savedWorlds();
    private WorldList list;
    private Button join;
    private Button rename;
    private Button forget;
    private Component status = Component.empty();
    private int statusColor = INFO;
    private String selectedInvite;
    private boolean joining;
    private boolean reportedSetAside;

    public SavedWorldsScreen(Screen parent) {
        super(Component.translatable("mclink.saved.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        list = addRenderableWidget(new WorldList(minecraft, width, height - LIST_TOP - 60, LIST_TOP, ROW_HEIGHT));
        for (SavedWorlds.Entry entry : worlds.list()) {
            Row row = new Row(entry);
            list.add(row);
            if (entry.invite().equals(selectedInvite)) {
                list.setSelected(row);
            }
        }
        if (list.getSelected() == null) {
            selectedInvite = null;
        }
        if (worlds.isDamaged()) {
            show(describe(new SavedWorlds.RefusedException(SavedWorlds.Refusal.DAMAGED_FILE)), PROBLEM);
        } else if (!reportedSetAside) {
            reportedSetAside = true;
            worlds.setAsideFile().ifPresent(file -> show(
                    Component.translatable("mclink.saved.unreadable", file.getFileName().toString()), PROBLEM));
        }

        int y = height - 28;
        int x = width / 2 - 154;
        join = addRenderableWidget(Button.builder(Component.translatable("mclink.saved.join"), b -> joinSelected())
                .bounds(x, y, 74, 20).build());
        rename = addRenderableWidget(Button.builder(Component.translatable("mclink.saved.rename"), b -> renameSelected())
                .bounds(x + 78, y, 74, 20).build());
        forget = addRenderableWidget(Button.builder(Component.translatable("mclink.saved.forget"), b -> forgetSelected())
                .bounds(x + 156, y, 74, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_BACK, b -> onClose())
                .bounds(x + 234, y, 74, 20).build());
        updateButtons();
    }

    /** The names in the list, in the order shown. */
    public List<String> names() {
        return list.children().stream().map(row -> row.entry.name()).toList();
    }

    /** Selects the world with this name, as a click on its row does. Returns false if there is none. */
    public boolean select(String name) {
        for (Row row : list.children()) {
            if (row.entry.name().equals(name)) {
                list.setSelected(row);
                return true;
            }
        }
        return false;
    }

    /** The line under the list: progress, or why the last action failed. Empty when there is nothing to say. */
    public Component status() {
        return status;
    }

    @Override
    public void onClose() {
        McLinkClient.state().stop();
        minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);
        graphics.drawCenteredString(font, title, width / 2, 12, 0xffffff);
        if (list.children().isEmpty()) {
            int y = LIST_TOP + list.getHeight() / 2 - 16;
            graphics.drawCenteredString(font, Component.translatable("mclink.saved.empty"), width / 2, y, 0xffffff);
            for (FormattedCharSequence line : font.split(Component.translatable("mclink.saved.empty_hint"), ROW_WIDTH)) {
                y += 12;
                graphics.drawCenteredString(font, line, width / 2, y, 0xaaaaaa);
            }
        }
        List<FormattedCharSequence> lines = font.split(status, width - 40);
        int y = height - 54 + (lines.size() == 1 ? 5 : 0);
        for (FormattedCharSequence line : lines.subList(0, Math.min(STATUS_LINES, lines.size()))) {
            graphics.drawCenteredString(font, line, width / 2, y, statusColor);
            y += 10;
        }
    }

    private void joinSelected() {
        Row row = list.getSelected();
        if (row == null || joining) {
            return;
        }
        SavedWorlds.Entry entry = row.entry;
        joining = true;
        updateButtons();
        show(Component.translatable("mclink.saved.joining", entry.name()), INFO);
        McLinkClient.state().join(minecraft, this, entry.invite()).whenComplete((ignored, error) -> minecraft.execute(() -> {
            joining = false;
            if (error == null) {
                show(Component.empty(), INFO);
            } else {
                show(describe(error, entry.name()), PROBLEM);
            }
            updateButtons();
        }));
    }

    private void renameSelected() {
        Row row = list.getSelected();
        if (row != null && !joining) {
            show(Component.empty(), INFO);
            minecraft.setScreen(SavedWorldNameScreen.rename(this, row.entry));
        }
    }

    private void forgetSelected() {
        Row row = list.getSelected();
        if (row == null || joining) {
            return;
        }
        SavedWorlds.Entry entry = row.entry;
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                try {
                    worlds.forget(entry.invite());
                    show(Component.empty(), INFO);
                } catch (IOException e) {
                    show(describe(e), PROBLEM);
                }
            }
            minecraft.setScreen(this);
        }, Component.translatable("mclink.saved.forget.title", entry.name()),
                Component.translatable("mclink.saved.forget.message"),
                Component.translatable("mclink.saved.forget"), CommonComponents.GUI_CANCEL));
    }

    private void show(Component message, int color) {
        status = message;
        statusColor = color;
    }

    private void updateButtons() {
        boolean selected = list.getSelected() != null && !joining;
        join.active = selected;
        rename.active = selected;
        forget.active = selected;
    }

    /** Says why a change to the list was not made. */
    static Component describe(IOException failure) {
        if (failure instanceof SavedWorlds.RefusedException refused) {
            return switch (refused.reason()) {
                case LIST_FULL -> Component.translatable("mclink.saved.list_full", SavedWorlds.MAX_WORLDS);
                case INVITE_TOO_LONG -> Component.translatable("mclink.saved.invite_too_long");
                case DAMAGED_FILE -> Component.translatable("mclink.saved.damaged");
            };
        }
        return Component.translatable("mclink.saved.write_failed");
    }

    /**
     * Turns a failed join into a sentence and writes its cause to the log. The failures a
     * saved world meets most often name the world; the rest read as they do on the join screen.
     */
    private static Component describe(Throwable error, String name) {
        Component general = Notices.failure(error).orElse(Component.empty());
        return switch (String.valueOf(HelperFailure.of(error).code())) {
            case ErrorMessages.HOST_OFFLINE -> Component.translatable("mclink.saved.host_offline", name);
            case ErrorMessages.INVALID_INVITE -> Component.translatable("mclink.saved.invalid_invite", name);
            default -> general;
        };
    }

    private final class WorldList extends ObjectSelectionList<Row> {
        WorldList(Minecraft client, int width, int height, int y, int rowHeight) {
            super(client, width, height, y, rowHeight);
        }

        void add(Row row) {
            addEntry(row);
        }

        @Override
        public int getRowWidth() {
            return ROW_WIDTH;
        }

        @Override
        public void setSelected(Row row) {
            super.setSelected(row);
            selectedInvite = row == null ? null : row.entry.invite();
            if (join != null) {
                updateButtons();
            }
        }
    }

    private final class Row extends ObjectSelectionList.Entry<Row> {
        private final SavedWorlds.Entry entry;
        private final Component detail;
        private long lastClick;

        Row(SavedWorlds.Entry entry) {
            this.entry = entry;
            this.detail = (entry.lastJoined() <= 0
                    ? Component.translatable("mclink.saved.never_joined")
                    : Component.translatable("mclink.saved.last_joined", DateFormat
                            .getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(entry.lastJoined()))))
                    .withStyle(ChatFormatting.GRAY);
        }

        @Override
        public Component getNarration() {
            return Component.translatable("narrator.select", entry.name());
        }

        @Override
        public void render(GuiGraphics graphics, int index, int top, int left, int rowWidth, int rowHeight,
                           int mouseX, int mouseY, boolean hovered, float delta) {
            graphics.drawString(font, entry.name(), left + 3, top + 1, 0xffffff, false);
            graphics.drawString(font, detail, left + 3, top + 11, 0xffffff, false);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            list.setSelected(this);
            long now = Util.getMillis();
            if (now - lastClick < 250) {
                joinSelected();
            }
            lastClick = now;
            return true;
        }
    }
}
