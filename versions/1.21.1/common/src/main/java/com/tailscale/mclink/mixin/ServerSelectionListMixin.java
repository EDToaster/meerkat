package com.tailscale.mclink.mixin;

import com.tailscale.mclink.MultiplayerWorlds;
import com.tailscale.mclink.WorldRow;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/** Keep vanilla's online servers, LAN divider and discovered servers intact. */
@Mixin(ServerSelectionList.class)
public abstract class ServerSelectionListMixin extends ObjectSelectionList<ServerSelectionList.Entry>
        implements MultiplayerWorlds.ListAccess {
    @Shadow @Final private ServerSelectionList.Entry lanHeader;
    @Unique private List<WorldRow> mclink$rows = List.of();
    @Unique private WorldRow mclink$selection;

    protected ServerSelectionListMixin(Minecraft client) {
        super(client, 0, 0, 0, 0);
    }

    @Inject(method = "refreshEntries", at = @At("HEAD"))
    private void mclink$remember(CallbackInfo ci) {
        mclink$selection = getSelected() instanceof WorldRow row ? row : null;
    }

    @Inject(method = "refreshEntries", at = @At("TAIL"))
    private void mclink$restore(CallbackInfo ci) {
        if (!mclink$rows.isEmpty()) mclink$display(mclink$rows);
        mclink$selection = null;
    }

    @Override
    public void mclink$display(List<WorldRow> rows) {
        if (rows.isEmpty() && mclink$rows.isEmpty()) return;
        mclink$rows = rows;
        var entries = new ArrayList<>(children());
        MultiplayerWorlds.insert(entries, lanHeader, rows);
        ServerSelectionList.Entry selected = mclink$selection != null ? mclink$selection : getSelected();
        if (selected instanceof WorldRow previous) {
            selected = rows.stream().filter(previous::sameRow).findFirst().orElse(null);
        }
        replaceEntries(entries);
        setScrollAmount(getScrollAmount());
        setSelected(selected);
    }

    @Override
    public boolean mclink$visible(int index) {
        return getRowBottom(index) > getY() && getRowTop(index) < getY() + getHeight();
    }
}
