package com.tailscale.mclink;

import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;

import java.text.DateFormat;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.function.Consumer;

/** The picture and caption select a world. Join and the options menu have their own focus stops. */
final class WorldPostcard extends Button {
    final Button join;
    final Button options;
    private final Font font;
    private SavedWorlds.Entry world;
    private ResourceLocation snapshot;
    private PresenceBadge badge;
    private Component date;
    private Component lastJoined = Component.empty();
    private boolean selected;
    private long lastClick;

    WorldPostcard(Font font, int x, int y, int width,
                  Consumer<SavedWorlds.Entry> select, Consumer<SavedWorlds.Entry> connect) {
        super(x, y, width, 0, Component.empty(), b -> select.accept(((WorldPostcard) b).world), DEFAULT_NARRATION);
        this.font = font;
        join = new GuideButton(Component.translatable("mclink.saved.join"), b -> connect.accept(world),
                x + 5, y, width - 31, 20, FieldGuide.Tone.PRIMARY) {
            @Override
            protected MutableComponent createNarrationMessage() {
                return Component.translatable("mclink.saved.join_named", fullName());
            }
        };
        options = new GuideButton(Component.translatable("mclink.saved.more"), b -> select.accept(selected ? null : world),
                x + width - 24, y, 20, 20, FieldGuide.Tone.LINK) {
            @Override
            protected MutableComponent createNarrationMessage() {
                return Component.translatable("mclink.saved.options", fullName());
            }
        };
        setTooltipDelay(Duration.ofMillis(500));
    }

    private Component fullName() {
        return world == null ? Component.empty() : Component.literal(world.name());
    }

    void display(SavedWorlds.Entry entry, PostcardTextures textures) {
        world = entry;
        snapshot = entry == null ? null : textures.load(entry);
        lastClick = 0;
        visible = join.visible = options.visible = entry != null;
        if (entry == null) {
            badge = null;
            setMessage(Component.empty());
            lastJoined = Component.empty();
            setTooltip(null);
            options.setTooltip(null);
            return;
        }
        int room = width - 8;
        Component label = fullName().copy().withStyle(ChatFormatting.BOLD);
        if (font.width(label) > room) label = fullName();
        if (font.width(label) > room) {
            String prefix = font.plainSubstrByWidth(entry.name(), room - font.width(CommonComponents.ELLIPSIS));
            label = Component.literal(prefix).append(CommonComponents.ELLIPSIS);
        }
        setMessage(label);
        if (entry.lastJoined() > 0) {
            Date when = new Date(entry.lastJoined());
            date = shortDate(when);
            lastJoined = Component.translatable("mclink.saved.last_joined",
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(when));
        } else {
            date = lastJoined = Component.translatable("mclink.saved.never_joined");
        }
        badge = new PresenceBadge(WorldPresence.idFor(entry), CommonComponents.joinLines(fullName(), lastJoined));
        badge.update(this);
        options.setTooltip(Tooltip.create(Component.translatable("mclink.saved.options", fullName())));
    }

    private static Component shortDate(Date when) {
        LocalDate day = when.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate today = LocalDate.now();
        if (day.equals(today)) {
            return Component.translatable("mclink.saved.today", DateFormat.getTimeInstance(DateFormat.SHORT).format(when));
        }
        if (day.equals(today.minusDays(1))) {
            return Component.translatable("mclink.saved.yesterday");
        }
        return Component.literal(DateFormat.getDateInstance(DateFormat.SHORT).format(when));
    }

    void layout(int bottom, SavedWorlds.Entry selection, boolean joining) {
        selected = world != null && world == selection;
        active = join.active = options.active = visible && !joining;
        setHeight(bottom - getY() - 27);
        join.setY(bottom - 25);
        options.setY(join.getY());
    }

    @Override
    protected MutableComponent createNarrationMessage() {
        Component name = selected ? Component.translatable("mclink.saved.selected", fullName())
                : Component.translatable("mclink.saved.select", fullName());
        return CommonComponents.joinForNarration(name, lastJoined, badge == null ? Component.empty() : badge.label());
    }

    @Override
    public void onClick(double mouseX, double mouseY) {
        long now = Util.getMillis();
        if (selected && now - lastClick < 250) {
            join.onPress();
        } else {
            super.onClick(mouseX, mouseY);
        }
        lastClick = now;
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        int x = getX();
        int y = getY();
        int bottom = join.getBottom() + 5;
        graphics.fill(x, y + 2, getRight(), bottom + 2, FieldGuide.INSET);
        graphics.fill(x, y, getRight(), bottom, FieldGuide.CARD);
        graphics.renderOutline(x, y, width, bottom - y, selected || isHoveredOrFocused() ? FieldGuide.GREEN : FieldGuide.LINE);
        if (selected) {
            graphics.renderOutline(x + 1, y + 1, width - 2, bottom - y - 2, FieldGuide.GREEN);
        }
        drawArt(graphics, x + 4, y + 4, width - 8, getHeight() - 32);
        badge.update(this);
        if (getHeight() >= 51) badge.draw(graphics, font, getRight() - 7, y + 7, width - 14);
        FieldGuide.text(graphics, font, getMessage(), x + 4, getBottom() - 22, width - 8, FieldGuide.INK);
        FieldGuide.text(graphics, font, date, x + 4, getBottom() - 10, width - 8, FieldGuide.MUTED);
    }

    private void drawArt(GuiGraphics graphics, int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (snapshot == null) {
            FieldGuide.art(graphics, world.name(), x, y, w, h);
            return;
        }
        WorldSnapshots.Crop crop = WorldSnapshots.crop(WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT, w, h);
        graphics.blit(snapshot, x, y, w, h, crop.x(), crop.y(), crop.width(), crop.height(),
                WorldSnapshots.WIDTH, WorldSnapshots.HEIGHT);
        graphics.renderOutline(x, y, w, h, FieldGuide.LINE);
    }
}
