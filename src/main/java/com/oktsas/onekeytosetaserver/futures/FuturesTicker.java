package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * 期货市场的服务端心跳：首次 tick 载入数据，之后驱动行情推进、强平检查和 04:00 结算。
 *
 * <p>注册是幂等的，Lead 只需要调用 {@link #register()} 一次（不要再额外
 * {@code EVENT_BUS.register(FuturesTicker.class)}，那不会造成重复 tick，但也没有必要）。</p>
 */
public final class FuturesTicker {

    /** 04:00 对应的当日 tick（{@code dayTime % 24000 == 22000}）。 */
    private static final long SETTLEMENT_TICK_OF_DAY = 22000L;
    /** 载入失败后的重试间隔，避免每个 tick 刷屏。 */
    private static final long LOAD_RETRY_TICKS = 1200L;
    /** 结算失败（例如文件锁写）后的重试间隔，避免 04:00 之后每个 tick 都写一条错误日志。 */
    private static final long SETTLE_RETRY_TICKS = 1200L;

    private static final FuturesTicker INSTANCE = new FuturesTicker();

    private static boolean registered;
    private static boolean loaded;
    private static boolean initialised;
    private static boolean debtsMigrated;
    private static long lastLoadAttempt = -1L;
    private static long lastSettleAttempt = -1L;
    private static boolean settlementPending;
    private static int lastObservedDay = -1;

    private FuturesTicker() {
    }

    /** 幂等注册：{@code ServerTickEvent} 的 END 阶段。 */
    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.register(INSTANCE);
        OneKeyToSetAServer.LOGGER.info("[Futures] ticker 已注册");
    }

    /** 首次 tick 调 {@link FuturesStore#load(java.nio.file.Path)}，失败按 {@link #LOAD_RETRY_TICKS} 重试。 */
    public static void ensureLoaded(MinecraftServer server) {
        if (loaded || server == null) {
            return;
        }
        long now = server.getTickCount();
        if (lastLoadAttempt >= 0L && now - lastLoadAttempt < LOAD_RETRY_TICKS) {
            return;
        }
        lastLoadAttempt = now;
        try {
            if (!FuturesStore.isLoaded()) {
                FuturesStore.load(FuturesStore.serverRoot());
            }
            if (!initialised) {
                FuturesMarket.initFromConfig();
                initialised = true;
            }
            if (!debtsMigrated) {
                // 穿仓改为即时扣成负余额，老的 ledger 欠款在这里一次性结清
                FuturesEngine.migrateLegacyDebts(server);
                debtsMigrated = true;
            }
            // K 线蜡烛从存档目录恢复（幂等，失败只告警）
            FuturesChart.bootstrap(server);
            loaded = true;
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 期货数据载入失败，{} tick 后重试", LOAD_RETRY_TICKS, t);
        }
    }

    /** 结算正在执行（GUI/测试用）。 */
    public static boolean settlementPending() {
        return settlementPending;
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = event.getServer();
        if (server == null) {
            return;
        }
        ensureLoaded(server);
        if (!loaded) {
            return;
        }
        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }
        long dayTime = overworld.getDayTime();
        int day = (int) Math.max(0L, dayTime / 24000L);
        if (day != lastObservedDay) {
            if (lastObservedDay >= 0 && day < lastObservedDay) {
                OneKeyToSetAServer.LOGGER.warn("[Futures] 游戏日从 {} 回退到 {}（换图或改时间？），按新日号继续",
                        lastObservedDay, day);
            }
            lastObservedDay = day;
        }
        FuturesStore.setGameDay(day);

        long now = server.getTickCount();

        // 04:00 结算：>= 而不是 ==，避免刚好错过那一 tick 就整天不结算
        long tickOfDay = Math.floorMod(dayTime, 24000L);
        boolean settleDue = tickOfDay >= SETTLEMENT_TICK_OF_DAY
                && FuturesStore.ledger().lastSettledDay < day
                && (lastSettleAttempt < 0L || now < lastSettleAttempt
                || now - lastSettleAttempt >= SETTLE_RETRY_TICKS);
        if (settleDue) {
            lastSettleAttempt = now;
            settlementPending = true;
            try {
                FuturesEngine.settleDay(server, day);
            } catch (Throwable t) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 第 {} 日结算抛出异常", day, t);
            } finally {
                settlementPending = false;
            }
        }

        try {
            FuturesMarket.tick(server, now);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 行情推进失败", t);
        }
        try {
            FuturesChart.tick(server);
            FuturesChart.saveIfDue(now);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] K 线采样失败", t);
        }
        try {
            FuturesEngine.markAndLiquidate(server, now);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 强平检查失败", t);
        }
    }
}
