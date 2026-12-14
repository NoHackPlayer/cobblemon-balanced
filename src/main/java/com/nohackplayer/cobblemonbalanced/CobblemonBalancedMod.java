package com.nohackplayer.cobblemonbalanced;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Standalone Cobblemon balance & integration mod for Minecraft 26.3 Fabric.
 *
 * Features:
 * 1. Max 3 summoned Pokémon following a player simultaneously; excess are automatically recalled.
 * 2. Subtle, level/rarity-scaled elemental type buffs granted by summoned Pokémon within 24 blocks.
 * 3. Only Legendary / Mythical / Ultra Beast Pokémon can fly when ridden, capped below aircraft speed.
 * 4. Softly tunes Cobblemon's wild spawn rate once in config/cobblemon/main.json for healthy TPS.
 * 5. Registers balanced Cobblemon item prices into real-economy (ModEconomy.setExternalCents) via reflection.
 */
public class CobblemonBalancedMod implements ModInitializer {
    public static final String MOD_ID = "cobblemon_balanced";

    private static final int MAX_FOLLOWING_POKEMON = 3;
    private static final double BUFF_RANGE = 24.0;
    private static final double LEGENDARY_MAX_FLIGHT_SPEED = 0.55; // ~11 m/s, slower than ImmersiveAircraft

    private static boolean cobblemonLoaded = false;

    private static Class<?> pokemonEntityClass;
    private static Method mGetPokemon;
    private static Method mGetOwnerUUID;
    private static Method mRecallWithAnimation;
    private static Method mIsPokemonFlying;
    private static Method mSetPokemonFlying;
    private static Method mIsFlying;
    private static Method mSetFlying;

    private static Method mGetTypes;
    private static Method mGetLevel;
    private static Method mIsLegendary;
    private static Method mIsMythical;
    private static Method mIsUltraBeast;
    private static Method mTypeGetName;

    private static final Map<UUID, Long> LAST_FLIGHT_WARN_TICK = new HashMap<>();
    private static final Map<UUID, Long> LAST_RECALL_WARN_TICK = new HashMap<>();
    private static int tickCounter = 0;

    @Override
    public void onInitialize() {
        initCobblemonReflection();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            tuneSpawnConfig();
            registerRealEconomyPrices();
        });

        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
    }

    private static void initCobblemonReflection() {
        if (!FabricLoader.getInstance().isModLoaded("cobblemon")) {
            return;
        }
        try {
            pokemonEntityClass = Class.forName("com.cobblemon.mod.common.entity.pokemon.PokemonEntity");
            Class<?> pokemonClass = Class.forName("com.cobblemon.mod.common.pokemon.Pokemon");
            Class<?> typeClass = Class.forName("com.cobblemon.mod.common.api.types.ElementalType");

            mGetPokemon = pokemonEntityClass.getMethod("getPokemon");
            mGetOwnerUUID = pokemonEntityClass.getMethod("getOwnerUUID");
            mRecallWithAnimation = pokemonEntityClass.getMethod("recallWithAnimation");
            mIsPokemonFlying = pokemonEntityClass.getMethod("isPokemonFlying");
            mSetPokemonFlying = pokemonEntityClass.getMethod("setPokemonFlying", boolean.class);
            mIsFlying = pokemonEntityClass.getMethod("isFlying");
            mSetFlying = pokemonEntityClass.getMethod("setFlying", boolean.class);

            mGetTypes = pokemonClass.getMethod("getTypes");
            mGetLevel = pokemonClass.getMethod("getLevel");
            mIsLegendary = pokemonClass.getMethod("isLegendary");
            mIsMythical = pokemonClass.getMethod("isMythical");
            mIsUltraBeast = pokemonClass.getMethod("isUltraBeast");
            mTypeGetName = typeClass.getMethod("getName");

            cobblemonLoaded = true;
            tuneSpawnConfig();
        } catch (Throwable ignored) {
            cobblemonLoaded = false;
        }
    }

    private static void tuneSpawnConfig() {
        try {
            Path configDir = FabricLoader.getInstance().getConfigDir().resolve("cobblemon");
            Path marker = configDir.resolve(".cobblemon_balanced_v1");
            Path mainJson = configDir.resolve("main.json");
            if (Files.exists(marker) || !Files.exists(mainJson)) {
                return;
            }
            String content = Files.readString(mainJson, StandardCharsets.UTF_8);
            String updated = content
                    .replaceAll("\"pokemonPerChunk\"\\s*:\\s*[0-9.]+", "\"pokemonPerChunk\": 0.45")
                    .replaceAll("\"pokeSnackPokemonPerChunk\"\\s*:\\s*[0-9.]+", "\"pokeSnackPokemonPerChunk\": 1.0")
                    .replaceAll("\"ticksBetweenSpawnAttempts\"\\s*:\\s*[0-9.]+", "\"ticksBetweenSpawnAttempts\": 45.0")
                    .replaceAll("\"maximumSpawnsPerPass\"\\s*:\\s*[0-9]+", "\"maximumSpawnsPerPass\": 4")
                    .replaceAll("\"minimumDistanceBetweenEntities\"\\s*:\\s*[0-9.]+", "\"minimumDistanceBetweenEntities\": 14.0")
                    .replaceAll("\"experienceMultiplier\"\\s*:\\s*[0-9.]+", "\"experienceMultiplier\": 1.5");
            if (!updated.equals(content)) {
                Files.writeString(mainJson, updated, StandardCharsets.UTF_8);
            }
            Files.writeString(marker, "balanced=true\n", StandardCharsets.UTF_8);
        } catch (Throwable ignored) {}
    }

    private static void registerRealEconomyPrices() {
        if (!FabricLoader.getInstance().isModLoaded("cobblemon")
                || !FabricLoader.getInstance().isModLoaded("randomoredrop")) {
            return;
        }
        try {
            Class<?> eco = Class.forName("com.example.randomoredrop.ModEconomy");
            Method setExt = eco.getMethod("setExternalCents", Item.class, long.class);
            for (Item item : BuiltInRegistries.ITEM) {
                Identifier key = BuiltInRegistries.ITEM.getKey(item);
                if (key == null || !"cobblemon".equals(key.getNamespace())) continue;
                long cents = computeCobblemonPriceCents(key.getPath());
                if (cents > 0L) {
                    setExt.invoke(null, item, cents);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static long withCraftFee(long baseCents) {
        return Math.round(baseCents * 1.01);
    }

    private static long computeCobblemonPriceCents(String path) {
        // Master / Special Balls
        if (path.equals("master_ball")) return withCraftFee(1306000L);
        if (path.equals("cherish_ball") || path.equals("beast_ball") || path.equals("park_ball")) return 80000L;
        // Tier 3 Balls (Titanium ingot / 4 balls ≈ 121.2 Coins + apricorns)
        if (path.contains("ultra_ball") || path.equals("dusk_ball") || path.equals("quick_ball")
                || path.equals("timer_ball") || path.equals("repeat_ball") || path.equals("luxury_ball")
                || path.equals("dream_ball") || path.equals("ancient_gigaton_ball") || path.equals("ancient_jet_ball")) {
            return withCraftFee(12500L);
        }
        // Tier 2 Balls (Silver ingot / 4 balls ≈ 6.1 Coins + apricorns)
        if (path.contains("great_ball") || path.equals("net_ball") || path.equals("dive_ball")
                || path.equals("nest_ball") || path.equals("heal_ball") || path.equals("fast_ball")
                || path.equals("friend_ball") || path.equals("heavy_ball") || path.equals("level_ball")
                || path.equals("love_ball") || path.equals("lure_ball") || path.equals("moon_ball")
                || path.equals("sport_ball") || path.equals("safari_ball")) {
            return withCraftFee(700L);
        }
        // Tier 1 Balls (Copper/Tin)
        if (path.endsWith("_ball")) return withCraftFee(180L);

        // Rare training & competitive items
        if (path.equals("ability_patch")) return 250000L;
        if (path.equals("ability_capsule")) return 80000L;
        if (path.equals("rare_candy")) return 35000L;
        if (path.equals("exp_candy_xl")) return 25000L;
        if (path.equals("exp_candy_l")) return 12000L;
        if (path.equals("exp_candy_m")) return 4500L;
        if (path.equals("exp_candy_s")) return 1500L;
        if (path.equals("exp_candy_xs")) return 400L;
        if (path.endsWith("_mint")) return 30000L;
        if (path.equals("lucky_egg") || path.equals("exp_share") || path.equals("destiny_knot")
                || path.equals("everstone") || path.equals("leftovers") || path.equals("choice_band")
                || path.equals("choice_scarf") || path.equals("choice_specs") || path.equals("life_orb")
                || path.equals("focus_sash") || path.equals("assault_vest") || path.equals("rocky_helmet")) {
            return 45000L;
        }
        // Evolution stones, ores, fossils, facilities
        if (path.endsWith("_stone_ore")) return 12000L;
        if (path.endsWith("_stone") && !path.contains("cobble") && !path.contains("smooth")) return 15000L;
        if (path.contains("fossil")) return 18000L;
        if (path.equals("healing_machine")) return withCraftFee(58000L);
        if (path.equals("pc")) return withCraftFee(15000L);
        if (path.equals("pasture")) return withCraftFee(18000L);
        if (path.equals("max_revive")) return 6000L;
        if (path.equals("revive") || path.equals("max_potion") || path.equals("full_restore")) return 2500L;
        if (path.contains("potion") || path.contains("elixir") || path.contains("ether")) return 800L;
        if (path.contains("apricorn")) return 25L;
        if (path.contains("berry")) return 35L;
        return 200L;
    }

    private void onServerTick(MinecraftServer server) {
        if (!cobblemonLoaded || server == null) return;
        tickCounter++;

        if (tickCounter % 2 == 0) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                enforceFlightBalance(player);
            }
        }

        if (tickCounter % 20 == 0) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.isSpectator() || !player.isAlive()) continue;
                handleFollowingAndBuffs(player);
            }
        }
    }

    private static void enforceFlightBalance(ServerPlayer player) {
        Entity vehicle = player.getVehicle();
        if (vehicle == null || !pokemonEntityClass.isInstance(vehicle)) {
            return;
        }
        try {
            Object pokemon = mGetPokemon.invoke(vehicle);
            if (pokemon == null) return;
            boolean isRareFlyer = isRarePokemon(pokemon);
            boolean flying = Boolean.TRUE.equals(mIsPokemonFlying.invoke(vehicle))
                    || Boolean.TRUE.equals(mIsFlying.invoke(vehicle));

            if (!isRareFlyer) {
                if (flying || (!vehicle.onGround() && !vehicle.isInWater() && vehicle.getDeltaMovement().y > 0.08)) {
                    mSetPokemonFlying.invoke(vehicle, false);
                    mSetFlying.invoke(vehicle, false);
                    Vec3 vel = vehicle.getDeltaMovement();
                    if (vel.y > 0.0) {
                        vehicle.setDeltaMovement(vel.x * 0.75, -0.18, vel.z * 0.75);
                    }
                    long now = player.level().getGameTime();
                    Long last = LAST_FLIGHT_WARN_TICK.get(player.getUUID());
                    if (last == null || now - last > 80L) {
                        LAST_FLIGHT_WARN_TICK.put(player.getUUID(), now);
                        player.sendOverlayMessage(Component.literal("§e只有神獸等級（傳說／幻之寶可夢）才能飛行騎乘！一般飛行請使用飛行器。"));
                    }
                }
            } else if (flying) {
                Vec3 vel = vehicle.getDeltaMovement();
                double horiz = Math.hypot(vel.x, vel.z);
                if (horiz > LEGENDARY_MAX_FLIGHT_SPEED) {
                    double scale = LEGENDARY_MAX_FLIGHT_SPEED / horiz;
                    vehicle.setDeltaMovement(vel.x * scale, Math.min(vel.y, 0.35), vel.z * scale);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void handleFollowingAndBuffs(ServerPlayer player) {
        if (!(player.level() instanceof ServerLevel sl)) return;
        UUID pid = player.getUUID();

        AABB searchBox = player.getBoundingBox().inflate(64.0);
        List<Entity> owned = new ArrayList<>();
        for (Entity e : sl.getEntities(player, searchBox, ent -> ent.isAlive() && pokemonEntityClass.isInstance(ent))) {
            try {
                Object owner = mGetOwnerUUID.invoke(e);
                if (pid.equals(owner)) {
                    owned.add(e);
                }
            } catch (Throwable ignored) {}
        }
        if (owned.isEmpty()) return;

        // Enforce maximum 3 following Pokémon at once
        if (owned.size() > MAX_FOLLOWING_POKEMON) {
            owned.sort(Comparator.comparingInt(Entity::getId));
            int excess = owned.size() - MAX_FOLLOWING_POKEMON;
            for (int i = 0; i < excess; i++) {
                try {
                    mRecallWithAnimation.invoke(owned.get(i));
                } catch (Throwable ignored) {}
            }
            owned = owned.subList(excess, owned.size());
            long now = sl.getGameTime();
            Long last = LAST_RECALL_WARN_TICK.get(pid);
            if (last == null || now - last > 60L) {
                LAST_RECALL_WARN_TICK.put(pid, now);
                player.sendOverlayMessage(Component.literal("§e最多同時召喚 " + MAX_FOLLOWING_POKEMON + " 隻寶可夢跟隨，多餘的已自動收回！"));
            }
        }

        // Apply subtle type & level/rarity-scaled buffs from up to 3 summoned Pokémon within 24 blocks
        Set<String> appliedTypes = new HashSet<>();
        int strongCount = 0;
        for (Entity e : owned) {
            if (e.distanceToSqr(player) > BUFF_RANGE * BUFF_RANGE) continue;
            try {
                Object pokemon = mGetPokemon.invoke(e);
                if (pokemon == null) continue;
                int level = (int) mGetLevel.invoke(pokemon);
                boolean rare = isRarePokemon(pokemon);
                int tier = (rare || level >= 80) ? 2 : (level >= 40 ? 1 : 0);
                if (tier >= 1) strongCount++;

                Iterable<?> types = (Iterable<?>) mGetTypes.invoke(pokemon);
                if (types == null) continue;
                for (Object t : types) {
                    if (t == null) continue;
                    String typeName = String.valueOf(mTypeGetName.invoke(t)).toLowerCase(Locale.ROOT);
                    if (!appliedTypes.add(typeName)) continue;
                    applyTypeBuff(player, typeName, tier);
                }
            } catch (Throwable ignored) {}
        }

        if (strongCount >= 3) {
            giveSubtleEffect(player, MobEffects.LUCK, 0);
        }
    }

    private static void applyTypeBuff(ServerPlayer player, String typeName, int tier) {
        switch (typeName) {
            case "fire" -> giveSubtleEffect(player, MobEffects.FIRE_RESISTANCE, 0);
            case "water" -> {
                giveSubtleEffect(player, MobEffects.WATER_BREATHING, 0);
                if (tier >= 2 && player.isInWater()) {
                    giveSubtleEffect(player, MobEffects.DOLPHINS_GRACE, 0);
                }
            }
            case "electric" -> giveSubtleEffect(player, MobEffects.SPEED, 0);
            case "grass" -> {
                if (player.getHealth() < player.getMaxHealth() && tickCounter % 60 == 0) {
                    player.heal(tier >= 2 ? 1.0F : 0.5F);
                }
            }
            case "ice" -> {
                player.setTicksFrozen(0);
                if (tier >= 1) giveSubtleEffect(player, MobEffects.RESISTANCE, 0);
            }
            case "rock", "steel" -> giveSubtleEffect(player, MobEffects.RESISTANCE, 0);
            case "ground", "bug" -> giveSubtleEffect(player, MobEffects.HASTE, tier >= 2 ? 1 : 0);
            case "fighting" -> {
                if (tier >= 2) {
                    giveSubtleEffect(player, MobEffects.STRENGTH, 0);
                } else {
                    giveSubtleEffect(player, MobEffects.HASTE, 0);
                }
            }
            case "flying" -> {
                if (player.fallDistance > 3.5F) {
                    giveSubtleEffect(player, MobEffects.SLOW_FALLING, 0);
                } else if (tier >= 1) {
                    giveSubtleEffect(player, MobEffects.JUMP_BOOST, 0);
                }
            }
            case "psychic", "fairy" -> {
                giveSubtleEffect(player, MobEffects.LUCK, 0);
                if (tier >= 1) giveSubtleEffect(player, MobEffects.NIGHT_VISION, 0);
            }
            case "ghost", "dark" -> giveSubtleEffect(player, MobEffects.NIGHT_VISION, 0);
            case "poison" -> {
                if (player.hasEffect(MobEffects.POISON)) {
                    player.removeEffect(MobEffects.POISON);
                }
            }
            case "dragon" -> {
                giveSubtleEffect(player, MobEffects.RESISTANCE, 0);
                if (tier >= 2) giveSubtleEffect(player, MobEffects.SPEED, 0);
            }
            case "normal" -> {
                if (tier >= 1 && player.getFoodData().needsFood() && tickCounter % 100 == 0) {
                    player.getFoodData().eat(1, 0.2F);
                }
            }
            default -> {}
        }
    }

    private static void giveSubtleEffect(ServerPlayer player, Holder<MobEffect> effect, int amplifier) {
        int duration = effect.equals(MobEffects.NIGHT_VISION) ? 260 : 100;
        MobEffectInstance cur = player.getEffect(effect);
        if (cur != null && cur.getAmplifier() > amplifier && cur.getDuration() > 40) {
            return;
        }
        player.addEffect(new MobEffectInstance(effect, duration, amplifier, true, false, true));
    }

    private static boolean isRarePokemon(Object pokemon) {
        try {
            return Boolean.TRUE.equals(mIsLegendary.invoke(pokemon))
                    || Boolean.TRUE.equals(mIsMythical.invoke(pokemon))
                    || Boolean.TRUE.equals(mIsUltraBeast.invoke(pokemon));
        } catch (Throwable ignored) {
            return false;
        }
    }
}
