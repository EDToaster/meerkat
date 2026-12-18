package com.tailscale.mclink;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.util.List;

/** A page of saved worlds. Only names and visit dates are shown or narrated. */
public final class SavedWorldsScreen extends Screen {
    private static final int PER_PAGE = 3;
    private static final int PADDING = 14;
    private static final int GAP = 7;
    private static final int PAGER_WIDTH = 84;

    private final Screen parent;
    private final SavedWorlds worlds = McLinkClient.savedWorlds();
    private final WorldPostcard[] cards = new WorldPostcard[PER_PAGE];
    private List<SavedWorlds.Entry> entries = List.of();
    private SavedWorlds.Entry selected;
    private int page;
    private Button previous;
    private Button next;
    private Button rename;
    private Button forget;
    private int left;
    private int top;
    private int contentWidth;
    private int footer;
    private Component status = Component.empty();
    private List<FormattedCharSequence> lines = List.of();
    private boolean joining;
    private boolean reportedSetAside;

    public SavedWorldsScreen(Screen parent) {
        super(Component.translatable("mclink.saved.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        entries = worlds.list();
        // A rename or a visit can change the order. Follow the same world across pages.
        if (selected != null) {
            String invite = selected.invite();
            selected = entries.stream().filter(e -> e.invite().equals(invite)).findFirst().orElse(null);
        }
        page = selected == null ? Math.min(page, lastPage()) : entries.indexOf(selected) / PER_PAGE;
        if (worlds.isDamaged()) {
            status = describe(new SavedWorlds.RefusedException(SavedWorlds.Refusal.DAMAGED_FILE));
        } else if (!reportedSetAside) {
            reportedSetAside = true;
            worlds.setAsideFile().ifPresent(file -> status =
                    Component.translatable("mclink.saved.unreadable", file.getFileName().toString()));
        }

        int panelHeight = Math.min(242, height - 16);
        int panelWidth = Math.min(panelHeight * 3 / 2 + 8, width - 16);
        int cardWidth = (panelWidth - 2 * PADDING - (PER_PAGE - 1) * GAP) / PER_PAGE;
        contentWidth = PER_PAGE * cardWidth + (PER_PAGE - 1) * GAP;
        left = (width - contentWidth) / 2;
        top = (height - panelHeight) / 2 + PADDING;
        footer = top + panelHeight - 2 * PADDING - 20;
        int right = left + contentWidth;
        for (int i = 0; i < PER_PAGE; i++) {
            WorldPostcard card = new WorldPostcard(font, left + i * (cardWidth + GAP), top + 41, cardWidth,
                    this::selectEntry, this::join);
            cards[i] = addRenderableWidget(card);
            addRenderableWidget(card.join);
            addRenderableWidget(card.options);
        }
        previous = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.previous"),
                b -> turn(-1), right - PAGER_WIDTH, top + 11, 20, 20, FieldGuide.Tone.SECONDARY));
        previous.setTooltip(Tooltip.create(Component.translatable("mclink.saved.previous_hint")));
        next = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.next"),
                b -> turn(1), right - 20, top + 11, 20, 20, FieldGuide.Tone.SECONDARY));
        next.setTooltip(Tooltip.create(Component.translatable("mclink.saved.next_hint")));
        rename = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.rename"),
                b -> renameSelected(), right - 123, footer, 59, 20, FieldGuide.Tone.SECONDARY));
        forget = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.forget"),
                b -> forgetSelected(), right - 59, footer, 59, 20, FieldGuide.Tone.DANGER));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.back"),
                b -> onClose(), left, footer, 110, 20, FieldGuide.Tone.LINK));
        displayPage();
    }

    private int lastPage() {
        return Math.max(0, entries.size() - 1) / PER_PAGE;
    }

    private void displayPage() {
        for (int i = 0; i < PER_PAGE; i++) {
            int index = page * PER_PAGE + i;
            cards[i].display(index < entries.size() ? entries.get(index) : null);
        }
        updateActions();
    }

    private boolean turn(int direction) {
        int target = page + direction;
        if (joining || target == page || target < 0 || target > lastPage()) return false;
        page = target;
        selected = null;
        status = Component.empty();
        displayPage();
        return true;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return scrollY != 0 && turn(scrollY > 0 ? -1 : 1);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return switch (keyCode) {
            case GLFW.GLFW_KEY_PAGE_UP -> turn(-1);
            case GLFW.GLFW_KEY_PAGE_DOWN -> turn(1);
            case GLFW.GLFW_KEY_HOME -> turn(-page);
            case GLFW.GLFW_KEY_END -> turn(lastPage() - page);
            default -> super.keyPressed(keyCode, scanCode, modifiers);
        };
    }

    /** The names on all pages, in the order shown. */
    public List<String> names() {
        return entries.stream().map(SavedWorlds.Entry::name).toList();
    }

    /** Opens the page containing this world and selects it as a click on its postcard does. */
    public boolean select(String name) {
        if (joining) return false;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).name().equals(name)) {
                page = i / PER_PAGE;
                selectEntry(entries.get(i));
                displayPage();
                return true;
            }
        }
        return false;
    }

    private void selectEntry(SavedWorlds.Entry entry) {
        if (joining) return;
        if (entry != selected) status = Component.empty();
        selected = entry;
        updateActions();
    }

    /** The message below the cards: progress, or why the last action failed. */
    public Component status() {
        return status;
    }

    @Override
    public void onClose() {
        McLinkClient.state().stop();
        minecraft.setScreen(parent);
    }

    @Override
    public Component getNarrationMessage() {
        Component count = entries.isEmpty() ? Component.translatable("mclink.saved.empty_hint")
                : Component.translatable("mclink.saved.count", entries.size());
        Component selection = selected == null ? Component.empty()
                : Component.translatable("mclink.saved.selected", selected.name());
        return CommonComponents.joinForNarration(title, count, selection, status);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.renderBackground(graphics, mouseX, mouseY, delta);
        FieldGuide.panel(graphics, left - PADDING, top - PADDING, contentWidth + 2 * PADDING,
                footer + 20 - top + 2 * PADDING);
        FieldGuide.heading(graphics, font, FieldGuide.brand(), title, left, top, contentWidth - PAGER_WIDTH - 4);
        Component count = Component.translatable("mclink.saved.count", entries.size());
        int right = left + contentWidth;
        graphics.drawString(font, count, right - font.width(count), top + (lastPage() > 0 ? 0 : 17), FieldGuide.MUTED, false);
        if (lastPage() > 0) {
            Component position = Component.translatable("mclink.saved.page", page + 1, lastPage() + 1);
            graphics.drawString(font, position, right - (PAGER_WIDTH + font.width(position)) / 2,
                    top + 17, FieldGuide.MUTED, false);
        }
        FieldGuide.rule(graphics, left, top + 33, contentWidth);
        FieldGuide.rule(graphics, left, footer - 6, contentWidth);
        int y = footer - 12 - lines.size() * 10;
        if (entries.isEmpty()) drawEmpty(graphics, (top + 41 + y) / 2);
        for (FormattedCharSequence line : lines) {
            graphics.drawString(font, line, left, y, joining ? FieldGuide.GREEN : FieldGuide.RED, false);
            y += 10;
        }
    }

    private void drawEmpty(GuiGraphics graphics, int middle) {
        Component empty = Component.translatable("mclink.saved.empty").withStyle(ChatFormatting.BOLD);
        List<FormattedCharSequence> hint = font.split(Component.translatable("mclink.saved.empty_hint"), contentWidth - 24);
        int y = middle - 8 - hint.size() * 6;
        graphics.drawString(font, empty, (width - font.width(empty)) / 2, y, FieldGuide.INK, false);
        y += 17;
        for (FormattedCharSequence line : hint) {
            graphics.drawString(font, line, (width - font.width(line)) / 2, y, FieldGuide.MUTED, false);
            y += 12;
        }
    }

    private void join(SavedWorlds.Entry entry) {
        if (entry == null || joining) return;
        selected = entry;
        joining = true;
        status = Component.translatable("mclink.saved.joining", entry.name());
        updateActions();
        McLinkClient.state().join(minecraft, this, entry.invite()).whenComplete((ignored, error) -> minecraft.execute(() -> {
            joining = false;
            status = error == null ? Component.empty() : describe(error, entry.name());
            updateActions();
        }));
    }

    private void renameSelected() {
        if (selected != null && !joining) {
            status = Component.empty();
            minecraft.setScreen(SavedWorldNameScreen.rename(this, selected));
        }
    }

    private void forgetSelected() {
        if (selected == null || joining) return;
        SavedWorlds.Entry entry = selected;
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                try {
                    worlds.forget(entry.invite());
                    status = Component.empty();
                } catch (IOException e) {
                    status = describe(e);
                }
            }
            minecraft.setScreen(this);
        }, Component.translatable("mclink.saved.forget.title", entry.name()),
                Component.translatable("mclink.saved.forget.message"),
                Component.translatable("mclink.saved.forget"), CommonComponents.GUI_CANCEL));
    }

    private void updateActions() {
        previous.visible = next.visible = lastPage() > 0;
        previous.active = page > 0 && !joining;
        next.active = page < lastPage() && !joining;
        rename.visible = forget.visible = selected != null;
        rename.active = forget.active = selected != null && !joining;
        lines = status.getString().isEmpty() ? List.of() : font.split(status, contentWidth);
        int bottom = footer - 14 - (lines.isEmpty() ? 0 : lines.size() * 10 + 5);
        for (WorldPostcard card : cards) card.layout(bottom, selected, joining);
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
    static Component describe(Throwable error, String name) {
        Component general = Notices.failure(error).orElse(Component.empty());
        return switch (String.valueOf(HelperFailure.of(error).code())) {
            case ErrorMessages.HOST_OFFLINE -> Component.translatable("mclink.saved.host_offline", name);
            case ErrorMessages.INVALID_INVITE -> Component.translatable("mclink.saved.invalid_invite", name);
            default -> general;
        };
    }
}
