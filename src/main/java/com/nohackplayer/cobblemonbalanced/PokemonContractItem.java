package com.nohackplayer.cobblemonbalanced;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * Sealed Pokémon Contract item.
 * Can be traded on real-economy's Market / Auction House, sold via Quick Sell,
 * or right-clicked to claim the stored Pokémon into the player's party (or PC if full).
 */
public class PokemonContractItem extends Item {
    public PokemonContractItem(Properties properties) {
        super(properties);
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (player instanceof ServerPlayer sp) {
            if (PokemonTradeHelper.unsealContract(sp, stack)) {
                return InteractionResult.CONSUME;
            }
        }
        return InteractionResult.FAIL;
    }
}
