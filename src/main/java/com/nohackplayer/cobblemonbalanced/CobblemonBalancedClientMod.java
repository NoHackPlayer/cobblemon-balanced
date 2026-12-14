package com.nohackplayer.cobblemonbalanced;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.CameraType;

import java.lang.reflect.Method;

/**
 * Client initializer for Cobblemon Balanced:
 * 1. Applies spawn config & real-economy base prices on client start.
 * 2. Automatically switches to Third-Person Back camera during Cobblemon battles so players
 *    can see the full arena & both Pokémon cleanly, then restores their previous camera when battle ends.
 */
public class CobblemonBalancedClientMod implements ClientModInitializer {

    private static boolean battleReflectInit = false;
    private static Object cobblemonClientInstance;
    private static Method mGetBattle;

    private static boolean wasInBattle = false;
    private static CameraType savedCameraType = null;

    @Override
    public void onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            CobblemonBalancedMod.tuneSpawnConfig();
            CobblemonBalancedMod.registerRealEconomyPrices();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client == null || client.player == null || client.options == null) {
                wasInBattle = false;
                savedCameraType = null;
                return;
            }
            boolean inBattle = isInCobblemonBattle();
            if (inBattle && !wasInBattle) {
                wasInBattle = true;
                CameraType current = client.options.getCameraType();
                if (current == CameraType.FIRST_PERSON) {
                    savedCameraType = current;
                    client.options.setCameraType(CameraType.THIRD_PERSON_BACK);
                } else {
                    savedCameraType = null;
                }
            } else if (!inBattle && wasInBattle) {
                wasInBattle = false;
                if (savedCameraType != null) {
                    client.options.setCameraType(savedCameraType);
                    savedCameraType = null;
                }
            }
        });
    }

    private static boolean isInCobblemonBattle() {
        if (!battleReflectInit) {
            battleReflectInit = true;
            try {
                Class<?> clientCls = Class.forName("com.cobblemon.mod.common.client.CobblemonClient");
                cobblemonClientInstance = clientCls.getField("INSTANCE").get(null);
                mGetBattle = clientCls.getMethod("getBattle");
            } catch (Throwable ignored) {
                cobblemonClientInstance = null;
                mGetBattle = null;
            }
        }
        if (cobblemonClientInstance == null || mGetBattle == null) {
            return false;
        }
        try {
            return mGetBattle.invoke(cobblemonClientInstance) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
