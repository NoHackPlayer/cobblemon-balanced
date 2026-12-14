package com.nohackplayer.cobblemonbalanced;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;

/**
 * Registers Cobblemon base prices on the client as well so item tooltips match server EXPLICIT_CENTS.
 */
public class CobblemonBalancedClientMod implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            CobblemonBalancedMod.tuneSpawnConfig();
            CobblemonBalancedMod.registerRealEconomyPrices();
        });
    }
}
