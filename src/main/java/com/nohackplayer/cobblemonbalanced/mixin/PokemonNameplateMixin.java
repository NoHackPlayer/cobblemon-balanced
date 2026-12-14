package com.nohackplayer.cobblemonbalanced.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Replaces Cobblemon's default Pokemon overhead nameplate with a cleaner, higher-floating RPG-style badge:
 * - Floats well above tall/wide Pokemon models and stacks lines upward so text never clips into heads/ears.
 * - Preserves Cobblemon's vanilla Pokédex "???" mechanic via resolveBaseLabel(entity).
 * - Adds subtle status/rarity prefix (Shiny, Legendary/Mythical/UB, Own/Other player, Wild), gender symbol
 *   (only when species is known), and color-tiered compact level badge on a sleek dark translucent pill.
 * - Shows a compact, smaller-scale battle key hint only when the player is within 8 blocks.
 */
@Mixin(targets = "com.cobblemon.mod.common.client.render.pokemon.PokemonRenderer", remap = false)
public class PokemonNameplateMixin {

    @Unique
    private static boolean cb$initDone = false;
    @Unique
    private static boolean cb$initOk = false;

    @Unique
    private static Method cb$mResolveBaseLabel;
    @Unique
    private static Method cb$mAddText;
    @Unique
    private static Method cb$mGetPokemon;
    @Unique
    private static Method cb$mGetOwnerUUID;
    @Unique
    private static Method cb$mLabelLevel;
    @Unique
    private static Method cb$mCanBattle;

    @Unique
    private static Method cb$mGetShiny;
    @Unique
    private static Method cb$mGetGender;
    @Unique
    private static Method cb$mIsLegendary;
    @Unique
    private static Method cb$mIsMythical;
    @Unique
    private static Method cb$mIsUltraBeast;

    @Unique
    private static Object cb$serverSettingsInstance;
    @Unique
    private static Method cb$mDisplayEntityNameLabel;
    @Unique
    private static Method cb$mDisplayEntityLevelLabel;

    @Unique
    private static Object cb$cobblemonClientInstance;
    @Unique
    private static Method cb$mGetClientPlayerData;
    @Unique
    private static Method cb$mGetBattle;
    @Unique
    private static Method cb$mGetShowChallengeLabel;

    @Unique
    private static KeyMapping cb$partySendKey;

    @Unique
    private static void cb$ensureInit(Object renderer, Object entity, Object builder) {
        if (cb$initDone) {
            return;
        }
        cb$initDone = true;
        try {
            Class<?> entityCls = entity.getClass();
            Class<?> builderCls = builder.getClass();

            cb$mResolveBaseLabel = renderer.getClass().getDeclaredMethod("resolveBaseLabel", entityCls);
            cb$mResolveBaseLabel.setAccessible(true);

            cb$mAddText = builderCls.getMethod(
                    "addText",
                    Component.class,
                    PoseStack.class,
                    float.class,
                    float.class,
                    int.class,
                    int.class,
                    int.class,
                    Font.DisplayMode.class
            );

            cb$mGetPokemon = entityCls.getMethod("getPokemon");
            cb$mGetOwnerUUID = entityCls.getMethod("getOwnerUUID");
            cb$mLabelLevel = entityCls.getMethod("labelLevel");
            cb$mCanBattle = entityCls.getMethod("canBattle", Player.class);

            Class<?> pokemonCls = Class.forName("com.cobblemon.mod.common.pokemon.Pokemon");
            cb$mGetShiny = pokemonCls.getMethod("getShiny");
            cb$mGetGender = pokemonCls.getMethod("getGender");
            cb$mIsLegendary = pokemonCls.getMethod("isLegendary");
            cb$mIsMythical = pokemonCls.getMethod("isMythical");
            cb$mIsUltraBeast = pokemonCls.getMethod("isUltraBeast");

            Class<?> serverSettingsCls = Class.forName("com.cobblemon.mod.common.client.settings.ServerSettings");
            cb$serverSettingsInstance = serverSettingsCls.getField("INSTANCE").get(null);
            cb$mDisplayEntityNameLabel = serverSettingsCls.getMethod("getDisplayEntityNameLabel");
            cb$mDisplayEntityLevelLabel = serverSettingsCls.getMethod("getDisplayEntityLevelLabel");

            Class<?> clientCls = Class.forName("com.cobblemon.mod.common.client.CobblemonClient");
            cb$cobblemonClientInstance = clientCls.getField("INSTANCE").get(null);
            cb$mGetClientPlayerData = clientCls.getMethod("getClientPlayerData");
            try {
                cb$mGetBattle = clientCls.getMethod("getBattle");
            } catch (Throwable ignored) {}

            Class<?> playerDataCls = Class.forName("com.cobblemon.mod.common.api.storage.player.client.ClientGeneralPlayerData");
            cb$mGetShowChallengeLabel = playerDataCls.getMethod("getShowChallengeLabel");

            try {
                Class<?> sendBindingCls = Class.forName("com.cobblemon.mod.common.client.keybind.keybinds.PartySendBinding");
                Object binding = sendBindingCls.getField("INSTANCE").get(null);
                if (binding instanceof KeyMapping km) {
                    cb$partySendKey = km;
                }
            } catch (Throwable ignored) {}

            cb$initOk = true;
        } catch (Throwable ignored) {
            cb$initOk = false;
        }
    }

    @Inject(
            method = "renderNameTag(Lcom/cobblemon/mod/common/entity/pokemon/PokemonEntity;Lnet/minecraft/network/chat/Component;Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/cobblemon/mod/common/client/render/ModelGeometry$Builder;IF)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void cobblemonBalanced$renderStyledNameTag(
            @Coerce Entity entity,
            Component text,
            PoseStack matrices,
            @Coerce Object geometryBuilder,
            int light,
            float tickDelta,
            CallbackInfo ci
    ) {
        cb$ensureInit(this, entity, geometryBuilder);
        if (!cb$initOk) {
            return;
        }
        try {
            if (entity.isInvisible()) {
                ci.cancel();
                return;
            }
            // Hide floating 3D nameplates during active Pokemon battles (top battle HUD already shows names/HP)
            if (cb$mGetBattle != null && cb$mGetBattle.invoke(cb$cobblemonClientInstance) != null) {
                ci.cancel();
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            if (player == null) {
                ci.cancel();
                return;
            }

            double distSq = player.distanceToSqr(entity);
            if (distSq > 2304.0) { // Hide beyond 48 blocks to keep scenery clean
                ci.cancel();
                return;
            }

            boolean showName = (boolean) cb$mDisplayEntityNameLabel.invoke(cb$serverSettingsInstance);
            boolean showLevel = (boolean) cb$mDisplayEntityLevelLabel.invoke(cb$serverSettingsInstance);
            int level = (int) cb$mLabelLevel.invoke(entity);
            if (!showName && (!showLevel || level <= 0)) {
                ci.cancel();
                return;
            }

            // Preserve Cobblemon's vanilla Pokédex "???" logic
            MutableComponent baseLabel = (MutableComponent) cb$mResolveBaseLabel.invoke(this, entity);
            String plainName = baseLabel != null ? baseLabel.getString() : "";
            boolean isUnknown = "???".equals(plainName.trim());

            Object pokemon = cb$mGetPokemon.invoke(entity);
            UUID ownerUuid = (UUID) cb$mGetOwnerUUID.invoke(entity);
            boolean isMine = ownerUuid != null && ownerUuid.equals(player.getUUID());
            boolean isOwnedOther = ownerUuid != null && !isMine;

            boolean isShiny = false;
            boolean isRare = false;
            String genderName = "GENDERLESS";
            if (pokemon != null) {
                isShiny = (boolean) cb$mGetShiny.invoke(pokemon);
                isRare = (boolean) cb$mIsLegendary.invoke(pokemon)
                        || (boolean) cb$mIsMythical.invoke(pokemon)
                        || (boolean) cb$mIsUltraBeast.invoke(pokemon);
                Object g = cb$mGetGender.invoke(pokemon);
                if (g != null) {
                    genderName = g.toString();
                }
            }

            // Build sleek RPG nameplate pill
            MutableComponent line1 = Component.literal(" ");

            // Status / rarity icon prefix
            if (isShiny) {
                line1.append(Component.literal("✦ ").setStyle(Style.EMPTY.withColor(0xFFE066).withBold(true)));
            } else if (isRare) {
                line1.append(Component.literal("★ ").setStyle(Style.EMPTY.withColor(0xFFB703).withBold(true)));
            } else if (isMine) {
                line1.append(Component.literal("◆ ").setStyle(Style.EMPTY.withColor(0x4ADE80)));
            } else if (isOwnedOther) {
                line1.append(Component.literal("◇ ").setStyle(Style.EMPTY.withColor(0x60A5FA)));
            }

            // Species name (or "???" when unknown in Pokédex)
            if (showName && baseLabel != null && !plainName.isEmpty()) {
                Style nameStyle;
                if (isUnknown) {
                    nameStyle = Style.EMPTY.withColor(0xC4B5FD).withItalic(true);
                } else if (isShiny) {
                    nameStyle = Style.EMPTY.withColor(0xFEF08A).withBold(true);
                } else if (isRare) {
                    nameStyle = Style.EMPTY.withColor(0xFDE047).withBold(true);
                } else if (isMine) {
                    nameStyle = Style.EMPTY.withColor(0xECFDF5).withBold(true);
                } else {
                    nameStyle = Style.EMPTY.withColor(0xF1F5F9);
                }
                line1.append(Component.literal(plainName).setStyle(nameStyle));

                // Subtle gender symbol (only if species is known so "???" stays mysterious)
                if (!isUnknown) {
                    if ("MALE".equalsIgnoreCase(genderName)) {
                        line1.append(Component.literal(" ♂").setStyle(Style.EMPTY.withColor(0x60A5FA)));
                    } else if ("FEMALE".equalsIgnoreCase(genderName)) {
                        line1.append(Component.literal(" ♀").setStyle(Style.EMPTY.withColor(0xF472B6)));
                    }
                }
            }

            // Compact level badge with level-tier color
            if (showLevel && level > 0) {
                if (showName && !plainName.isEmpty()) {
                    line1.append(Component.literal("  ").setStyle(Style.EMPTY));
                }
                int lvColor = level >= 60 ? 0xF87171
                        : level >= 40 ? 0xFB923C
                        : level >= 20 ? 0xFDE047
                        : 0x86EFAC;
                line1.append(Component.literal("Lv.").setStyle(Style.EMPTY.withColor(0x94A3B8)));
                line1.append(Component.literal(String.valueOf(level)).setStyle(Style.EMPTY.withColor(lvColor).withBold(true)));
            }
            line1.append(Component.literal(" "));

            // Check compact battle prompt (only within 8 blocks so scenery stays clean)
            boolean showChallenge = false;
            if (distSq <= 64.0) {
                Object playerData = cb$mGetClientPlayerData.invoke(cb$cobblemonClientInstance);
                if (playerData != null && (boolean) cb$mGetShowChallengeLabel.invoke(playerData)) {
                    showChallenge = (boolean) cb$mCanBattle.invoke(entity, player);
                }
            }

            // Compute generous height well above the Pokemon's bounding box & model so it NEVER clips in
            double bbHeight = Math.max(entity.getBoundingBox().getYsize(), entity.getBbHeight());
            double extraClearance = bbHeight > 1.5 ? 1.0 : 0.82;
            double yOffset = bbHeight + extraClearance;

            // Smooth distance-aware scale (compact up close, legible from afar)
            double dist = Math.sqrt(distSq);
            float scaleFactor = (float) Mth.clamp(0.52 + (dist / 26.0) * 0.50, 0.52, 1.02);
            float pixelScale = 0.019f * scaleFactor;

            Font font = mc.font;
            int fullBright = 0x00F000F0; // LightCoordsUtil.pack(15, 15)
            int bgMain = isRare || isShiny ? 0xC41A1526 : 0xB80F172A; // Sleek deep slate / royal dark pill

            matrices.pushPose();
            matrices.translate(0.0, yOffset, 0.0);
            matrices.rotate(mc.gameRenderer.mainCamera().rotation());
            // Keep slightly toward camera so tall ears/horns never clip the nameplate
            matrices.translate(0.0, 0.0, 0.05);
            matrices.scale(pixelScale, -pixelScale, pixelScale);

            // Stack upward from anchor so bottom line stays strictly above yOffset
            float mainY = showChallenge ? -11.0f : -2.0f;
            float mainX = -font.width(line1) / 2.0f;

            // Subtle see-through background + crisp foreground
            cb$mAddText.invoke(geometryBuilder, line1, matrices, mainX, mainY, 0x20FFFFFF, bgMain, fullBright, Font.DisplayMode.SEE_THROUGH);
            cb$mAddText.invoke(geometryBuilder, line1, matrices, mainX, mainY, 0xFFFFFFFF, 0, fullBright, Font.DisplayMode.NORMAL);

            if (showChallenge) {
                String keyText = cb$partySendKey != null ? cb$partySendKey.getTranslatedKeyMessage().getString() : "R";
                MutableComponent hint = Component.literal(" [")
                        .setStyle(Style.EMPTY.withColor(0x94A3B8))
                        .append(Component.literal(keyText).setStyle(Style.EMPTY.withColor(0x7DD3FC).withBold(true)))
                        .append(Component.literal("] 對戰 ").setStyle(Style.EMPTY.withColor(0xCBD5E1)));

                matrices.pushPose();
                matrices.translate(0.0, 2.0, 0.0);
                matrices.scale(0.76f, 0.76f, 0.76f);
                float hintX = -font.width(hint) / 2.0f;
                cb$mAddText.invoke(geometryBuilder, hint, matrices, hintX, 0.0f, 0x20FFFFFF, 0x8C0B1120, fullBright, Font.DisplayMode.SEE_THROUGH);
                cb$mAddText.invoke(geometryBuilder, hint, matrices, hintX, 0.0f, 0xFFFFFFFF, 0, fullBright, Font.DisplayMode.NORMAL);
                matrices.popPose();
            }

            matrices.popPose();
            ci.cancel();
        } catch (Throwable ignored) {
            // Fall back to vanilla Cobblemon nameplate if anything unexpected happens
        }
    }
}
