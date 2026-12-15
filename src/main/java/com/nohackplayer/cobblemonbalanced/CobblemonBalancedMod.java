package com.nohackplayer.cobblemonbalanced;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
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
 * 6. Sealed Pokémon Contracts (/poke pack|sell|price) for rarity-priced selling, Market & Auction trading.
 */
public class CobblemonBalancedMod implements ModInitializer {
    public static final String MOD_ID = "cobblemon_balanced";

    public static Item POKEMON_CONTRACT;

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
        ResourceKey<Item> contractKey = ResourceKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath(MOD_ID, "pokemon_contract"));
        POKEMON_CONTRACT = Registry.register(
                BuiltInRegistries.ITEM,
                contractKey,
                new PokemonContractItem(new Item.Properties().setId(contractKey).stacksTo(1))
        );

        initCobblemonReflection();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                PokemonTradeHelper.registerCommands(dispatcher));

        net.fabricmc.fabric.api.event.player.UseEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (!cobblemonLoaded || hand != net.minecraft.world.InteractionHand.MAIN_HAND || !player.isShiftKeyDown()) {
                return net.minecraft.world.InteractionResult.PASS;
            }
            if (!pokemonEntityClass.isInstance(entity)) {
                return net.minecraft.world.InteractionResult.PASS;
            }
            if (world.isClientSide()) {
                return net.minecraft.world.InteractionResult.SUCCESS;
            }
            if (player instanceof ServerPlayer sp) {
                try {
                    Object owner = mGetOwnerUUID.invoke(entity);
                    if (sp.getUUID().equals(owner)) {
                        Object pokemon = mGetPokemon.invoke(entity);
                        if (pokemon != null && PokemonTradeHelper.packEntityToInventory(sp, pokemon)) {
                            return net.minecraft.world.InteractionResult.SUCCESS;
                        }
                    }
                } catch (Throwable ignored) {}
            }
            return net.minecraft.world.InteractionResult.PASS;
        });

        net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents.MODIFY_OUTPUT_ALL.register((tab, output) -> {
            // Keep creative tabs & JEI clean: hide trimmed Poké Balls, campfire pots, and tumblestones
            try {
                java.util.function.Predicate<net.minecraft.world.item.ItemStack> shouldHide = st -> {
                    if (st == null || st.isEmpty()) return false;
                    Identifier k = BuiltInRegistries.ITEM.getKey(st.getItem());
                    if (k == null || !"cobblemon".equals(k.getNamespace())) return false;
                    return isTrimmedCreativeItem(k.getPath());
                };
                output.getDisplayStacks().removeIf(shouldHide);
                output.getSearchTabStacks().removeIf(shouldHide);
            } catch (Throwable ignored) {}
        });

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            tuneSpawnConfig();
            registerRealEconomyPrices();
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            tuneSpawnConfig();
            registerRealEconomyPrices();
            PokemonTournamentManager.init(server);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> PokemonTournamentManager.onServerStopping());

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

    public static void tuneSpawnConfig() {
        // 1. Apply directly to live Cobblemon.config in memory so it takes effect immediately on BOTH server & client!
        try {
            Class<?> cobblemonCls = Class.forName("com.cobblemon.mod.common.Cobblemon");
            Object inst = cobblemonCls.getField("INSTANCE").get(null);
            Object cfg = cobblemonCls.getMethod("getConfig").invoke(inst);
            if (cfg != null) {
                Class<?> c = cfg.getClass();
                c.getMethod("setPokemonPerChunk", float.class).invoke(cfg, 0.08f);
                c.getMethod("setPokeSnackPokemonPerChunk", float.class).invoke(cfg, 0.20f);
                c.getMethod("setTicksBetweenSpawnAttempts", float.class).invoke(cfg, 400.0f);
                c.getMethod("setMaximumSpawnsPerPass", int.class).invoke(cfg, 2);
                c.getMethod("setMinimumDistanceBetweenEntities", double.class).invoke(cfg, 12.0);
                c.getMethod("setDespawnerNearDistance", float.class).invoke(cfg, 48.0f);
                c.getMethod("setDespawnerFarDistance", float.class).invoke(cfg, 128.0f);
                c.getMethod("setDespawnerMinAgeTicks", int.class).invoke(cfg, 6000);
                c.getMethod("setDespawnerMaxAgeTicks", int.class).invoke(cfg, 24000);
            }
        } catch (Throwable ignored) {}

        // 2. Also persist into config/cobblemon/main.json once for v4
        try {
            Path configDir = FabricLoader.getInstance().getConfigDir().resolve("cobblemon");
            Path marker = configDir.resolve(".cobblemon_balanced_v4");
            Path mainJson = configDir.resolve("main.json");
            if (Files.exists(marker) || !Files.exists(mainJson)) {
                return;
            }
            String content = Files.readString(mainJson, StandardCharsets.UTF_8);
            String updated = content
                    .replaceAll("\"pokemonPerChunk\"\\s*:\\s*[0-9.]+", "\"pokemonPerChunk\": 0.08")
                    .replaceAll("\"pokeSnackPokemonPerChunk\"\\s*:\\s*[0-9.]+", "\"pokeSnackPokemonPerChunk\": 0.2")
                    .replaceAll("\"ticksBetweenSpawnAttempts\"\\s*:\\s*[0-9.]+", "\"ticksBetweenSpawnAttempts\": 400.0")
                    .replaceAll("\"maximumSpawnsPerPass\"\\s*:\\s*[0-9]+", "\"maximumSpawnsPerPass\": 2")
                    .replaceAll("\"minimumDistanceBetweenEntities\"\\s*:\\s*[0-9.]+", "\"minimumDistanceBetweenEntities\": 12.0")
                    .replaceAll("\"despawnerNearDistance\"\\s*:\\s*[0-9.]+", "\"despawnerNearDistance\": 48.0")
                    .replaceAll("\"despawnerFarDistance\"\\s*:\\s*[0-9.]+", "\"despawnerFarDistance\": 128.0")
                    .replaceAll("\"despawnerMinAgeTicks\"\\s*:\\s*[0-9]+", "\"despawnerMinAgeTicks\": 6000")
                    .replaceAll("\"despawnerMaxAgeTicks\"\\s*:\\s*[0-9]+", "\"despawnerMaxAgeTicks\": 24000")
                    .replaceAll("\"experienceMultiplier\"\\s*:\\s*[0-9.]+", "\"experienceMultiplier\": 1.5");
            if (!updated.equals(content)) {
                Files.writeString(mainJson, updated, StandardCharsets.UTF_8);
            }
            Files.writeString(marker, "balanced=v4\n", StandardCharsets.UTF_8);
        } catch (Throwable ignored) {}
    }

    public static void registerRealEconomyPrices() {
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

    /**
     * Explicit base prices for non-craftable / raw / wild-drop / rare-loot Cobblemon items.
     * Craftable items (Poké Balls, Healing Machine, PC, Pasture, Fossil Analyzer, Restoration Tank,
     * Pokedex, Poké Rods, Wood Planks/Doors, Relic Coin Pouch/Sack, Potions, etc.) return 0L so
     * real-economy's ModEconomy.recalculateFromRecipes() derives their exact recipe cost (+1% fee)
     * with zero craft-to-sell exploits.
     */
    private static long computeCobblemonPriceCents(String path) {
        // Uncraftable / Special Poké Balls
        if (path.equals("master_ball")) return 1306000L;
        if (path.equals("ancient_origin_ball")) return 250000L;
        if (path.equals("cherish_ball") || path.equals("beast_ball") || path.equals("park_ball")) return 80000L;

        // Rare training & competitive items
        if (path.equals("ability_patch")) return 250000L;
        if (path.equals("ability_capsule")) return 80000L;
        if (path.equals("gold_bottle_cap")) return 180000L;
        if (path.equals("bottle_cap") || path.equals("silver_bottle_cap")) return 40000L;
        if (path.equals("tm") || path.equals("technical_machine") || path.startsWith("tm_") || path.endsWith("_tm")) return 15000L;
        if (path.equals("tr") || path.startsWith("tr_") || path.endsWith("_tr")) return 8000L;
        if (path.equals("pp_max")) return 50000L;
        if (path.equals("pp_up")) return 18000L;
        if (path.equals("rare_candy")) return 35000L;
        if (path.equals("exp_candy_xl")) return 25000L;
        if (path.equals("exp_candy_l")) return 12000L;
        if (path.equals("exp_candy_m")) return 4500L;
        if (path.equals("exp_candy_s")) return 1500L;
        if (path.equals("exp_candy_xs")) return 400L;

        // Mints & Mint ingredients
        if (path.endsWith("_mint")) return 30000L;
        if (path.endsWith("_mint_leaf")) return 4500L;
        if (path.endsWith("_mint_seeds")) return 6000L;

        // Vitamins, Feathers, Mochi
        if (path.equals("hp_up") || path.equals("protein") || path.equals("iron")
                || path.equals("calcium") || path.equals("zinc") || path.equals("carbos")) {
            return 12000L;
        }
        if (path.endsWith("_feather") && !path.equals("fairy_feather")) return 2500L;
        if (path.endsWith("_mochi")) return 8000L;

        // High-tier competitive held items
        if (path.equals("lucky_egg") || path.equals("exp_share") || path.equals("destiny_knot")
                || path.equals("everstone") || path.equals("leftovers") || path.equals("choice_band")
                || path.equals("choice_scarf") || path.equals("choice_specs") || path.equals("life_orb")
                || path.equals("focus_sash") || path.equals("assault_vest") || path.equals("rocky_helmet")
                || path.equals("heavy_duty_boots") || path.equals("eviolite") || path.equals("weakness_policy")
                || path.equals("loaded_dice") || path.equals("booster_energy") || path.equals("covert_cloak")
                || path.equals("clear_amulet") || path.equals("ability_shield") || path.equals("safety_goggles")
                || path.equals("expert_belt") || path.equals("muscle_band") || path.equals("wise_glasses")
                || path.equals("shell_bell") || path.equals("soothe_bell") || path.equals("amulet_coin")
                || path.equals("black_sludge") || path.equals("flame_orb") || path.equals("toxic_orb")
                || path.equals("light_ball") || path.equals("thick_club") || path.equals("focus_band")) {
            return 45000L;
        }

        // Evolution held / use items
        if (path.equals("kings_rock") || path.equals("metal_coat") || path.equals("dragon_scale")
                || path.equals("upgrade") || path.equals("dubious_disc") || path.equals("electirizer")
                || path.equals("magmarizer") || path.equals("protector") || path.equals("reaper_cloth")
                || path.equals("razor_claw") || path.equals("razor_fang") || path.equals("prism_scale")
                || path.equals("deep_sea_tooth") || path.equals("deep_sea_scale") || path.equals("sachet")
                || path.equals("whipped_dream") || path.equals("auspicious_armor") || path.equals("malicious_armor")
                || path.equals("black_augurite") || path.equals("peat_block") || path.equals("linking_cord")
                || path.equals("chipped_pot") || path.equals("cracked_pot") || path.equals("galarica_cuff")
                || path.equals("galarica_wreath") || path.equals("masterpiece_teacup")
                || path.equals("unremarkable_teacup") || path.equals("metal_alloy") || path.endsWith("_sweet")) {
            return 22000L;
        }

        // Type-boosting held items
        if (path.equals("charcoal_stick") || path.equals("mystic_water") || path.equals("magnet")
                || path.equals("miracle_seed") || path.equals("never_melt_ice") || path.equals("black_belt")
                || path.equals("poison_barb") || path.equals("soft_sand") || path.equals("sharp_beak")
                || path.equals("twisted_spoon") || path.equals("silver_powder") || path.equals("hard_stone")
                || path.equals("spell_tag") || path.equals("dragon_fang") || path.equals("black_glasses")
                || path.equals("fairy_feather") || path.equals("silk_scarf")) {
            return 12000L;
        }

        // Evolution stone ores & raw evolution stones
        if (path.endsWith("_stone_ore")) return 12000L;
        if (path.equals("fire_stone") || path.equals("water_stone") || path.equals("thunder_stone")
                || path.equals("leaf_stone") || path.equals("moon_stone") || path.equals("sun_stone")
                || path.equals("shiny_stone") || path.equals("dusk_stone") || path.equals("dawn_stone")
                || path.equals("ice_stone") || path.equals("oval_stone")) {
            return 15000L;
        }

        // Tumblestones & Fossils & Relic Coin
        if (path.equals("tumblestone") || path.equals("sky_tumblestone") || path.equals("black_tumblestone")) {
            return 1200L;
        }
        if (path.contains("fossil") || path.equals("old_amber")) return 18000L;
        if (path.equals("relic_coin")) return 5000L;

        // Top uncraftable medicines
        if (path.equals("max_revive")) return 6000L;
        if (path.equals("revive") || path.equals("max_potion") || path.equals("full_restore")) return 2500L;

        // Raw foraging / farming base materials (logs, apricorns, berries, herbs)
        if (path.endsWith("_log") || path.endsWith("_wood")) return 50L;
        if (path.endsWith("_apricorn")) return 25L;
        if (path.endsWith("_apricorn_seed") || path.endsWith("_apricorn_sprout") || path.endsWith("_sapling")) return 30L;
        if (path.endsWith("_berry")) return 35L;
        if (path.equals("medicinal_leek") || path.equals("big_root") || path.equals("energy_root")
                || path.equals("revival_herb") || path.equals("vivichoke") || path.equals("vivichoke_seeds")
                || path.equals("pep_up_flower") || path.equals("galarica_nuts") || path.equals("galarica_twig")) {
            return 80L;
        }
        if (path.equals("mental_herb") || path.equals("power_herb") || path.equals("white_herb") || path.equals("mirror_herb")) {
            return 8000L;
        }

        // Everything else (craftable Poké Balls, PC, Healing Machine, Pasture, Fossil Analyzer,
        // Restoration Tank, Monitor, Pokedex, Poké Rods, Wood Planks/Doors, Relic Coin Pouch/Sack, etc.)
        // returns 0L so real-economy's recalculateFromRecipes() computes the exact recipe-backed price!
        return 0L;
    }

    private void onServerTick(MinecraftServer server) {
        if (!cobblemonLoaded || server == null) return;
        tickCounter++;
        PokemonTournamentManager.tick(server);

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

        // Split party into Main (slots 1-3, active followers) vs Reserve (slots 4-6, reserve-only outside battle)
        Set<UUID> mainSlotUuids = PokemonTradeHelper.getMainSlotPokemonUuids(player);
        if (!mainSlotUuids.isEmpty()) {
            List<Entity> mainFollowers = new ArrayList<>();
            boolean recalledReserve = false;
            for (Entity e : owned) {
                try {
                    boolean battling = false;
                    try {
                        Object b = e.getClass().getMethod("isBattling").invoke(e);
                        battling = Boolean.TRUE.equals(b);
                    } catch (Throwable ignored) {}
                    Object poke = mGetPokemon.invoke(e);
                    UUID pokeUuid = null;
                    if (poke != null) {
                        Object u = poke.getClass().getMethod("getUuid").invoke(poke);
                        if (u instanceof UUID id) pokeUuid = id;
                    }
                    if (!battling && pokeUuid != null && !mainSlotUuids.contains(pokeUuid)) {
                        mRecallWithAnimation.invoke(e);
                        recalledReserve = true;
                        continue;
                    }
                    mainFollowers.add(e);
                } catch (Throwable ignored) {
                    mainFollowers.add(e);
                }
            }
            if (recalledReserve) {
                long now = sl.getGameTime();
                Long last = LAST_RECALL_WARN_TICK.get(pid);
                if (last == null || now - last > 60L) {
                    LAST_RECALL_WARN_TICK.put(pid, now);
                    player.sendOverlayMessage(Component.literal("§e第 4～6 格為後備席，無法野外跟隨！請按 M 移至前 3 格（主要席）再派出。"));
                }
            }
            owned = mainFollowers;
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
                player.sendOverlayMessage(Component.literal("§e最多同時召喚 " + MAX_FOLLOWING_POKEMON + " 隻主要寶可夢跟隨，多餘的已自動收回！"));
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
            case "electric" -> {
                giveSubtleEffect(player, MobEffects.SPEED, 0);
                rechargeTechRebornGear(player, tier);
            }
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

    /**
     * Cross-mod synergy (Cobblemon Electric-type x Tech Reborn):
     * Following Electric-type Pokémon passively trickle-charge held/worn Tech Reborn electric tools
     * and jetpacks (40–160 EU every 2s scaled by Pokémon level/rarity tier).
     */
    private static void rechargeTechRebornGear(ServerPlayer player, int tier) {
        if (!FabricLoader.getInstance().isModLoaded("reborncore")) return;
        long addEu = 40L * (tier + 1);
        net.minecraft.world.entity.EquipmentSlot[] slots = new net.minecraft.world.entity.EquipmentSlot[]{
                net.minecraft.world.entity.EquipmentSlot.MAINHAND,
                net.minecraft.world.entity.EquipmentSlot.OFFHAND,
                net.minecraft.world.entity.EquipmentSlot.CHEST,
                net.minecraft.world.entity.EquipmentSlot.HEAD,
                net.minecraft.world.entity.EquipmentSlot.LEGS,
                net.minecraft.world.entity.EquipmentSlot.FEET
        };
        for (var slot : slots) {
            net.minecraft.world.item.ItemStack st = player.getItemBySlot(slot);
            if (st == null || st.isEmpty()) continue;
            try {
                Object item = st.getItem();
                Class<?> cls = item.getClass();
                Method mGetCap = cls.getMethod("getEnergyCapacity", net.minecraft.world.item.ItemStack.class);
                Method mGetStored = cls.getMethod("getStoredEnergy", net.minecraft.world.item.ItemStack.class);
                Method mSetStored = cls.getMethod("setStoredEnergy", net.minecraft.world.item.ItemStack.class, long.class);
                long cap = (long) mGetCap.invoke(item, st);
                if (cap <= 0L) continue;
                long stored = (long) mGetStored.invoke(item, st);
                if (stored < cap) {
                    mSetStored.invoke(item, st, Math.min(cap, stored + addEu));
                    return;
                }
            } catch (Throwable ignored) {}
        }
    }

    private static final Set<String> KEEP_CLASSIC_BALLS = Set.of(
            "poke_ball", "great_ball", "ultra_ball",
            "quick_ball", "dusk_ball", "dive_ball",
            "luxury_ball", "master_ball",
            "iron_ball", "light_ball", "smoke_ball"
    );

    public static boolean isTrimmedCreativeItem(String path) {
        if (path == null) return false;
        if (path.endsWith("_ball") && !KEEP_CLASSIC_BALLS.contains(path)) return true;
        if (path.contains("campfire_pot") || path.contains("aprijuice") || path.contains("tumblestone")) return true;
        return false;
    }

    public static String describeTypeBuff(String typeName, int tier) {
        return switch (typeName.toLowerCase(Locale.ROOT)) {
            case "fire" -> "火焰抗性";
            case "water" -> tier >= 2 ? "水下呼吸＋海豚的恩惠" : "水下呼吸";
            case "electric" -> "速度 I＋工業電動裝備微幅回電";
            case "grass" -> tier >= 2 ? "持續緩慢回血 (強化)" : "持續緩慢回血";
            case "ice" -> tier >= 1 ? "免疫結凍＋抗性 I" : "免疫結凍";
            case "rock", "steel" -> "抗性 I";
            case "ground", "bug" -> tier >= 2 ? "急迫 II" : "急迫 I";
            case "fighting" -> tier >= 2 ? "力量 I" : "急迫 I";
            case "flying" -> tier >= 1 ? "高空自動緩降＋跳躍提升 I" : "高空自動緩降";
            case "psychic", "fairy" -> tier >= 1 ? "幸運 I＋夜視" : "幸運 I";
            case "ghost", "dark" -> "夜視";
            case "poison" -> "自動解毒";
            case "dragon" -> tier >= 2 ? "抗性 I＋速度 I" : "抗性 I";
            case "normal" -> tier >= 1 ? "緩慢補充飽食度" : "Lv.40+ 緩慢回飽食度";
            default -> "無特殊加成";
        };
    }

    public static void sendActiveBuffsSummary(ServerPlayer player) {
        if (!cobblemonLoaded || !(player.level() instanceof ServerLevel sl)) {
            player.sendSystemMessage(Component.literal("§cCobblemon 尚未載入。"));
            return;
        }
        UUID pid = player.getUUID();
        Set<UUID> mainSlotUuids = PokemonTradeHelper.getMainSlotPokemonUuids(player);
        AABB searchBox = player.getBoundingBox().inflate(BUFF_RANGE);
        List<String> activeLines = new ArrayList<>();
        int strongCount = 0;

        for (Entity e : sl.getEntities(player, searchBox, ent -> ent.isAlive() && pokemonEntityClass.isInstance(ent))) {
            try {
                if (!pid.equals(mGetOwnerUUID.invoke(e))) continue;
                Object pokemon = mGetPokemon.invoke(e);
                if (pokemon == null) continue;
                Object u = pokemon.getClass().getMethod("getUuid").invoke(pokemon);
                if (!mainSlotUuids.isEmpty() && u instanceof UUID id && !mainSlotUuids.contains(id)) continue;

                Component nameComp = (Component) pokemon.getClass().getMethod("getDisplayName", boolean.class).invoke(pokemon, false);
                String name = nameComp != null ? nameComp.getString() : "寶可夢";
                int level = (int) mGetLevel.invoke(pokemon);
                boolean rare = isRarePokemon(pokemon);
                int tier = (rare || level >= 80) ? 2 : (level >= 40 ? 1 : 0);
                if (tier >= 1) strongCount++;
                String tierTag = tier == 2 ? "§6[滿階]" : (tier == 1 ? "§b[進階]" : "§7[基礎]");

                List<String> buffs = new ArrayList<>();
                Iterable<?> types = (Iterable<?>) mGetTypes.invoke(pokemon);
                if (types != null) {
                    for (Object t : types) {
                        if (t == null) continue;
                        String tn = String.valueOf(mTypeGetName.invoke(t)).toLowerCase(Locale.ROOT);
                        buffs.add(tn + "→" + describeTypeBuff(tn, tier));
                    }
                }
                activeLines.add("§f• §a" + name + " §eLv." + level + " " + tierTag + " §7：§b" + String.join(" / ", buffs));
            } catch (Throwable ignored) {}
        }

        StringBuilder sb = new StringBuilder();
        sb.append("§6§l━━━━━━━━ 寶可夢隨行 Buff 狀態 ━━━━━━━━\n");
        if (activeLines.isEmpty()) {
            sb.append("§7目前身邊 24 格內沒有放出主要席（1～3 格）寶可夢。\n");
        } else {
            sb.append("§a正在生效的跟隨加成（").append(activeLines.size()).append("/3 隻）：\n");
            for (String line : activeLines) {
                sb.append(line).append("\n");
            }
            if (strongCount >= 3) {
                sb.append("§d★ 3 隻進階/神獸同時跟隨額外加成：幸運 I\n");
            }
        }
        sb.append("§e[階級規則] §7Lv.1-39 基礎｜Lv.40-79 進階｜Lv.80+ 或神獸 滿階\n");
        sb.append("§7火:火抗 | 水:水下呼吸/海豚 | 電:速度 | 草:回血 | 冰:防凍/抗性\n");
        sb.append("§7岩鋼:抗性 | 地蟲:急迫 | 格鬥:急迫/力量 | 飛行:緩降/跳躍 | 龍:抗性/速度\n");
        sb.append("§7超能妖精:幸運/夜視 | 幽靈惡:夜視 | 毒:解毒 | 一般:回飽食度");
        player.sendSystemMessage(Component.literal(sb.toString()));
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
