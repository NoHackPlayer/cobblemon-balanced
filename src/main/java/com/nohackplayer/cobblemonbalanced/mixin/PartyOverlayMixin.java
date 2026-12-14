package com.nohackplayer.cobblemonbalanced.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * Limits Cobblemon's left-side PartyOverlay HUD to only render the 3 Main Party slots (slots 1-3).
 * Slots 4-6 act as Reserve slots accessible in the party summary screen (M) and battles.
 */
@Mixin(targets = "com.cobblemon.mod.common.client.gui.PartyOverlay", remap = false)
public class PartyOverlayMixin {
    @ModifyExpressionValue(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/cobblemon/mod/common/client/storage/ClientParty;getSlots()Ljava/util/List;"
            ),
            require = 0
    )
    private List<?> cobblemonBalanced$limitHudToMainThree(List<?> original) {
        if (original != null && original.size() > 3) {
            return original.subList(0, 3);
        }
        return original;
    }
}
