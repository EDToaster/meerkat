package com.tailscale.mclink.compat;

import net.minecraft.resources.ResourceLocation;

/**
 * A texture, font or other resource name. Wraps the name type of this Minecraft version
 * ({@code ResourceLocation} here, {@code Identifier} from 1.21.11) so that shared code never
 * names it.
 */
public final class McTextureId {
    private final ResourceLocation id;

    private McTextureId(ResourceLocation id) {
        this.id = id;
    }

    /** The resource {@code namespace:path}. */
    public static McTextureId of(String namespace, String path) {
        return new McTextureId(ResourceLocation.fromNamespaceAndPath(namespace, path));
    }

    /** Wraps a name the game made. For compat and mixin code only. */
    public static McTextureId wrap(ResourceLocation id) {
        return new McTextureId(id);
    }

    /** The game's own name. For compat and mixin code only. */
    public ResourceLocation unwrap() {
        return id;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof McTextureId that && id.equals(that.id);
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    @Override
    public String toString() {
        return id.toString();
    }
}
