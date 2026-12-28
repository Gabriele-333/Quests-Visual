package net.gabriele333.gabrielequests.mixin;

import net.gabriele333.gabrielequests.client.DisplayNameTags;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Full-bright light for whatever a display draws. The mannequin and entity displays pass
 * {@link LightTexture#FULL_BRIGHT} to the dispatcher, but a renderer can also ask the dispatcher
 * for an entity's light itself - the Twilight Forest's Naga segments take their parent's - and
 * that reads the world at the display entity's position: the world origin, which is often
 * underground, so those pieces came out black next to a lit head. Only inside a display draw
 * (see {@link DisplayNameTags#drawing()}); the world's own entities are never affected.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherMixin {

    @Inject(method = "getPackedLightCoords", at = @At("HEAD"), cancellable = true)
    private <E extends Entity> void gabrielequests$fullBrightInDisplays(E entity, float partialTicks,
                                                                        CallbackInfoReturnable<Integer> cir) {
        if (DisplayNameTags.drawing()) {
            cir.setReturnValue(LightTexture.FULL_BRIGHT);
        }
    }
}
