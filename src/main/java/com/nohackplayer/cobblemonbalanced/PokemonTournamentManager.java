package com.nohackplayer.cobblemonbalanced;

import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Scheduled Cobblemon PvP Random Matchmaking Tournament.
 * - Runs automatically every 2 hours (when >= 2 players are online).
 * - 2-minute signup phase (/poke join), then 8-minute random 1v1 matchmaking phase.
 * - Tracks wins via CobblemonEvents.BATTLE_VICTORY.
 * - Distributes modest coin pool (activeBattlers * 100 Coins) and Poké Ball rewards scaled by participant count.
 */
public final class PokemonTournamentManager {
    private static final int INTERVAL_TICKS = 2 * 60 * 60 * 20;      // Every 2 hours
    private static final int RETRY_TICKS = 15 * 60 * 20;             // Retry in 15 min if < 2 players online
    private static final int SIGNUP_DURATION_TICKS = 2 * 60 * 20;    // 2 minutes signup
    private static final int BATTLE_DURATION_TICKS = 8 * 60 * 20;    // 8 minutes battling
    private static final int MATCH_CHECK_INTERVAL = 10 * 20;         // Pair idle players every 10 seconds
    private static final long COINS_PER_PARTICIPANT_CENTS = 10_000L; // 100 Coins per active battler

    public enum Phase {
        IDLE, SIGNUP, BATTLING
    }

    private static Phase phase = Phase.IDLE;
    private static int ticksUntilNextEvent = INTERVAL_TICKS;
    private static int phaseTicksRemaining = 0;
    private static int matchTimer = 0;

    private static final Set<UUID> participants = new HashSet<>();
    private static final Map<UUID, String> participantNames = new HashMap<>();
    private static final Map<UUID, Integer> wins = new HashMap<>();
    private static final Map<UUID, Integer> matchesPlayed = new HashMap<>();
    private static final Map<UUID, UUID> activeOpponent = new HashMap<>();
    private static final Map<UUID, UUID> lastOpponent = new HashMap<>();
    private static final Map<String, UUID> lastFirstPlayerByPair = new HashMap<>();
    private static final Map<UUID, Long> battleStartTick = new HashMap<>();

    private static MinecraftServer currentServer;
    private static boolean battleApiInit = false;
    private static boolean battleApiReady = false;
    private static Object battleBuilderInstance;
    private static Method mPvp1v1;
    private static Object cobblemonInstance;
    private static Method mGetStorage;
    private static Method mGetParty;

    private PokemonTournamentManager() {}

    public static void init(MinecraftServer server) {
        currentServer = server;
        ensureBattleApi();
    }

    private static synchronized void ensureBattleApi() {
        if (battleApiInit) return;
        battleApiInit = true;
        try {
            Class<?> bbCls = Class.forName("com.cobblemon.mod.common.battles.BattleBuilder");
            battleBuilderInstance = bbCls.getField("INSTANCE").get(null);
            mPvp1v1 = bbCls.getMethod("pvp1v1", ServerPlayer.class, ServerPlayer.class);

            Class<?> cobblemonCls = Class.forName("com.cobblemon.mod.common.Cobblemon");
            cobblemonInstance = cobblemonCls.getField("INSTANCE").get(null);
            mGetStorage = cobblemonCls.getMethod("getStorage");
            Class<?> storageCls = Class.forName("com.cobblemon.mod.common.api.storage.PokemonStoreManager");
            mGetParty = storageCls.getMethod("getParty", ServerPlayer.class);

            // Subscribe to CobblemonEvents.BATTLE_VICTORY via dynamic proxy
            Class<?> eventsCls = Class.forName("com.cobblemon.mod.common.api.events.CobblemonEvents");
            Field fVictory = eventsCls.getField("BATTLE_VICTORY");
            Object observable = fVictory.get(null);

            Class<?> unitCls = Class.forName("kotlin.Unit");
            Object unitInstance = unitCls.getField("INSTANCE").get(null);

            Method subscribeMethod = null;
            Class<?> handlerType = null;
            for (Method m : observable.getClass().getMethods()) {
                if ("subscribe".equals(m.getName()) && m.getParameterCount() == 1) {
                    subscribeMethod = m;
                    handlerType = m.getParameterTypes()[0];
                    break;
                }
            }
            if (subscribeMethod == null) {
                // Fallback: subscribe(Priority, Function1)
                Class<?> priorityCls = Class.forName("com.cobblemon.mod.common.api.Priority");
                Object normalPriority = Enum.valueOf((Class<Enum>) priorityCls, "NORMAL");
                for (Method m : observable.getClass().getMethods()) {
                    if ("subscribe".equals(m.getName()) && m.getParameterCount() == 2
                            && m.getParameterTypes()[0].equals(priorityCls)) {
                        Class<?> fnType = m.getParameterTypes()[1];
                        Object proxy = Proxy.newProxyInstance(
                                fnType.getClassLoader(),
                                new Class<?>[]{fnType},
                                (p, method, args) -> {
                                    if (args != null && args.length == 1) {
                                        onBattleVictory(args[0]);
                                    }
                                    return unitInstance;
                                });
                        m.invoke(observable, normalPriority, proxy);
                        battleApiReady = true;
                        return;
                    }
                }
            } else {
                Object proxy = Proxy.newProxyInstance(
                        handlerType.getClassLoader(),
                        new Class<?>[]{handlerType},
                        (p, method, args) -> {
                            if (args != null && args.length == 1) {
                                onBattleVictory(args[0]);
                            }
                            return unitInstance;
                        });
                subscribeMethod.invoke(observable, proxy);
                battleApiReady = true;
            }
        } catch (Throwable ignored) {
            battleApiReady = false;
        }
    }

    private static final String EVENT_ID = "pokemon_tournament";
    private static final String PROP_ACTIVE = "nohack.active_event";
    private static final String PROP_SINCE = "nohack.active_event_since";
    private static final String PROP_LAST_END = "nohack.last_event_end";
    private static final long STALE_LOCK_MS = 30L * 60L * 1000L;
    private static final long COOLOFF_MS = 15L * 60L * 1000L;
    private static final int DEFER_TICKS = 10 * 60 * 20; // Defer 10 min if another event is active/cooling off

    private static boolean isAnotherEventBlocking() {
        long now = System.currentTimeMillis();
        String cur = System.getProperty(PROP_ACTIVE, "");
        if (!cur.isEmpty() && !EVENT_ID.equals(cur)) {
            long since = parseLongProp(PROP_SINCE);
            if (since > 0L && (now - since) < STALE_LOCK_MS) {
                return true;
            }
            System.clearProperty(PROP_ACTIVE);
            System.clearProperty(PROP_SINCE);
        }
        long lastEnd = parseLongProp(PROP_LAST_END);
        return lastEnd > 0L && (now - lastEnd) < COOLOFF_MS;
    }

    private static void acquireGlobalLock() {
        System.setProperty(PROP_ACTIVE, EVENT_ID);
        System.setProperty(PROP_SINCE, String.valueOf(System.currentTimeMillis()));
    }

    private static void releaseGlobalLock() {
        if (EVENT_ID.equals(System.getProperty(PROP_ACTIVE, ""))) {
            System.clearProperty(PROP_ACTIVE);
            System.clearProperty(PROP_SINCE);
            System.setProperty(PROP_LAST_END, String.valueOf(System.currentTimeMillis()));
        }
    }

    private static long parseLongProp(String key) {
        try {
            return Long.parseLong(System.getProperty(key, "0"));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public static void onServerStopping() {
        resetToIdle();
    }

    public static void tick(MinecraftServer server) {
        currentServer = server;
        if (!battleApiReady) return;

        switch (phase) {
            case IDLE -> {
                ticksUntilNextEvent--;
                if (ticksUntilNextEvent <= 0) {
                    if (isAnotherEventBlocking()) {
                        ticksUntilNextEvent = DEFER_TICKS;
                        return;
                    }
                    if (server.getPlayerList().getPlayerCount() >= 2) {
                        startSignup(server);
                    } else {
                        ticksUntilNextEvent = RETRY_TICKS;
                    }
                }
            }
            case SIGNUP -> {
                phaseTicksRemaining--;
                if (phaseTicksRemaining == 60 * 20) {
                    broadcast(server, Component.literal("§6[寶可夢對戰大賽] §e報名倒數 §f1 分鐘§e！目前已有 §b" + participants.size() + " §e人報名，輸入 §a/poke join §e參賽！"));
                } else if (phaseTicksRemaining == 15 * 20) {
                    broadcast(server, Component.literal("§6[寶可夢對戰大賽] §e報名倒數 §c15 秒§e！趕快輸入 §a/poke join §e加入隨機對戰！"));
                } else if (phaseTicksRemaining <= 0) {
                    beginBattlePhase(server);
                }
            }
            case BATTLING -> {
                phaseTicksRemaining--;
                matchTimer++;

                // Clear stale battles (> 4 minutes without result)
                long now = server.overworld().getGameTime();
                List<UUID> stale = new ArrayList<>();
                for (Map.Entry<UUID, Long> e : battleStartTick.entrySet()) {
                    if (now - e.getValue() > 4 * 60 * 20L) {
                        stale.add(e.getKey());
                    }
                }
                for (UUID u : stale) {
                    activeOpponent.remove(u);
                    battleStartTick.remove(u);
                }

                if (matchTimer >= MATCH_CHECK_INTERVAL) {
                    matchTimer = 0;
                    pairIdleParticipants(server);
                }

                if (phaseTicksRemaining == 3 * 60 * 20) {
                    broadcast(server, Component.literal("§6[寶可夢對戰大賽] §e剩餘 §f3 分鐘§e！輸入 §b/poke rank §e查看即時戰績。"));
                } else if (phaseTicksRemaining == 60 * 20) {
                    broadcast(server, Component.literal("§6[寶可夢對戰大賽] §c最後 1 分鐘！把握機會爭奪冠軍寶座！"));
                } else if (phaseTicksRemaining <= 0) {
                    finishTournament(server);
                }
            }
        }
    }

    public static boolean forceStart(MinecraftServer server) {
        currentServer = server;
        ensureBattleApi();
        if (!battleApiReady) return false;
        if (phase != Phase.IDLE) return false;
        String cur = System.getProperty(PROP_ACTIVE, "");
        if (!cur.isEmpty() && !EVENT_ID.equals(cur)) {
            long since = parseLongProp(PROP_SINCE);
            if (since > 0L && (System.currentTimeMillis() - since) < STALE_LOCK_MS) {
                return false;
            }
        }
        startSignup(server);
        return true;
    }

    public static boolean forceStop(MinecraftServer server) {
        if (phase == Phase.IDLE) return false;
        if (phase == Phase.BATTLING) {
            finishTournament(server);
        } else {
            resetToIdle();
            broadcast(server, Component.literal("§6[寶可夢對戰大賽] §c管理員已取消本次報名。"));
        }
        return true;
    }

    private static void startSignup(MinecraftServer server) {
        acquireGlobalLock();
        participants.clear();
        participantNames.clear();
        wins.clear();
        matchesPlayed.clear();
        activeOpponent.clear();
        lastOpponent.clear();
        lastFirstPlayerByPair.clear();
        battleStartTick.clear();

        phase = Phase.SIGNUP;
        phaseTicksRemaining = SIGNUP_DURATION_TICKS;
        matchTimer = 0;

        broadcast(server, Component.literal("§6§l━━━━━━━━ 寶可夢隨機對戰大賽開始報名！ ━━━━━━━━")
                .append(Component.literal("\n§e報名時間：§f2 分鐘 §7| §e對戰時間：§f8 分鐘（自動隨機 1v1 匹配）"))
                .append(Component.literal("\n§a獎勵：§6金幣獎池（每位實際參戰者 +100 金幣）§7＋ §b精靈球獎勵"))
                .append(Component.literal("\n§f輸入 §a§l/poke join §f即可免費報名參賽！")));
    }

    private static void beginBattlePhase(MinecraftServer server) {
        // Keep only online participants
        List<UUID> valid = new ArrayList<>();
        for (UUID id : participants) {
            if (server.getPlayerList().getPlayer(id) != null) {
                valid.add(id);
            }
        }
        if (valid.size() < 2) {
            broadcast(server, Component.literal("§6[寶可夢對戰大賽] §7報名人數不足 2 人，本次活動取消。"));
            resetToIdle();
            return;
        }
        participants.retainAll(valid);
        phase = Phase.BATTLING;
        phaseTicksRemaining = BATTLE_DURATION_TICKS;
        matchTimer = MATCH_CHECK_INTERVAL; // trigger immediate pairing

        broadcast(server, Component.literal("§6§l[寶可夢對戰大賽] §a正式開戰！共 §e" + participants.size() + " §a名訓練家參賽，系統即將隨機配對！"));
    }

    private static void pairIdleParticipants(MinecraftServer server) {
        List<ServerPlayer> idle = new ArrayList<>();
        for (UUID id : participants) {
            if (activeOpponent.containsKey(id)) continue;
            ServerPlayer sp = server.getPlayerList().getPlayer(id);
            if (sp != null && sp.isAlive() && !sp.isSpectator()) {
                idle.add(sp);
            }
        }
        if (idle.size() < 2) return;

        Collections.shuffle(idle);
        Set<UUID> paired = new HashSet<>();
        long now = server.overworld().getGameTime();

        for (int i = 0; i < idle.size(); i++) {
            ServerPlayer p1 = idle.get(i);
            if (paired.contains(p1.getUUID())) continue;

            // Prefer an opponent who wasn't the last opponent
            ServerPlayer chosen = null;
            for (int j = i + 1; j < idle.size(); j++) {
                ServerPlayer cand = idle.get(j);
                if (paired.contains(cand.getUUID())) continue;
                if (!cand.getUUID().equals(lastOpponent.get(p1.getUUID()))) {
                    chosen = cand;
                    break;
                }
            }
            if (chosen == null) {
                for (int j = i + 1; j < idle.size(); j++) {
                    ServerPlayer cand = idle.get(j);
                    if (!paired.contains(cand.getUUID())) {
                        chosen = cand;
                        break;
                    }
                }
            }
            if (chosen == null) continue;

            if (startMatch(p1, chosen, now)) {
                paired.add(p1.getUUID());
                paired.add(chosen.getUUID());
            }
        }
    }

    private static boolean startMatch(ServerPlayer p1, ServerPlayer p2, long nowTick) {
        try {
            // Alternate slot-1 player on rematches, otherwise 50/50 coin flip
            String pairKey = (p1.getUUID().compareTo(p2.getUUID()) < 0)
                    ? p1.getUUID() + ":" + p2.getUUID()
                    : p2.getUUID() + ":" + p1.getUUID();
            UUID prevFirst = lastFirstPlayerByPair.get(pairKey);
            if (prevFirst != null) {
                if (prevFirst.equals(p1.getUUID())) {
                    ServerPlayer tmp = p1;
                    p1 = p2;
                    p2 = tmp;
                }
            } else if (Math.random() < 0.5) {
                ServerPlayer tmp = p1;
                p1 = p2;
                p2 = tmp;
            }
            lastFirstPlayerByPair.put(pairKey, p1.getUUID());

            healPartySafe(p1);
            healPartySafe(p2);

            Object result = mPvp1v1.invoke(battleBuilderInstance, p1, p2);
            // Check BattleStartResult (SuccessfulBattleStart vs ErroredBattleStart)
            if (result != null && result.getClass().getSimpleName().toLowerCase().contains("error")) {
                return false;
            }

            UUID u1 = p1.getUUID();
            UUID u2 = p2.getUUID();
            activeOpponent.put(u1, u2);
            activeOpponent.put(u2, u1);
            lastOpponent.put(u1, u2);
            lastOpponent.put(u2, u1);
            battleStartTick.put(u1, nowTick);
            battleStartTick.put(u2, nowTick);

            String n1 = p1.getName().getString();
            String n2 = p2.getName().getString();
            LangHelper.send(p1,
                    "§6[對戰大賽] §a隨機匹配成功！對手：§b" + n2 + " §7（隊伍已自動恢復體力）",
                    "§6[对战大赛] §a随机匹配成功！对手：§b" + n2 + " §7（队伍已自动恢复体力）",
                    "§6[Tournament] §aMatched against §b" + n2 + "§7! (Party healed)");
            LangHelper.send(p2,
                    "§6[對戰大賽] §a隨機匹配成功！對手：§b" + n1 + " §7（隊伍已自動恢復體力）",
                    "§6[对战大赛] §a随机匹配成功！对手：§b" + n1 + " §7（队伍已自动恢复体力）",
                    "§6[Tournament] §aMatched against §b" + n1 + "§7! (Party healed)");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void healPartySafe(ServerPlayer sp) {
        try {
            Object storage = mGetStorage.invoke(cobblemonInstance);
            Object party = mGetParty.invoke(storage, sp);
            if (party != null) {
                Method mHeal = party.getClass().getMethod("heal");
                mHeal.invoke(party);
            }
        } catch (Throwable ignored) {}
    }

    private static void onBattleVictory(Object event) {
        if (phase != Phase.BATTLING || event == null) return;
        try {
            List<?> winnersList = (List<?>) event.getClass().getMethod("getWinners").invoke(event);
            List<?> losersList = (List<?>) event.getClass().getMethod("getLosers").invoke(event);

            ServerPlayer winnerPlayer = extractPlayer(winnersList);
            ServerPlayer loserPlayer = extractPlayer(losersList);
            if (winnerPlayer == null || loserPlayer == null) return;

            UUID wId = winnerPlayer.getUUID();
            UUID lId = loserPlayer.getUUID();
            if (!participants.contains(wId) || !participants.contains(lId)) return;

            // Only count if they were actually matched by the tournament
            if (!lId.equals(activeOpponent.get(wId))) return;

            activeOpponent.remove(wId);
            activeOpponent.remove(lId);
            battleStartTick.remove(wId);
            battleStartTick.remove(lId);

            int newWins = wins.getOrDefault(wId, 0) + 1;
            wins.put(wId, newWins);
            matchesPlayed.put(wId, matchesPlayed.getOrDefault(wId, 0) + 1);
            matchesPlayed.put(lId, matchesPlayed.getOrDefault(lId, 0) + 1);
            participantNames.put(wId, winnerPlayer.getName().getString());
            participantNames.put(lId, loserPlayer.getName().getString());

            winnerPlayer.level().playSound(null, winnerPlayer.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.8F, 1.3F);
            if (currentServer != null) {
                broadcast(currentServer, Component.literal("§6[對戰大賽] §a" + winnerPlayer.getName().getString()
                        + " §7擊敗了 §f" + loserPlayer.getName().getString()
                        + " §7（目前累計 §e" + newWins + " 勝§7）！"));
            }
        } catch (Throwable ignored) {}
    }

    private static ServerPlayer extractPlayer(List<?> actors) {
        if (actors == null) return null;
        for (Object actor : actors) {
            if (actor == null) continue;
            try {
                Method mGetEntity = actor.getClass().getMethod("getEntity");
                Object ent = mGetEntity.invoke(actor);
                if (ent instanceof ServerPlayer sp) {
                    return sp;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void finishTournament(MinecraftServer server) {
        // Count only active battlers (played >= 1 match) so AFK accounts cannot inflate the prize pool
        List<UUID> active = new ArrayList<>();
        for (UUID id : participants) {
            if (matchesPlayed.getOrDefault(id, 0) > 0) {
                active.add(id);
            }
        }

        if (active.isEmpty()) {
            LangHelper.broadcast(server,
                    "§6[寶可夢對戰大賽] §7活動結束，本場無人完成對戰，未發放獎勵。",
                    "§6[宝可梦对战大赛] §7活动结束，本场无人完成对战，未发放奖励。",
                    "§6[Pokémon Tournament] §7Event ended with no completed battles. No rewards given.");
            resetToIdle();
            return;
        }

        active.sort(Comparator
                .comparingInt((UUID u) -> wins.getOrDefault(u, 0))
                .thenComparingDouble((UUID u) -> {
                    int m = Math.max(1, matchesPlayed.getOrDefault(u, 1));
                    return (double) wins.getOrDefault(u, 0) / m;
                }).reversed());

        int count = active.size();
        long totalPoolCents = count * COINS_PER_PARTICIPANT_CENTS;
        double[] shares = (count == 2) ? new double[]{0.70, 0.30} : new double[]{0.50, 0.30, 0.20};

        StringBuilder tw = new StringBuilder("§6§l━━━━━━━━ 寶可夢隨機對戰大賽結算 ━━━━━━━━\n§7有效參賽者：§f")
                .append(count).append(" 人 §7| 總獎池：§6").append(PokemonTradeHelper.formatCoins(totalPoolCents)).append(" 金幣");
        StringBuilder cn = new StringBuilder("§6§l━━━━━━━━ 宝可梦随机对战大赛结算 ━━━━━━━━\n§7有效参赛者：§f")
                .append(count).append(" 人 §7| 总奖池：§6").append(PokemonTradeHelper.formatCoins(totalPoolCents)).append(" 金币");
        StringBuilder en = new StringBuilder("§6§l━━━━━━━━ Pokémon Tournament Results ━━━━━━━━\n§7Active Players: §f")
                .append(count).append(" §7| Prize Pool: §6").append(PokemonTradeHelper.formatCoins(totalPoolCents)).append(" coins");

        for (int rank = 0; rank < Math.min(3, active.size()); rank++) {
            UUID id = active.get(rank);
            String name = participantNames.getOrDefault(id, "Player");
            int w = wins.getOrDefault(id, 0);
            int m = matchesPlayed.getOrDefault(id, 0);
            long prizeCents = Math.round(totalPoolCents * shares[rank]);
            prizeCents = Math.max(100L, (prizeCents / 100L) * 100L);

            depositCoins(id, prizeCents);
            ServerPlayer sp = server.getPlayerList().getPlayer(id);
            String[] ballSummary = grantPokeballRewardsLocalized(sp, rank + 1, count);

            String mTw = switch (rank) { case 0 -> "§e§l🥇 第1名"; case 1 -> "§f§l🥈 第2名"; default -> "§6§l🥉 第3名"; };
            String mEn = switch (rank) { case 0 -> "§e§l🥇 #1"; case 1 -> "§f§l🥈 #2"; default -> "§6§l🥉 #3"; };
            String coinStr = PokemonTradeHelper.formatCoins(prizeCents);

            tw.append("\n").append(mTw).append(" §b").append(name).append(" §7(").append(w).append("勝/").append(m).append("場) §a+").append(coinStr).append(" 金幣 §7＋ ").append(ballSummary[0]);
            cn.append("\n").append(mTw).append(" §b").append(name).append(" §7(").append(w).append("胜/").append(m).append("场) §a+").append(coinStr).append(" 金币 §7＋ ").append(ballSummary[1]);
            en.append("\n").append(mEn).append(" §b").append(name).append(" §7(").append(w).append("W/").append(m).append("M) §a+").append(coinStr).append(" coins §7+ ").append(ballSummary[2]);
        }

        for (int i = 3; i < active.size(); i++) {
            ServerPlayer sp = server.getPlayerList().getPlayer(active.get(i));
            if (sp != null) {
                giveCobblemonItem(sp, "poke_ball", 2);
                LangHelper.send(sp,
                        "§a[對戰大賽] 感謝參與！獲得參與獎：§f精靈球 ×2",
                        "§a[对战大赛] 感谢参与！获得参与奖：§f精灵球 ×2",
                        "§a[Tournament] Thanks for playing! Consolation prize: §fPoké Ball ×2");
            }
        }

        LangHelper.broadcast(server, tw.toString(), cn.toString(), en.toString());
        resetToIdle();
    }

    private static String[] grantPokeballRewardsLocalized(ServerPlayer sp, int rank, int participantCount) {
        if (participantCount >= 10) {
            if (rank == 1) {
                giveCobblemonItem(sp, "ultra_ball", 6); giveCobblemonItem(sp, "quick_ball", 3); giveCobblemonItem(sp, "luxury_ball", 2);
                return new String[]{"高級球×6、先機球×3、豪華球×2", "高级球×6、先机球×3、豪华球×2", "Ultra Ball×6, Quick Ball×3, Luxury Ball×2"};
            } else if (rank == 2) {
                giveCobblemonItem(sp, "ultra_ball", 4); giveCobblemonItem(sp, "quick_ball", 2);
                return new String[]{"高級球×4、先機球×2", "高级球×4、先机球×2", "Ultra Ball×4, Quick Ball×2"};
            } else {
                giveCobblemonItem(sp, "ultra_ball", 2); giveCobblemonItem(sp, "great_ball", 3);
                return new String[]{"高級球×2、超級球×3", "高级球×2、超级球×3", "Ultra Ball×2, Great Ball×3"};
            }
        } else if (participantCount >= 5) {
            if (rank == 1) {
                giveCobblemonItem(sp, "ultra_ball", 4); giveCobblemonItem(sp, "quick_ball", 2);
                return new String[]{"高級球×4、先機球×2", "高级球×4、先机球×2", "Ultra Ball×4, Quick Ball×2"};
            } else if (rank == 2) {
                giveCobblemonItem(sp, "ultra_ball", 2); giveCobblemonItem(sp, "great_ball", 3);
                return new String[]{"高級球×2、超級球×3", "高级球×2、超级球×3", "Ultra Ball×2, Great Ball×3"};
            } else {
                giveCobblemonItem(sp, "great_ball", 4);
                return new String[]{"超級球×4", "超级球×4", "Great Ball×4"};
            }
        } else {
            if (rank == 1) {
                giveCobblemonItem(sp, "ultra_ball", 2); giveCobblemonItem(sp, "great_ball", 4);
                return new String[]{"高級球×2、超級球×4", "高级球×2、超级球×4", "Ultra Ball×2, Great Ball×4"};
            } else if (rank == 2) {
                giveCobblemonItem(sp, "great_ball", 3);
                return new String[]{"超級球×3", "超级球×3", "Great Ball×3"};
            } else {
                giveCobblemonItem(sp, "poke_ball", 4);
                return new String[]{"精靈球×4", "精灵球×4", "Poké Ball×4"};
            }
        }
    }

    private static void giveCobblemonItem(ServerPlayer sp, String path, int count) {
        if (sp == null || count <= 0) return;
        Identifier id = Identifier.fromNamespaceAndPath("cobblemon", path);
        Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.AIR);
        if (item == Items.AIR) return;
        ItemStack stack = new ItemStack(item, count);
        if (!sp.getInventory().add(stack)) {
            sp.level().addFreshEntity(new ItemEntity(sp.level(), sp.getX(), sp.getY(), sp.getZ(), stack));
        }
    }

    private static void depositCoins(UUID playerId, long cents) {
        try {
            Class<?> eco = Class.forName("com.example.randomoredrop.ModEconomy");
            Method addCents = eco.getMethod("addCents", UUID.class, long.class);
            addCents.invoke(null, playerId, cents);
        } catch (Throwable ignored) {}
    }

    public static int join(ServerPlayer sp) {
        if (!battleApiReady) {
            LangHelper.send(sp, "§cCobblemon 對戰系統尚未就緒。", "§cCobblemon 对战系统尚未就绪。", "§cCobblemon battle system is not ready yet.");
            return 0;
        }
        if (phase == Phase.IDLE) {
            int mins = Math.max(1, ticksUntilNextEvent / (60 * 20));
            LangHelper.send(sp,
                    "§7目前沒有進行中的對戰大賽（距離下一場約 §e" + mins + " 分鐘§7）。",
                    "§7目前没有进行中的对战大赛（距离下一场约 §e" + mins + " 分钟§7）。",
                    "§7No active tournament right now (next starts in ~§e" + mins + " min§7).");
            return 0;
        }
        if (participants.contains(sp.getUUID())) {
            LangHelper.send(sp, "§e你已經在參賽名單中了！", "§e你已经在参赛名单中了！", "§eYou are already registered!");
            return 1;
        }
        participants.add(sp.getUUID());
        participantNames.put(sp.getUUID(), sp.getName().getString());
        LangHelper.send(sp,
                "§a成功報名「寶可夢隨機對戰大賽」！§7（目前共 §e" + participants.size() + " §7人參賽）",
                "§a成功报名「宝可梦随机对战大赛」！§7（目前共 §e" + participants.size() + " §7人参赛）",
                "§aJoined the Pokémon Tournament! §7(§e" + participants.size() + " §7players registered)");
        return 1;
    }

    public static int leave(ServerPlayer sp) {
        if (!participants.remove(sp.getUUID())) {
            LangHelper.send(sp, "§7你目前沒有參加對戰大賽。", "§7你目前没有参加对战大赛。", "§7You are not in the tournament.");
            return 0;
        }
        activeOpponent.remove(sp.getUUID());
        battleStartTick.remove(sp.getUUID());
        LangHelper.send(sp, "§e已退出本次寶可夢對戰大賽。", "§e已退出本次宝可梦对战大赛。", "§eYou left the Pokémon Tournament.");
        return 1;
    }

    public static int sendStatus(ServerPlayer sp) {
        if (phase == Phase.IDLE) {
            int mins = Math.max(1, ticksUntilNextEvent / (60 * 20));
            LangHelper.send(sp,
                    "§6[寶可夢對戰大賽] §7目前休賽中，距離下一場定時開賽約 §e" + mins + " 分鐘§7。",
                    "§6[宝可梦对战大赛] §7目前休赛中，距离下一场定时开赛约 §e" + mins + " 分钟§7。",
                    "§6[Pokémon Tournament] §7Idle. Next scheduled tournament in ~§e" + mins + " min§7.");
            return 1;
        }
        int sec = Math.max(0, phaseTicksRemaining / 20);
        String timeStr = String.format("%d:%02d", sec / 60, sec % 60);
        if (phase == Phase.SIGNUP) {
            LangHelper.send(sp,
                    "§6[寶可夢對戰大賽] §a報名中！§7剩餘 §f" + timeStr + " §7| 已報名 §e" + participants.size() + " §7人（輸入 §a/poke join §7參加）",
                    "§6[宝可梦对战大赛] §a报名中！§7剩余 §f" + timeStr + " §7| 已报名 §e" + participants.size() + " §7人（输入 §a/poke join §7参加）",
                    "§6[Pokémon Tournament] §aSignup open! §7Left §f" + timeStr + " §7| §e" + participants.size() + " §7joined (§a/poke join§7)");
            return 1;
        }

        List<UUID> sorted = new ArrayList<>(participants);
        sorted.sort(Comparator.comparingInt((UUID u) -> wins.getOrDefault(u, 0)).reversed());
        StringBuilder sb = new StringBuilder();
        sb.append(LangHelper.pick(sp,
                "§6§l[寶可夢對戰大賽即時戰績] §7剩餘 §f" + timeStr + " §7| 參賽 §e" + participants.size() + " 人",
                "§6§l[宝可梦对战大赛实时战绩] §7剩余 §f" + timeStr + " §7| 参赛 §e" + participants.size() + " 人",
                "§6§l[Tournament Standings] §7Left §f" + timeStr + " §7| §e" + participants.size() + " players"));
        int shown = Math.min(5, sorted.size());
        for (int i = 0; i < shown; i++) {
            UUID u = sorted.get(i);
            String row = LangHelper.pick(sp,
                    "\n§e#" + (i + 1) + " §b" + participantNames.getOrDefault(u, "玩家") + " §7- §a" + wins.getOrDefault(u, 0) + " 勝 / " + matchesPlayed.getOrDefault(u, 0) + " 場",
                    "\n§e#" + (i + 1) + " §b" + participantNames.getOrDefault(u, "玩家") + " §7- §a" + wins.getOrDefault(u, 0) + " 胜 / " + matchesPlayed.getOrDefault(u, 0) + " 场",
                    "\n§e#" + (i + 1) + " §b" + participantNames.getOrDefault(u, "Player") + " §7- §a" + wins.getOrDefault(u, 0) + "W / " + matchesPlayed.getOrDefault(u, 0) + "M");
            sb.append(row);
        }
        sp.sendSystemMessage(Component.literal(sb.toString()));
        return 1;
    }

    private static void resetToIdle() {
        releaseGlobalLock();
        phase = Phase.IDLE;
        ticksUntilNextEvent = INTERVAL_TICKS;
        phaseTicksRemaining = 0;
        matchTimer = 0;
        participants.clear();
        participantNames.clear();
        wins.clear();
        matchesPlayed.clear();
        activeOpponent.clear();
        lastOpponent.clear();
        lastFirstPlayerByPair.clear();
        battleStartTick.clear();
    }

    private static void broadcast(MinecraftServer server, Component msg) {
        if (server == null) return;
        server.getPlayerList().broadcastSystemMessage(msg, false);
    }
}
