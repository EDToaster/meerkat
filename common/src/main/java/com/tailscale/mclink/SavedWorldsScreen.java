package com.tailscale.mclink;

import com.tailscale.mclink.compat.McCanvas;
import com.tailscale.mclink.compat.McCompat;
import com.tailscale.mclink.compat.McKeys;
import com.tailscale.mclink.compat.McScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.io.IOException;
import java.util.List;

/** A page of saved worlds. Invitations never reach the renderer or narrator. */
public final class SavedWorldsScreen extends McScreen {
    private static final int PER_PAGE = 3;
    private static final int PADDING = 14;
    private static final int GAP = 7;
    private static final int PAGER_WIDTH = 84;
    private static final int ACTION_GAP = 4;
    private static final int UPDATE_WIDTH = 72;

    private final Screen parent;
    private final SavedWorlds worlds = McLinkClient.savedWorlds();
    private final WorldPostcard[] cards = new WorldPostcard[PER_PAGE];
    private PostcardTextures textures;
    private List<SavedWorlds.Entry> entries = List.of();
    private SavedWorlds.Entry selected;
    private int page;
    private Button previous;
    private Button refresh;
    private long refreshAfter;
    private Button next;
    private GuideButton update;
    private Button rename;
    private Button forget;
    private int left;
    private int top;
    private int contentWidth;
    private int footer;
    private Component status = Component.empty();
    private List<FormattedCharSequence> lines = List.of();
    private boolean joining;
    /** Whether the status is good news, which is drawn like progress and not like a failure. */
    private boolean confirmed;
    /** The world that the status reports a failed join of, as it was then; or null. */
    private SavedWorlds.Entry failed;
    /** Whether a new code may put that failure right. */
    private boolean fixable;
    private boolean reportedSetAside;

    public SavedWorldsScreen(Screen parent) {
        super(Component.translatable("mclink.saved.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        entries = worlds.list();
        // A failed join was reported for the name and the code the world had. If it has others
        // by now, or is gone, the report and what it offered are about a world that is no more.
        if (failed != null && !UpdateCode.stillFailed(failed, entries)) {
            report(Component.empty());
        }
        // A rename or a visit can change the order. Follow the same world across pages.
        // The ID stays when the world's code is replaced, which its invitation does not.
        if (selected != null) {
            selected = entry(selected.id());
        }
        page = selected == null ? Math.min(page, lastPage()) : entries.indexOf(selected) / PER_PAGE;
        if (worlds.isDamaged()) {
            report(describe(new SavedWorlds.RefusedException(SavedWorlds.Refusal.DAMAGED_FILE)));
        } else if (!reportedSetAside) {
            reportedSetAside = true;
            worlds.setAsideFile().ifPresent(file -> report(
                    Component.translatable("mclink.saved.unreadable", file.getFileName().toString())));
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
        Component label = Component.translatable("mclink.presence.refresh");
        int refreshRight = lastPage() > 0 ? right - PAGER_WIDTH - GAP : right;
        int buttonWidth = Math.min(font.width(label) + 20, refreshRight - left - 72);
        refresh = addRenderableWidget(FieldGuide.button(label, b -> {
            b.active = false;
            refreshAfter = McCompat.nowMillis() + 3000;
            McLinkClient.presence().refresh(visibleWorlds());
        }, refreshRight - buttonWidth, top + 11, buttonWidth, 20, FieldGuide.Tone.SECONDARY));
        if (buttonWidth < font.width(label) + 20) refresh.setTooltip(Tooltip.create(label));
        previous = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.previous"),
                b -> turn(-1), right - PAGER_WIDTH, top + 11, 20, 20, FieldGuide.Tone.SECONDARY));
        previous.setTooltip(Tooltip.create(Component.translatable("mclink.saved.previous_hint")));
        next = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.next"),
                b -> turn(1), right - 20, top + 11, 20, 20, FieldGuide.Tone.SECONDARY));
        next.setTooltip(Tooltip.create(Component.translatable("mclink.saved.next_hint")));
        // Three actions share the footer with Back. The two short ones give way on a narrow page.
        int small = Math.min(59, (contentWidth - 96 - UPDATE_WIDTH - 3 * ACTION_GAP) / 2);
        int actions = UPDATE_WIDTH + 2 * small + 2 * ACTION_GAP;
        update = addRenderableWidget(new GuideButton(Component.translatable("mclink.update_code"),
                b -> updateSelected(), right - actions, footer, UPDATE_WIDTH, 20, FieldGuide.Tone.SECONDARY));
        rename = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.rename"),
                b -> renameSelected(), right - 2 * small - ACTION_GAP, footer, small, 20, FieldGuide.Tone.SECONDARY));
        forget = addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.forget"),
                b -> forgetSelected(), right - small, footer, small, 20, FieldGuide.Tone.DANGER));
        addRenderableWidget(FieldGuide.button(Component.translatable("mclink.saved.back"), b -> onClose(),
                left, footer, Math.min(110, contentWidth - actions - ACTION_GAP), 20, FieldGuide.Tone.LINK));
        displayPage();
    }

    private SavedWorlds.Entry entry(String id) {
        return entries.stream().filter(e -> e.id().equals(id)).findFirst().orElse(null);
    }

    /** Replaces the status. What it said about the last join, and what that offered, goes with it. */
    private void report(Component message) {
        status = message;
        confirmed = false;
        failed = null;
    }

    private int lastPage() {
        return Math.max(0, entries.size() - 1) / PER_PAGE;
    }

    private List<SavedWorlds.Entry> visibleWorlds() {
        return entries.subList(page * PER_PAGE, Math.min(entries.size(), (page + 1) * PER_PAGE));
    }

    private void displayPage() {
        if (textures != null) textures.close();
        textures = new PostcardTextures(minecraft.getTextureManager());
        if (!joining) McLinkClient.presence().show(visibleWorlds());
        for (int i = 0; i < PER_PAGE; i++) {
            int index = page * PER_PAGE + i;
            cards[i].display(index < entries.size() ? entries.get(index) : null, textures);
        }
        updateActions();
    }

    private boolean turn(int direction) {
        int target = page + direction;
        if (joining || target == page || target < 0 || target > lastPage()) return false;
        page = target;
        selected = null;
        report(Component.empty());
        displayPage();
        return true;
    }

    @Override
    protected boolean onMouseScrolled(double mouseX, double mouseY, double scrollY) {
        return scrollY != 0 && turn(scrollY > 0 ? -1 : 1);
    }

    @Override
    protected boolean onKeyPressed(int keyCode, int scanCode, int modifiers) {
        return switch (keyCode) {
            case McKeys.PAGE_UP -> turn(-1);
            case McKeys.PAGE_DOWN -> turn(1);
            case McKeys.HOME -> turn(-page);
            case McKeys.END -> turn(lastPage() - page);
            default -> false;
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
        if (entry != selected) report(Component.empty());
        selected = entry;
        updateActions();
    }

    /** The message below the cards: progress, or why the last action failed. */
    public Component status() {
        return status;
    }

    /**
     * Whether Update Code is the action to take next: the selected world could not be joined,
     * for a reason that a new code from its host may put right.
     */
    public boolean offersUpdate() {
        return selected != null && !joining && failed != null && fixable && selected.id().equals(failed.id());
    }

    @Override
    public void tick() {
        refresh.active = McCompat.isVisible(refresh) && !joining && McCompat.nowMillis() >= refreshAfter;
    }

    @Override
    public void removed() {
        McLinkClient.presence().stop();
        if (textures != null) textures.close();
        super.removed();
    }

    @Override
    public void onClose() {
        McLinkClient.presence().stop();
        McLinkClient.state().stop();
        openScreen(parent);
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
    protected void drawBackground(McCanvas graphics, int mouseX, int mouseY, float delta) {
        FieldGuide.panel(graphics, left - PADDING, top - PADDING, contentWidth + 2 * PADDING,
                footer + 20 - top + 2 * PADDING);
        Component count = Component.translatable("mclink.saved.count", entries.size());
        int right = left + contentWidth;
        int countWidth = Math.min(font.width(count), contentWidth - 72);
        int headingRight = Math.min(refresh.getX(), right - countWidth);
        FieldGuide.heading(graphics, font, FieldGuide.brand(), title, left, top, headingRight - left - 4);
        FieldGuide.text(graphics, font, count, right - countWidth, top, countWidth, FieldGuide.MUTED);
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
            graphics.drawString(font, line, left, y, joining || confirmed ? FieldGuide.GREEN : FieldGuide.RED, false);
            y += 10;
        }
    }

    private void drawEmpty(McCanvas graphics, int middle) {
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
        McLinkClient.presence().stop();
        // The world is joined with the code it is given here. It is selected as the list has it.
        selected = entry(entry.id());
        joining = true;
        report(Component.translatable("mclink.saved.joining", entry.name()));
        updateActions();
        McLinkClient.state().join(minecraft, this, entry.invite()).whenComplete((ignored, error) -> minecraft.execute(() -> {
            joining = false;
            report(error == null ? Component.empty() : describe(error, entry.name()));
            if (error != null) {
                failed = entry;
                fixable = UpdateCode.mayHelp(error);
            }
            updateActions();
        }));
    }

    private void renameSelected() {
        if (selected != null && !joining) {
            report(Component.empty());
            openScreen(SavedWorldNameScreen.rename(this, selected));
        }
    }

    /**
     * Opens the screen that takes a new code for the selected world. After a join that a new
     * code may put right, saving it joins the world at once; otherwise it is only saved. A
     * failure stays on this screen meanwhile, for a player who comes back without a new code.
     */
    private void updateSelected() {
        if (selected == null || joining) return;
        // Joined with the entry that was stored, not with what the list holds for it a moment
        // later, which another running game may have changed.
        openScreen(offersUpdate() ? UpdateCodeScreen.andJoin(this, selected, this::join)
                : new UpdateCodeScreen(this, selected, this::updated));
    }

    /** Called once this screen is open again and has read the list, so the world is still the selected one. */
    private void updated(SavedWorlds.Entry entry) {
        report(Component.translatable("mclink.update_code.updated", entry.name()));
        confirmed = true;
        updateActions();
    }

    private void forgetSelected() {
        if (selected == null || joining) return;
        SavedWorlds.Entry entry = selected;
        openScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                try {
                    // By ID: the code it had may be another world's by now.
                    worlds.forgetById(entry.id());
                    report(Component.empty());
                } catch (IOException e) {
                    report(describe(e));
                }
            }
            openScreen(this);
        }, Component.translatable("mclink.saved.forget.title", entry.name()),
                Component.translatable("mclink.saved.forget.message"),
                Component.translatable("mclink.saved.forget"), CommonComponents.GUI_CANCEL));
    }

    private void updateActions() {
        McCompat.setVisible(refresh, !entries.isEmpty());
        refresh.active = McCompat.isVisible(refresh) && !joining && McCompat.nowMillis() >= refreshAfter;
        McCompat.setVisible(previous, lastPage() > 0);
        McCompat.setVisible(next, lastPage() > 0);
        previous.active = page > 0 && !joining;
        next.active = page < lastPage() && !joining;
        McCompat.setVisible(update, selected != null);
        McCompat.setVisible(rename, selected != null);
        McCompat.setVisible(forget, selected != null);
        update.active = rename.active = forget.active = selected != null && !joining;
        update.setTone(offersUpdate() ? FieldGuide.Tone.PRIMARY : FieldGuide.Tone.SECONDARY);
        update.setTooltip(selected == null ? null
                : Tooltip.create(Component.translatable("mclink.update_code.tooltip", selected.name())));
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
                case DUPLICATE_INVITE -> Component.translatable("mclink.saved.duplicate_invite");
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
