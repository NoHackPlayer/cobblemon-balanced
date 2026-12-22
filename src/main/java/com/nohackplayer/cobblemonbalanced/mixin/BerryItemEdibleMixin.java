package com.nohackplayer.cobblemonbalanced.mixin;

import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Makes all Cobblemon tree berries edible by players with balanced nutrition
 * (2 hunger, 0.25 saturation modifier — slightly better than vanilla sweet berries).
 */
@Pseudo
@Mixin(targets = "com.cobblemon.mod.common.item.berry.BerryItem", remap = false)
public abstract class BerryItemEdibleMixin {
    @Unique
    private static final FoodProperties NOHACK_BERRY_FOOD = new FoodProperties.Builder()
            .nutrition(2)
            .saturationModifier(0.25f)
            .build();

    @ModifyVariable(method = "<init>", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private static Item.Properties nohack$makeBerryEdible(Item.Properties properties) {
        return properties.food(NOHACK_BERRY_FOOD);
    }
}
