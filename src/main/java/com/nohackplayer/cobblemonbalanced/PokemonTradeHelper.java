package com.nohackplayer.cobblemonbalanced;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Handles Cobblemon Pokémon rarity valuation, direct system selling (/poke sell),
 * and packing/unsealing Pokémon into tradable/auctionable PokemonContractItem stacks (/poke pack).
 */
public final class PokemonTradeHelper {
    private static final String TAG_POKEMON = "CobblemonPokemon";
    private static final String TAG_EXT_VALUE = "ExternalValueCentsStr";
    private static final String TAG_SPECIES_NAME = "CobblemonName";
    private static final String TAG_RARITY = "CobblemonRarity";
    private static final DecimalFormat FMT = new DecimalFormat("0.##");

    private static boolean initialized = false;
    private static boolean available = false;

    private static Object cobblemonInstance;
    private static Method mGetStorage;
    private static Method mGetParty;
    private static Method mPartyGet;
    private static Method mPartyRemove;
    private static Method mPartyAdd;

    private static Class<?> pokemonClass;
    private static Constructor<?> cPokemon;
    private static Method mRecall;
    private static Method mSaveToNBT;
    private static Method mLoadFromNBT;
    private static Method mGetDisplayName;
    private static Method mGetLevel;
    private static Method mGetShiny;
    private static Method mIsLegendary;
    private static Method mIsMythical;
    private static Method mIsUltraBeast;
    private static Method mGetSpecies;
    private static Method mGetIvs;
    private static Method mSpeciesGetBaseStats;
    private static Method mSpeciesGetLabels;

    private PokemonTradeHelper() {}

    public static synchronized boolean ensureInit() {
        if (initialized) return available;
        initialized = true;
        try {
            Class<?> cobblemonCls = Class.forName("com.cobblemon.mod.common.Cobblemon");
            Field fInst = cobblemonCls.getField("INSTANCE");
            cobblemonInstance = fInst.get(null);
            mGetStorage = cobblemonCls.getMethod("getStorage");

            Class<?> storageMgrCls = Class.forName("com.cobblemon.mod.common.api.storage.PokemonStoreManager");
            mGetParty = storageMgrCls.getMethod("getParty", ServerPlayer.class);

            Class<?> partyCls = Class.forName("com.cobblemon.mod.common.api.storage.party.PlayerPartyStore");
            pokemonClass = Class.forName("com.cobblemon.mod.common.pokemon.Pokemon");
            mPartyGet = partyCls.getMethod("get", int.class);
            mPartyRemove = partyCls.getMethod("remove", pokemonClass);
            mPartyAdd = partyCls.getMethod("add", pokemonClass);

            cPokemon = pokemonClass.getConstructor();
            mRecall = pokemonClass.getMethod("recall");
            mSaveToNBT = pokemonClass.getMethod("saveToNBT", RegistryAccess.class, CompoundTag.class);
            mLoadFromNBT = pokemonClass.getMethod("loadFromNBT", RegistryAccess.class, CompoundTag.class);
            mGetDisplayName = pokemonClass.getMethod("getDisplayName", boolean.class);
            mGetLevel = pokemonClass.getMethod("getLevel");
            mGetShiny = pokemonClass.getMethod("getShiny");
            mIsLegendary = pokemonClass.getMethod("isLegendary");
            mIsMythical = pokemonClass.getMethod("isMythical");
            mIsUltraBeast = pokemonClass.getMethod("isUltraBeast");
            mGetSpecies = pokemonClass.getMethod("getSpecies");
            mGetIvs = pokemonClass.getMethod("getIvs");

            Class<?> speciesCls = Class.forName("com.cobblemon.mod.common.pokemon.Species");
            mSpeciesGetBaseStats = speciesCls.getMethod("getBaseStats");
            mSpeciesGetLabels = speciesCls.getMethod("getLabels");

            available = true;
        } catch (Throwable ignored) {
            available = false;
        }
        return available;
    }

    public record Valuation(
            String displayName,
            String rarityLabel,
            ChatFormatting rarityColor,
            int level,
            boolean shiny,
            int bst,
            int ivTotal,
            int ivPct,
            long priceCents,
            String caughtBallName,
            String natureName,
            String abilityName,
            int hp,
            int atk,
            int def,
            int spa,
            int spd,
            int spe,
            String ivBreakdown,
            String buffSummary
    ) {}

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("poke")
                .executes(ctx -> sendHelp(ctx.getSource()))
                .then(Commands.literal("help").executes(ctx -> sendHelp(ctx.getSource())))
                .then(Commands.literal("price")
                        .then(Commands.argument("slot", IntegerArgumentType.integer(1, 6))
                                .executes(ctx -> cmdPrice(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot")))))
                .then(Commands.literal("pack")
                        .then(Commands.argument("slot", IntegerArgumentType.integer(1, 6))
                                .executes(ctx -> cmdPack(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot")))))
                .then(Commands.literal("sell")
                        .then(Commands.argument("slot", IntegerArgumentType.integer(1, 6))
                                .executes(ctx -> cmdSell(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot"), false))
                                .then(Commands.literal("confirm")
                                        .executes(ctx -> cmdSell(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot"), true)))))
                .then(Commands.literal("join").executes(ctx -> {
                    if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                        return PokemonTournamentManager.join(sp);
                    }
                    ctx.getSource().sendFailure(Component.literal("此指令僅限玩家使用。"));
                    return 0;
                }))
                .then(Commands.literal("leave").executes(ctx -> {
                    if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                        return PokemonTournamentManager.leave(sp);
                    }
                    return 0;
                }))
                .then(Commands.literal("rank").executes(ctx -> {
                    if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                        return PokemonTournamentManager.sendStatus(sp);
                    }
                    return 0;
                }))
                .then(Commands.literal("buff").executes(ctx -> {
                    if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                        CobblemonBalancedMod.sendActiveBuffsSummary(sp);
                        return 1;
                    }
                    return 0;
                }))
                .then(Commands.literal("tournament")
                        .executes(ctx -> {
                            if (ctx.getSource().getEntity() instanceof ServerPlayer sp) {
                                return PokemonTournamentManager.sendStatus(sp);
                            }
                            return 0;
                        })
                        .then(Commands.literal("start").executes(ctx -> {
                            if (!isAdmin(ctx.getSource())) {
                                ctx.getSource().sendFailure(Component.literal("§c此指令僅限管理員使用。"));
                                return 0;
                            }
                            if (PokemonTournamentManager.forceStart(ctx.getSource().getServer())) {
                                return 1;
                            }
                            ctx.getSource().sendFailure(Component.literal("§c目前已有對戰大賽進行中，或 Cobblemon 尚未就緒。"));
                            return 0;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            if (!isAdmin(ctx.getSource())) {
                                ctx.getSource().sendFailure(Component.literal("§c此指令僅限管理員使用。"));
                                return 0;
                            }
                            if (PokemonTournamentManager.forceStop(ctx.getSource().getServer())) {
                                return 1;
                            }
                            ctx.getSource().sendFailure(Component.literal("§c目前沒有進行中的對戰大賽。"));
                            return 0;
                        }))));
    }

    private static boolean isAdmin(CommandSourceStack src) {
        if (src.getEntity() == null) return true; // server console
        if (src.getEntity() instanceof ServerPlayer sp) {
            String name = sp.getName().getString();
            for (String op : src.getServer().getPlayerList().getOps().getUserList()) {
                if (name.equalsIgnoreCase(op)) return true;
            }
        }
        return false;
    }

    private static int sendHelp(CommandSourceStack src) {
        src.sendSuccess(() -> Component.literal("§6§l[寶可夢交易與對戰大賽指令]")
                .append(Component.literal("\n§e/poke price <1-6> §7- 查看隊伍第 1~6 格寶可夢的稀有度與系統回收價"))
                .append(Component.literal("\n§e/poke pack <1-6>  §7- 封裝成「轉讓契約」（可上架市集、拍賣行、快速出售或右鍵領回）"))
                .append(Component.literal("\n§e/poke sell <1-6>  §7- 直接出售給系統換金幣（需 confirm 確認）"))
                .append(Component.literal("\n§a/poke join §7/ §e/poke leave §7- 報名或退出定時隨機對戰大賽"))
                .append(Component.literal("\n§b/poke rank §7- 查看對戰大賽剩餘時間與即時勝場排行"))
                .append(Component.literal("\n§d/poke buff §7- 查看目前跟隨寶可夢提供的 Buff 與全屬性對照表")), false);
        return 1;
    }

    private static Object getParty(ServerPlayer sp) throws Exception {
        Object storage = mGetStorage.invoke(cobblemonInstance);
        return mGetParty.invoke(storage, sp);
    }

    private static int countParty(Object party) throws Exception {
        int count = 0;
        for (int i = 0; i < 6; i++) {
            if (mPartyGet.invoke(party, i) != null) count++;
        }
        return count;
    }

    /**
     * Returns the set of Pokémon UUIDs currently occupying the 3 Main Party slots (indices 0, 1, 2).
     * Slots 3, 4, 5 are Reserve slots and cannot follow the player outside of battle.
     */
    public static Set<UUID> getMainSlotPokemonUuids(ServerPlayer sp) {
        Set<UUID> mainIds = new java.util.HashSet<>();
        if (!ensureInit() || sp == null) return mainIds;
        try {
            Object party = getParty(sp);
            if (party == null) return mainIds;
            for (int i = 0; i < 3; i++) {
                Object poke = mPartyGet.invoke(party, i);
                if (poke != null) {
                    Object uuidObj = poke.getClass().getMethod("getUuid").invoke(poke);
                    if (uuidObj instanceof UUID u) {
                        mainIds.add(u);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return mainIds;
    }

    private static Valuation evaluate(Object pokemon) throws Exception {
        Component nameComp = (Component) mGetDisplayName.invoke(pokemon, false);
        String displayName = nameComp != null ? nameComp.getString() : "Pokémon";
        int level = (int) mGetLevel.invoke(pokemon);
        boolean shiny = Boolean.TRUE.equals(mGetShiny.invoke(pokemon));
        boolean legendary = Boolean.TRUE.equals(mIsLegendary.invoke(pokemon));
        boolean mythical = Boolean.TRUE.equals(mIsMythical.invoke(pokemon));
        boolean ultraBeast = Boolean.TRUE.equals(mIsUltraBeast.invoke(pokemon));

        Object species = mGetSpecies.invoke(pokemon);
        int bst = 0;
        if (species != null) {
            Object rawStats = mSpeciesGetBaseStats.invoke(species);
            if (rawStats instanceof Map<?, ?> map) {
                for (Object v : map.values()) {
                    if (v instanceof Number n) bst += n.intValue();
                }
            }
        }

        boolean paradox = false;
        boolean pseudo = false;
        boolean starter = false;
        boolean fossil = false;
        if (species != null) {
            Object rawLabels = mSpeciesGetLabels.invoke(species);
            if (rawLabels instanceof Collection<?> labels) {
                for (Object obj : labels) {
                    String s = String.valueOf(obj).toLowerCase(Locale.ROOT);
                    if (s.contains("paradox")) paradox = true;
                    if (s.contains("pseudo")) pseudo = true;
                    if (s.contains("starter")) starter = true;
                    if (s.contains("fossil")) fossil = true;
                }
            }
        }

        int ivTotal = readIvTotal(pokemon);
        int ivPct = Math.min(100, Math.max(0, Math.round(ivTotal * 100.0F / 186.0F)));

        String rarityLabel;
        ChatFormatting rarityColor;
        long baseCents;
        if (mythical) {
            rarityLabel = "幻之寶可夢";
            rarityColor = ChatFormatting.LIGHT_PURPLE;
            baseCents = 800_000L; // 8,000 Coins
        } else if (legendary) {
            rarityLabel = "傳說神獸";
            rarityColor = ChatFormatting.GOLD;
            baseCents = 800_000L; // 8,000 Coins
        } else if (ultraBeast || paradox) {
            rarityLabel = ultraBeast ? "究極異獸" : "悖謬種";
            rarityColor = ChatFormatting.RED;
            baseCents = 400_000L; // 4,000 Coins
        } else if (pseudo || bst >= 580) {
            rarityLabel = "準神級";
            rarityColor = ChatFormatting.AQUA;
            baseCents = 120_000L; // 1,200 Coins
        } else if (starter || fossil || bst >= 510) {
            rarityLabel = "稀有種";
            rarityColor = ChatFormatting.GREEN;
            baseCents = 45_000L; // 450 Coins
        } else if (bst >= 420) {
            rarityLabel = "進階種";
            rarityColor = ChatFormatting.YELLOW;
            baseCents = 15_000L; // 150 Coins
        } else {
            rarityLabel = "普通種";
            rarityColor = ChatFormatting.WHITE;
            baseCents = 4_000L; // 40 Coins
        }

        double levelMult = 1.0 + (Math.min(100, Math.max(1, level)) / 100.0) * 0.60;
        double ivMult = ivPct >= 90 ? 1.80 : (ivPct >= 75 ? 1.35 : (ivPct >= 60 ? 1.15 : 1.0));
        double shinyMult = shiny ? 3.0 : 1.0;

        long priceCents = Math.round(baseCents * levelMult * ivMult * shinyMult);
        if (shiny && priceCents < 150_000L) {
            priceCents = 150_000L; // Shiny floor: 1,500 Coins
        }
        // Round cleanly to whole coins
        priceCents = Math.max(100L, (priceCents / 100L) * 100L);

        int hp = invokeIntSafe(pokemon, "getMaxHealth", 0);
        int atk = invokeIntSafe(pokemon, "getAttack", 0);
        int def = invokeIntSafe(pokemon, "getDefence", 0);
        int spa = invokeIntSafe(pokemon, "getSpecialAttack", 0);
        int spd = invokeIntSafe(pokemon, "getSpecialDefence", 0);
        int spe = invokeIntSafe(pokemon, "getSpeed", 0);
        String ivBreakdown = readIvBreakdown(pokemon);
        String caughtBallName = readCaughtBallName(pokemon);
        String natureName = readNatureName(pokemon);
        String abilityName = readAbilityName(pokemon);
        int tier = (legendary || mythical || ultraBeast || level >= 80) ? 2 : (level >= 40 ? 1 : 0);
        String buffSummary = readBuffSummary(pokemon, tier);

        return new Valuation(
                displayName, rarityLabel, rarityColor, level, shiny, bst, ivTotal, ivPct, priceCents,
                caughtBallName, natureName, abilityName, hp, atk, def, spa, spd, spe, ivBreakdown, buffSummary
        );
    }

    private static String readBuffSummary(Object pokemon, int tier) {
        try {
            Object typesObj = pokemon.getClass().getMethod("getTypes").invoke(pokemon);
            if (typesObj instanceof Iterable<?> it) {
                List<String> parts = new ArrayList<>();
                for (Object t : it) {
                    if (t == null) continue;
                    String tn = String.valueOf(t.getClass().getMethod("getName").invoke(t)).toLowerCase(Locale.ROOT);
                    String desc = CobblemonBalancedMod.describeTypeBuff(tn, tier);
                    if (!parts.contains(desc)) parts.add(desc);
                }
                if (!parts.isEmpty()) return String.join(" / ", parts);
            }
        } catch (Throwable ignored) {}
        return "依屬性提供隨行加成";
    }

    private static int invokeIntSafe(Object target, String methodName, int fallback) {
        try {
            Method m = target.getClass().getMethod(methodName);
            Object res = m.invoke(target);
            if (res instanceof Number n) return n.intValue();
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static String readCaughtBallName(Object pokemon) {
        try {
            Object ball = pokemon.getClass().getMethod("getCaughtBall").invoke(pokemon);
            if (ball != null) {
                try {
                    Object itemObj = ball.getClass().getMethod("item").invoke(ball);
                    if (itemObj instanceof net.minecraft.world.item.Item itm) {
                        return itm.getName(itm.getDefaultInstance()).getString();
                    }
                } catch (Throwable ignored) {}
                try {
                    Object nameObj = ball.getClass().getMethod("getName").invoke(ball);
                    if (nameObj != null) {
                        net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(nameObj.toString());
                        if (id != null) {
                            net.minecraft.world.item.Item itm = net.minecraft.core.registries.BuiltInRegistries.ITEM
                                    .getOptional(id).orElse(net.minecraft.world.item.Items.AIR);
                            if (itm != net.minecraft.world.item.Items.AIR) {
                                return itm.getName(itm.getDefaultInstance()).getString();
                            }
                            return id.getPath().replace('_', ' ');
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return "精靈球";
    }

    private static String readNatureName(Object pokemon) {
        try {
            Object nature = pokemon.getClass().getMethod("getNature").invoke(pokemon);
            if (nature != null) {
                try {
                    Object disp = nature.getClass().getMethod("getDisplayName").invoke(nature);
                    if (disp instanceof String key && !key.isBlank()) {
                        return Component.translatable(key).getString();
                    }
                } catch (Throwable ignored) {}
                Object nm = nature.getClass().getMethod("getName").invoke(nature);
                if (nm != null) {
                    String s = nm.toString();
                    int idx = s.indexOf(':');
                    return idx >= 0 ? s.substring(idx + 1) : s;
                }
            }
        } catch (Throwable ignored) {}
        return "未知";
    }

    private static String readAbilityName(Object pokemon) {
        try {
            Object ability = pokemon.getClass().getMethod("getAbility").invoke(pokemon);
            if (ability != null) {
                try {
                    Object disp = ability.getClass().getMethod("getDisplayName").invoke(ability);
                    if (disp instanceof String key && !key.isBlank()) {
                        return Component.translatable(key).getString();
                    }
                } catch (Throwable ignored) {}
                Object nm = ability.getClass().getMethod("getName").invoke(ability);
                if (nm != null) return nm.toString();
            }
        } catch (Throwable ignored) {}
        return "未知";
    }

    private static String readIvBreakdown(Object pokemon) {
        int[] vals = new int[]{-1, -1, -1, -1, -1, -1}; // HP, Atk, Def, SpA, SpD, Spe
        try {
            Object ivs = mGetIvs.invoke(pokemon);
            if (ivs instanceof Iterable<?> it) {
                for (Object entry : it) {
                    if (entry instanceof Map.Entry<?, ?> me && me.getKey() != null && me.getValue() instanceof Number n) {
                        String k = me.getKey().toString().toLowerCase(Locale.ROOT);
                        int v = Math.min(31, Math.max(0, n.intValue()));
                        if (k.contains("hp") || k.contains("health")) vals[0] = v;
                        else if (k.contains("special_attack") || k.contains("spa")) vals[3] = v;
                        else if (k.contains("special_defence") || k.contains("special_defense") || k.contains("spd")) vals[4] = v;
                        else if (k.contains("attack") || k.contains("atk")) vals[1] = v;
                        else if (k.contains("defence") || k.contains("defense") || k.contains("def")) vals[2] = v;
                        else if (k.contains("speed") || k.contains("spe")) vals[5] = v;
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (vals[0] < 0) return "";
        return vals[0] + "/" + Math.max(0, vals[1]) + "/" + Math.max(0, vals[2])
                + "/" + Math.max(0, vals[3]) + "/" + Math.max(0, vals[4]) + "/" + Math.max(0, vals[5]);
    }

    private static int readIvTotal(Object pokemon) {
        try {
            Object ivs = mGetIvs.invoke(pokemon);
            if (ivs == null) return 93;
            int total = 0;
            int count = 0;
            if (ivs instanceof Iterable<?> it) {
                for (Object entry : it) {
                    if (entry instanceof Map.Entry<?, ?> me && me.getValue() instanceof Number n) {
                        total += Math.min(31, Math.max(0, n.intValue()));
                        count++;
                    }
                }
            }
            if (count > 0) return total;
        } catch (Throwable ignored) {}
        return 93;
    }

    private static int cmdPrice(CommandSourceStack src, int slot1Based) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("此指令僅限玩家使用。"));
            return 0;
        }
        if (!ensureInit()) {
            src.sendFailure(Component.literal("Cobblemon 尚未載入。"));
            return 0;
        }
        try {
            Object party = getParty(sp);
            Object pokemon = mPartyGet.invoke(party, slot1Based - 1);
            if (pokemon == null) {
                src.sendFailure(Component.literal("隊伍第 " + slot1Based + " 格沒有寶可夢。"));
                return 0;
            }
            Valuation v = evaluate(pokemon);
            String shinyTag = v.shiny() ? " §d★異色" : "";
            sp.sendSystemMessage(Component.literal("§6[寶可夢估價] ")
                    .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                    .append(Component.literal(" §eLv." + v.level() + shinyTag))
                    .append(Component.literal("\n§7分級：").append(Component.literal(v.rarityLabel()).withStyle(v.rarityColor())))
                    .append(Component.literal(" §7| 種族值 BST：" + v.bst() + " | 個體值 IV：" + v.ivTotal() + "/186 (" + v.ivPct() + "%)"))
                    .append(Component.literal("\n§a系統回收價：§6§l" + formatCoins(v.priceCents()) + " 金幣"))
                    .append(Component.literal("\n§7可使用 §e/poke pack " + slot1Based + " §7封裝上架市集／拍賣，或 §e/poke sell " + slot1Based + " confirm §7直接出售。")));
            return 1;
        } catch (Throwable t) {
            src.sendFailure(Component.literal("讀取寶可夢資料失敗：" + t.getMessage()));
            return 0;
        }
    }

    private static int cmdPack(CommandSourceStack src, int slot1Based) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("此指令僅限玩家使用。"));
            return 0;
        }
        if (!ensureInit()) {
            src.sendFailure(Component.literal("Cobblemon 尚未載入。"));
            return 0;
        }
        if (sp.getInventory().getFreeSlot() < 0) {
            src.sendFailure(Component.literal("§c背包空間不足，請至少清出 1 格空位再封裝寶可夢！"));
            return 0;
        }
        try {
            Object party = getParty(sp);
            Object pokemon = mPartyGet.invoke(party, slot1Based - 1);
            if (pokemon == null) {
                src.sendFailure(Component.literal("隊伍第 " + slot1Based + " 格沒有寶可夢。"));
                return 0;
            }

            Valuation v = evaluate(pokemon);
            mRecall.invoke(pokemon);

            CompoundTag pokeNbt = (CompoundTag) mSaveToNBT.invoke(pokemon, sp.level().registryAccess(), new CompoundTag());
            if (pokeNbt == null || pokeNbt.isEmpty()) {
                src.sendFailure(Component.literal("§c序列化寶可夢失敗，未移除你的寶可夢。"));
                return 0;
            }

            boolean removed = Boolean.TRUE.equals(mPartyRemove.invoke(party, pokemon));
            if (!removed) {
                src.sendFailure(Component.literal("§c無法從隊伍移除該寶可夢（可能正在對戰中）。"));
                return 0;
            }

            ItemStack contract = buildContractStack(pokeNbt, v);
            if (!sp.getInventory().add(contract)) {
                sp.level().addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(sp.level(), sp.getX(), sp.getY(), sp.getZ(), contract));
            }

            sp.level().playSound(null, sp.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.8F, 1.25F);
            sp.sendSystemMessage(Component.literal("§a已將 ")
                    .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                    .append(Component.literal(" §eLv." + v.level() + (v.shiny() ? " §d★異色" : "")))
                    .append(Component.literal(" §a封裝為「寶可夢轉讓契約」（估價 §6" + formatCoins(v.priceCents()) + " 金幣§a）！"))
                    .append(Component.literal("\n§7你現在可以將契約上架到 §b電腦市集／拍賣行§7、直接§e快速出售§7，或§f右鍵使用§7領回隊伍。")));
            return 1;
        } catch (Throwable t) {
            src.sendFailure(Component.literal("封裝寶可夢失敗：" + t.getMessage()));
            return 0;
        }
    }

    private static int cmdSell(CommandSourceStack src, int slot1Based, boolean confirmed) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("此指令僅限玩家使用。"));
            return 0;
        }
        if (!ensureInit()) {
            src.sendFailure(Component.literal("Cobblemon 尚未載入。"));
            return 0;
        }
        try {
            Object party = getParty(sp);
            Object pokemon = mPartyGet.invoke(party, slot1Based - 1);
            if (pokemon == null) {
                src.sendFailure(Component.literal("隊伍第 " + slot1Based + " 格沒有寶可夢。"));
                return 0;
            }
            Valuation v = evaluate(pokemon);
            String shinyTag = v.shiny() ? " §d★異色" : "";
            if (!confirmed) {
                sp.sendSystemMessage(Component.literal("§e即將出售隊伍第 " + slot1Based + " 格：")
                        .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                        .append(Component.literal(" §eLv." + v.level() + shinyTag + " §7(" + v.rarityLabel() + ", IV " + v.ivPct() + "%)"))
                        .append(Component.literal("\n§a可獲得：§6§l" + formatCoins(v.priceCents()) + " 金幣"))
                        .append(Component.literal("\n§c確定出售請輸入：§f/poke sell " + slot1Based + " confirm")));
                return 1;
            }

            mRecall.invoke(pokemon);
            boolean removed = Boolean.TRUE.equals(mPartyRemove.invoke(party, pokemon));
            if (!removed) {
                src.sendFailure(Component.literal("§c無法出售該寶可夢（可能正在對戰中）。"));
                return 0;
            }

            long newBalance = depositRealEconomy(sp.getUUID(), v.priceCents());
            sp.level().playSound(null, sp.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.9F, 1.3F);
            String balText = newBalance >= 0L ? "（目前餘額：" + formatCoins(newBalance) + " 金幣）" : "";
            sp.sendSystemMessage(Component.literal("§a已售出 ")
                    .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                    .append(Component.literal(" §eLv." + v.level() + shinyTag))
                    .append(Component.literal("§a，獲得 §6§l" + formatCoins(v.priceCents()) + " 金幣 §7" + balText)));
            return 1;
        } catch (Throwable t) {
            src.sendFailure(Component.literal("出售寶可夢失敗：" + t.getMessage()));
            return 0;
        }
    }

    public static boolean packEntityToInventory(ServerPlayer sp, Object pokemon) {
        if (!ensureInit() || sp == null || pokemon == null) return false;
        if (sp.getInventory().getFreeSlot() < 0) {
            sp.sendSystemMessage(Component.literal("§c背包空間不足，請至少清出 1 格空位再收入精靈球！"));
            return false;
        }
        try {
            Object party = getParty(sp);
            Valuation v = evaluate(pokemon);
            mRecall.invoke(pokemon);

            CompoundTag pokeNbt = (CompoundTag) mSaveToNBT.invoke(pokemon, sp.level().registryAccess(), new CompoundTag());
            if (pokeNbt == null || pokeNbt.isEmpty()) {
                sp.sendSystemMessage(Component.literal("§c封裝寶可夢失敗，未移除你的寶可夢。"));
                return false;
            }
            boolean removed = Boolean.TRUE.equals(mPartyRemove.invoke(party, pokemon));
            if (!removed) {
                sp.sendSystemMessage(Component.literal("§c無法將該寶可夢收進背包（可能正在對戰中）。"));
                return false;
            }
            ItemStack ball = buildContractStack(pokeNbt, v);
            if (!sp.getInventory().add(ball)) {
                sp.level().addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(sp.level(), sp.getX(), sp.getY(), sp.getZ(), ball));
            }
            sp.level().playSound(null, sp.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.8F, 1.3F);
            sp.sendSystemMessage(Component.literal("§a已將 ")
                    .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                    .append(Component.literal(" §eLv." + v.level() + (v.shiny() ? " §d★異色" : "")))
                    .append(Component.literal(" §a收進背包的「封印精靈球」！§7（右鍵直接放回隊伍並召喚出來）")));
            return true;
        } catch (Throwable t) {
            sp.sendSystemMessage(Component.literal("§c收進背包失敗：" + t.getMessage()));
            return false;
        }
    }

    private static ItemStack buildContractStack(CompoundTag pokeNbt, Valuation v) {
        ItemStack stack = new ItemStack(CobblemonBalancedMod.POKEMON_CONTRACT);

        CompoundTag root = new CompoundTag();
        root.put(TAG_POKEMON, pokeNbt);
        root.putString(TAG_EXT_VALUE, String.valueOf(v.priceCents()));
        root.putString(TAG_SPECIES_NAME, v.displayName());
        root.putString(TAG_RARITY, v.rarityLabel());
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));

        Component title = Component.literal("[精靈球] ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                .append(Component.literal(v.displayName()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                .append(Component.literal(" Lv." + v.level()).withStyle(ChatFormatting.YELLOW))
                .append(v.shiny() ? Component.literal(" ★異色").withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD) : Component.empty());
        stack.set(DataComponents.CUSTOM_NAME, title);

        List<Component> lore = new ArrayList<>();
        lore.add(Component.literal("稀有度：").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(v.rarityLabel()).withStyle(v.rarityColor(), ChatFormatting.BOLD))
                .append(Component.literal("  |  球種：").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(v.caughtBallName()).withStyle(ChatFormatting.YELLOW)));
        lore.add(Component.literal("性格：").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(v.natureName()).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("  |  特性：").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(v.abilityName()).withStyle(ChatFormatting.WHITE)));
        if (v.hp() > 0) {
            lore.add(Component.literal("數值：HP " + v.hp() + " / 攻 " + v.atk() + " / 防 " + v.def()
                    + " / 特攻 " + v.spa() + " / 特防 " + v.spd() + " / 速 " + v.spe())
                    .withStyle(ChatFormatting.GREEN));
        }
        String ivLine = "個體值 IV：" + v.ivTotal() + "/186 (" + v.ivPct() + "%)";
        if (!v.ivBreakdown().isEmpty()) {
            ivLine += " [" + v.ivBreakdown() + "]";
        }
        lore.add(Component.literal(ivLine).withStyle(ChatFormatting.AQUA));
        lore.add(Component.literal("種族值 BST：" + v.bst()).withStyle(ChatFormatting.DARK_AQUA));
        if (v.buffSummary() != null && !v.buffSummary().isEmpty()) {
            lore.add(Component.literal("隨行 Buff：").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(v.buffSummary()).withStyle(ChatFormatting.LIGHT_PURPLE)));
        }
        if (v.shiny()) {
            lore.add(Component.literal("★ 異色閃光寶可夢（3x 稀有加成）").withStyle(ChatFormatting.LIGHT_PURPLE));
        }
        lore.add(Component.literal("系統回收估價：" + formatCoins(v.priceCents()) + " 金幣").withStyle(ChatFormatting.GOLD));
        lore.add(Component.literal("右鍵使用：領回隊伍並直接召喚出來（滿編存 PC）").withStyle(ChatFormatting.GREEN));
        lore.add(Component.literal("潛行+右鍵跟隨寶可夢可再收回背包｜支援市集與拍賣").withStyle(ChatFormatting.DARK_GRAY));
        stack.set(DataComponents.LORE, new ItemLore(lore));

        return stack;
    }

    public static boolean unsealContract(ServerPlayer sp, ItemStack stack) {
        if (!ensureInit()) {
            sp.sendSystemMessage(Component.literal("§cCobblemon 尚未載入，無法召喚。"));
            return false;
        }
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) {
            sp.sendSystemMessage(Component.literal("§c這是一顆空的封印精靈球，裡面沒有寶可夢。"));
            return false;
        }
        CompoundTag root = cd.copyTag();
        Optional<CompoundTag> pokeOpt = root.getCompound(TAG_POKEMON);
        if (pokeOpt.isEmpty() || pokeOpt.get().isEmpty()) {
            sp.sendSystemMessage(Component.literal("§c精靈球資料不完整，無法召喚。"));
            return false;
        }
        try {
            Object pokemon = cPokemon.newInstance();
            mLoadFromNBT.invoke(pokemon, sp.level().registryAccess(), pokeOpt.get().copy());

            Object party = getParty(sp);
            boolean partyHadSpace = countParty(party) < 6;
            boolean added = Boolean.TRUE.equals(mPartyAdd.invoke(party, pokemon));
            if (!added) {
                sp.sendSystemMessage(Component.literal("§c你的隊伍與 PC 都滿了，無法領取寶可夢！"));
                return false;
            }

            boolean summoned = false;
            if (partyHadSpace && sp.level() instanceof net.minecraft.server.level.ServerLevel sl) {
                summoned = trySendOut(pokemon, sl, sp);
            }

            Component pokeName = (Component) mGetDisplayName.invoke(pokemon, false);
            int level = (int) mGetLevel.invoke(pokemon);
            boolean shiny = Boolean.TRUE.equals(mGetShiny.invoke(pokemon));
            stack.shrink(1);

            sp.level().playSound(null, sp.blockPosition(), SoundEvents.PLAYER_LEVELUP, SoundSource.PLAYERS, 0.7F, 1.3F);
            String statusMsg = summoned
                    ? " §a已召喚到你面前！（潛行+右鍵可收回背包，或按 R 鍵切換）"
                    : (partyHadSpace ? " §a已加入隊伍！（按 R 鍵即可放出）" : " §e隊伍已滿，已自動存入 PC！");
            sp.sendSystemMessage(Component.literal("§a成功放出 ")
                    .append(pokeName != null ? pokeName.copy().withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD) : Component.literal("寶可夢"))
                    .append(Component.literal(" §eLv." + level + (shiny ? " §d★異色" : "") + statusMsg)));
            return true;
        } catch (Throwable t) {
            sp.sendSystemMessage(Component.literal("§c放出寶可夢失敗：" + t.getMessage()));
            return false;
        }
    }

    private static boolean trySendOut(Object pokemon, net.minecraft.server.level.ServerLevel sl, ServerPlayer sp) {
        try {
            net.minecraft.world.phys.Vec3 pos = sp.position().add(sp.getLookAngle().multiply(1.5, 0.0, 1.5)).add(0.0, 0.2, 0.0);
            for (Method m : pokemon.getClass().getMethods()) {
                if (!"sendOut".equals(m.getName())) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length == 2
                        && params[0].isAssignableFrom(net.minecraft.server.level.ServerLevel.class)
                        && params[1].isAssignableFrom(net.minecraft.world.phys.Vec3.class)) {
                    Object res = m.invoke(pokemon, sl, pos);
                    return res != null;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static long depositRealEconomy(UUID playerId, long cents) {
        try {
            Class<?> eco = Class.forName("com.example.randomoredrop.ModEconomy");
            Method addCents = eco.getMethod("addCents", UUID.class, long.class);
            Object res = addCents.invoke(null, playerId, cents);
            if (res instanceof Number n) return n.longValue();
        } catch (Throwable ignored) {}
        return -1L;
    }

    public static String formatCoins(long cents) {
        return FMT.format(cents / 100.0);
    }
}
