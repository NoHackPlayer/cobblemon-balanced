package com.nohackplayer.cobblemonbalanced;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;

public final class LangHelper {
    public enum Lang { ZH_TW, ZH_CN, EN }

    private LangHelper() {}

    public static Lang of(ServerPlayer p) {
        if (p == null) return Lang.ZH_TW;
        try {
            String code = p.clientInformation().language();
            if (code == null || code.isEmpty()) return Lang.ZH_TW;
            String l = code.toLowerCase(Locale.ROOT);
            if (l.startsWith("zh_cn") || l.startsWith("zh_sg") || l.contains("hans")) return Lang.ZH_CN;
            if (l.startsWith("zh")) return Lang.ZH_TW;
            return Lang.EN;
        } catch (Throwable ignored) {
            return Lang.ZH_TW;
        }
    }

    public static String pick(ServerPlayer p, String zhTw, String zhCn, String en) {
        return switch (of(p)) {
            case ZH_TW -> zhTw;
            case ZH_CN -> zhCn;
            case EN -> en;
        };
    }

    public static void send(ServerPlayer p, String zhTw, String zhCn, String en) {
        if (p != null) p.sendSystemMessage(Component.literal(pick(p, zhTw, zhCn, en)));
    }

    public static void broadcast(MinecraftServer server, String zhTw, String zhCn, String en) {
        if (server == null) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            send(p, zhTw, zhCn, en);
        }
    }
}
