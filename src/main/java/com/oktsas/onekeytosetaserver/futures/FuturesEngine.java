package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.economy.MoneyService;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 合约引擎：开仓、平仓、保证金、强制平仓队列、每日结算、欠款。
 *
 * <p>资金流始终是“保证金进、保证金出”：开仓一次性扣 {@code 保证金 + 开仓手续费}，平仓/结算时返还
 * {@code 剩余保证金 + 已实现盈亏 - 手续费}；返还为负则**直接扣成负余额**（倒欠），余额为负即为欠款。
 * 不存在独立欠款台账，玩家后续赚到的钱会自动把负数补正。</p>
 *
 * <p>所有公开方法都不向 tick 抛异常：参数非法、数据锁写、余额不足都返回 false/0 并写日志。</p>
 */
public final class FuturesEngine {

    /** 契约里 {@code maxLeverage=0} 表示不设上限，实现上夹到这个硬上限。 */
    private static final int HARD_LEVERAGE_CAP = 100_000;
    /** 单手数上限，纯防溢出。 */
    private static final int MAX_LOTS = 1_000_000;
    /** 小于这个数视作没有欠款（负余额精度）。 */
    private static final double DEBT_EPSILON = 0.005D;

    private FuturesEngine() {
    }

    // ------------------------------------------------------------------ 开仓

    public static boolean open(ServerPlayer player, FuturesItem item, FuturesPosition.Side side,
                               int lots, int leverage, FuturesPosition.Mode mode) {
        if (player == null || item == null || side == null || mode == null) {
            return false;
        }
        MinecraftServer server = player.getServer();
        if (server == null) {
            return false;
        }
        if (!FuturesStore.tradingAllowed()) {
            msg(player, Component.translatable("futures.engine.open.locked"));
            OneKeyToSetAServer.LOGGER.error("[Futures] {} 开仓被拒绝：数据文件处于锁写状态",
                    player.getGameProfile().getName());
            return false;
        }
        if (FuturesTicker.settlementPending()) {
            msg(player, Component.translatable("futures.engine.open.settling"));
            return false;
        }
        if (lots < 1 || lots > MAX_LOTS) {
            msg(player, Component.translatable("futures.engine.open.lots_range", MAX_LOTS));
            return false;
        }
        int cap = leverageCap();
        if (leverage < 1 || leverage > cap) {
            msg(player, Component.translatable("futures.engine.open.leverage_range", cap));
            return false;
        }
        // No debt gate any more: a blow-up is deducted from the wallet immediately, so an unaffordable
        // margin simply fails the balance check below (a negative balance cannot pay a margin).

        double price = FuturesMarket.executionPrice(item, side, lots);
        if (!isPositive(price)) {
            msg(player, Component.translatable("futures.engine.open.no_price"));
            return false;
        }
        FuturesConfig cfg = FuturesConfig.get();
        double notional = (double) lots * FuturesItem.UNIT * price;
        double margin = notional / (double) leverage;
        double fee = cfg.feeOnOpen ? cfg.feeRate * notional : 0.0D;
        double need = margin + fee;
        if (!Double.isFinite(need) || need <= 0.0D) {
            msg(player, Component.translatable("futures.engine.open.bad_amount"));
            OneKeyToSetAServer.LOGGER.error("[Futures] 开仓金额异常：{} lots={} lev={} price={} margin={} fee={}",
                    item.itemId, lots, leverage, price, margin, fee);
            return false;
        }
        double balance = MoneyService.get(server, player.getUUID());
        if (balance < need) {
            msg(player, Component.translatable("futures.engine.open.insufficient",
                    MoneyService.format(margin), MoneyService.format(fee),
                    MoneyService.format(need), MoneyService.format(balance)));
            return false;
        }
        if (!MoneyService.withdraw(server, player.getUUID(), need)) {
            msg(player, Component.translatable("futures.engine.open.withdraw_failed"));
            return false;
        }

        FuturesPosition position = new FuturesPosition();
        position.id = FuturesStore.nextPositionId();
        position.playerId = player.getUUID().toString();
        position.playerName = player.getGameProfile().getName();
        position.itemId = item.itemId;
        position.side = side.name();
        position.mode = mode.name();
        position.lots = lots;
        position.leverage = leverage;
        position.entryPrice = price;
        position.margin = margin;
        position.openDay = FuturesStore.gameDay();
        position.expiryDay = position.openDay + Math.max(1, cfg.defaultTermDays);
        position.openFee = fee;
        FuturesStore.positions().add(position);
        FuturesStore.savePositions();

        double liquidation = estimatedLiquidationPrice(item, side, price, leverage, cfg.maintenanceRate);
        msg(player, Component.translatable("futures.engine.open.success",
                position.id, item.cnName,
                Component.translatable(side == FuturesPosition.Side.LONG
                        ? "futures.side.long" : "futures.side.short"),
                lots, leverage, fmt(price), MoneyService.format(margin), MoneyService.format(fee),
                position.expiryDay, liquidation > 0.0D ? fmt(liquidation) : "—"));
        OneKeyToSetAServer.LOGGER.info("[Futures] {} 开仓 #{} {} {} {}手 x{} @ {}，保证金 {}，手续费 {}",
                player.getGameProfile().getName(), position.id, item.itemId, side, lots, leverage,
                fmt(price), fmt(margin), fmt(fee));
        return true;
    }

    // ------------------------------------------------------------------ 平仓

    public static boolean close(ServerPlayer player, int positionId, int lots) {
        if (player == null) {
            return false;
        }
        MinecraftServer server = player.getServer();
        if (server == null) {
            return false;
        }
        if (!FuturesStore.tradingAllowed()) {
            msg(player, Component.translatable("futures.engine.close.locked"));
            return false;
        }
        FuturesPosition position = findPosition(positionId, player.getUUID());
        if (position == null) {
            msg(player, Component.translatable("futures.engine.close.not_found", positionId));
            return false;
        }
        FuturesItem item = FuturesItem.byItemId(position.itemId);
        if (item == null) {
            msg(player, Component.translatable("futures.engine.close.no_item"));
            return false;
        }
        int qty = lots <= 0 ? position.lots : Math.min(lots, position.lots);
        if (qty <= 0) {
            msg(player, Component.translatable("futures.engine.close.bad_qty"));
            return false;
        }

        FuturesConfig cfg = FuturesConfig.get();
        FuturesPosition.Side closingSide = position.sideEnum() == FuturesPosition.Side.LONG
                ? FuturesPosition.Side.SHORT : FuturesPosition.Side.LONG;
        double price = FuturesMarket.executionPrice(item, closingSide, qty);
        if (!isPositive(price)) {
            msg(player, Component.translatable("futures.engine.close.no_price"));
            return false;
        }
        double notional = (double) qty * FuturesItem.UNIT * price;
        double fee = cfg.feeOnClose ? cfg.feeRate * notional : 0.0D;
        double diff = price - position.entryPrice;
        if (position.sideEnum() == FuturesPosition.Side.SHORT) {
            diff = -diff;
        }
        double pnl = diff * FuturesItem.UNIT * qty;
        double marginPart = position.margin * ((double) qty / (double) position.lots);
        double payout = marginPart + pnl - fee;
        if (!Double.isFinite(payout)) {
            msg(player, Component.translatable("futures.engine.close.bad_payout"));
            OneKeyToSetAServer.LOGGER.error("[Futures] 平仓金额异常 #{} qty={} price={} payout={}",
                    position.id, qty, price, payout);
            return false;
        }

        double credited = payOut(server, player.getUUID(), payout);
        if (payout < 0.0D) {
            MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesBankruptcyEvent(player, position, -payout));
        }
        boolean full = qty >= position.lots;
        if (full) {
            removePosition(position);
        } else {
            position.lots -= qty;
            position.margin -= marginPart;
            if (position.margin < 0.0D) {
                position.margin = 0.0D;
            }
        }
        FuturesStore.savePositions();
        FuturesStore.saveLedger();

        MutableComponent closed = Component.translatable("futures.engine.close.success",
                position.id, qty, fmt(price), MoneyService.format(pnl), MoneyService.format(fee));
        if (payout < 0.0D) {
            closed.append(Component.translatable("futures.engine.close.negative",
                    MoneyService.format(-payout)));
        } else {
            closed.append(Component.translatable("futures.engine.close.credited",
                    MoneyService.format(credited)));
        }
        if (!full) {
            closed.append(Component.translatable("futures.engine.close.remaining", position.lots));
        }
        msg(player, closed);
        OneKeyToSetAServer.LOGGER.info("[Futures] {} 平仓 #{} {}手 @ {}，盈亏 {}，手续费 {}，到账 {}",
                player.getGameProfile().getName(), position.id, qty, fmt(price), fmt(pnl), fmt(fee), fmt(credited));
        return true;
    }

    // ------------------------------------------------------------------ 查询

    public static List<FuturesPosition> positionsOf(UUID player) {
        List<FuturesPosition> result = new ArrayList<>();
        if (player == null) {
            return result;
        }
        String key = player.toString();
        for (FuturesPosition position : FuturesStore.positions()) {
            if (position != null && key.equals(position.playerId)) {
                result.add(position);
            }
        }
        return result;
    }

    /**
     * 欠款 = 负余额的绝对值。倒欠时钱已经扣走了，所以这里只是把钱包的负数读出来展示，
     * 不再维护独立台账。
     */
    public static double debtOf(UUID player) {
        if (player == null) {
            return 0.0D;
        }
        MinecraftServer server = OneKeyToSetAServer.server();
        if (server == null) {
            return 0.0D;
        }
        double balance = MoneyService.get(server, player);
        return balance < 0.0D ? -balance : 0.0D;
    }

    /**
     * 兼容旧命令 {@code /futures pay}。现在倒欠即时扣款、余额可为负，没有"手动还欠款"这一步；
     * 余额为负时靠赚钱/卖东西自动补正。保留命令只为给老玩家一个明确解释。
     */
    public static boolean repay(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        MinecraftServer server = player.getServer();
        if (server == null) {
            return false;
        }
        UUID id = player.getUUID();
        double debt = debtOf(id);
        if (debt <= DEBT_EPSILON) {
            msg(player, Component.translatable("futures.engine.repay.none",
                    MoneyService.format(MoneyService.get(server, id))));
            return false;
        }
        msg(player, Component.translatable("futures.engine.repay.debt", MoneyService.format(-debt)));
        return false;
    }

    // ------------------------------------------------------------------ 标记 + 强平

    /**
     * 每个 tick 调用：执行到期的强制平仓、扫描保证金不足的持仓并把它们排进强制平仓队列。
     * {@code now} 与 {@link FuturesMarket#tick} 使用同一时间轴（服务器 tick 计数）。
     */
    public static void markAndLiquidate(MinecraftServer server, long now) {
        if (server == null) {
            return;
        }
        if (!FuturesStore.tradingAllowed()) {
            return;         // 数据锁写时不动仓位，等管理员修好
        }
        FuturesStore.Ledger ledger = FuturesStore.ledger();
        boolean dirty = false;
        long maxDelay = maxDelayTicks();

        // 重启后 tick 计数归零：把“未来太远”的预约拉回到一个强制平仓窗口内，避免永远不执行
        for (Map.Entry<Integer, Long> entry : ledger.liquidations.entrySet()) {
            Long at = entry.getValue();
            if (at == null) {
                entry.setValue(now);
                dirty = true;
            } else if (at > now + maxDelay) {
                entry.setValue(now + maxDelay);
                dirty = true;
                OneKeyToSetAServer.LOGGER.warn("[Futures] 强制平仓预约 #{} 的时间戳超出当前 tick，已重排到 {}",
                        entry.getKey(), now + maxDelay);
            }
        }

        List<Integer> ready = new ArrayList<>();
        for (Map.Entry<Integer, Long> entry : ledger.liquidations.entrySet()) {
            if (entry.getValue() != null && now >= entry.getValue()) {
                ready.add(entry.getKey());
            }
        }
        for (int positionId : ready) {
            FuturesPosition position = findPosition(positionId);
            if (position == null) {
                ledger.liquidations.remove(positionId);
                dirty = true;
                continue;
            }
            liquidate(server, position);
            dirty = true;
        }

        double rate = FuturesConfig.get().maintenanceRate;
        for (FuturesPosition position : new ArrayList<>(FuturesStore.positions())) {
            if (position == null || ledger.liquidations.containsKey(position.id)) {
                continue;
            }
            FuturesItem item = FuturesItem.byItemId(position.itemId);
            if (item == null) {
                continue;
            }
            double mark = FuturesMarket.quote(item);
            if (!isPositive(mark)) {
                continue;
            }
            double equity = position.equity(mark);
            double maintenance = position.notional(mark) * rate;
            if (!(equity <= maintenance)) {
                continue;
            }
            long delay = liquidationDelayTicks();
            ledger.liquidations.put(position.id, now + delay);
            dirty = true;
            ServerPlayer online = online(server, uuidOf(position.playerId));
            if (online != null) {
                MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesMarginCallEvent(
                        online, position, equity, maintenance));
                msg(online, Component.translatable("futures.engine.margin_call",
                        MoneyService.format(equity), MoneyService.format(maintenance),
                        Math.max(0L, delay / 20L)));
            }
        }
        if (dirty) {
            FuturesStore.saveLedger();
        }
    }

    // ------------------------------------------------------------------ 每日结算

    /** 04:00 结算主流程（每个游戏日一次，靠 {@code ledger.lastSettledDay} 幂等）。 */
    public static void settleDay(MinecraftServer server, int gameDay) {
        if (server == null) {
            return;
        }
        FuturesStore.Ledger ledger = FuturesStore.ledger();
        if (ledger.lastSettledDay >= gameDay) {
            return;
        }
        if (!FuturesStore.tradingAllowed()) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 第 {} 日结算跳过：数据文件锁写，先修复文件并 "
                    + "/futures admin unstick", gameDay);
            return;
        }
        FuturesConfig cfg = FuturesConfig.get();

        // 1. 当日收盘价（= 结算价）记入 history，供 GUI 涨跌显示
        FuturesMarket.recordDayClose(gameDay);

        // 2. 当日 VWAP 压入官方价延迟队列；无成交的日子沿用当前官方价，保证延迟节奏与“官方价不变”
        Map<String, Double> vwap = new LinkedHashMap<>();
        for (FuturesItem item : FuturesItem.values()) {
            double value = FuturesStats.todaysVwap(item);
            vwap.put(item.itemId, value > 0.0D ? value : FuturesMarket.official(item));
        }
        FuturesStore.officialQueue().addLast(vwap);

        // 3. 到期持仓：按结算价清算 + 返还保证金 +（可选）实物交割
        List<FuturesPosition> expiring = new ArrayList<>();
        for (FuturesPosition position : FuturesStore.positions()) {
            if (position != null && position.expiryDay <= gameDay) {
                expiring.add(position);
            }
        }
        int settled = 0;
        double totalPnl = 0.0D;
        for (FuturesPosition position : expiring) {
            FuturesItem item = FuturesItem.byItemId(position.itemId);
            if (item == null) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 到期持仓 #{} 的标的 '{}' 不存在，直接丢弃",
                        position.id, position.itemId);
                removePosition(position);
                continue;
            }
            double price = FuturesMarket.settlementPrice(item);
            double pnl = position.settlementPnl(price);
            double notional = position.notional(price);
            double fee = cfg.feeOnDelivery ? cfg.feeRate * notional : 0.0D;
            double payout = position.margin + pnl - fee;
            if (!Double.isFinite(payout)) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 到期持仓 #{} 的结算金额非法（price={} pnl={}），按 0 处理",
                        position.id, price, pnl);
                payout = 0.0D;
            }
            UUID playerId = uuidOf(position.playerId);
            if (playerId == null) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 到期持仓 #{} 的玩家 UUID '{}' 非法，无法返还资金，已丢弃",
                        position.id, position.playerId);
                removePosition(position);
                continue;
            }
            ServerPlayer online = online(server, playerId);
            if (payout < 0.0D) {
                // 到期倒欠：直接扣成负余额（余额为负即为欠款）
                MoneyService.withdrawAllowNegative(server, playerId, -payout);
                if (online != null) {
                    MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesBankruptcyEvent(
                            online, position, -payout));
                }
                OneKeyToSetAServer.LOGGER.warn("[Futures] 持仓 #{} 到期倒欠，扣款 {}，余额 {}",
                        position.id, fmt(-payout), MoneyService.format(MoneyService.get(server, playerId)));
            } else {
                payOut(server, playerId, payout);
            }

            // 实物交割放在保证金清算之后：交割实现只负责“钱货互换”，不重复结算盈亏
            if (position.modeEnum() == FuturesPosition.Mode.PHYSICAL) {
                deliverPhysical(server, position, price);
                MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesDeliveryEvent(playerId,
                        position.itemId, position.lots * FuturesItem.UNIT, position.mode, 0.0D));
            }
            removePosition(position);
            settled++;
            totalPnl += pnl;
        }

        // 4. 官方价延迟队列写回（延迟 officialLagDays 天）
        FuturesMarket.applyOfficialQueue(gameDay);

        // 5. 统计滚动 + 落盘
        FuturesStats.rollDay(gameDay + 1);
        ledger.lastSettledDay = gameDay;
        FuturesStore.setGameDay(gameDay);
        FuturesStore.saveAll();

        MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesSettlementEvent(gameDay, settled, totalPnl));
        if (settled > 0) {
            broadcast(server, Component.translatable("futures.engine.settle.broadcast",
                    gameDay, settled, MoneyService.format(totalPnl)));
        }
        OneKeyToSetAServer.LOGGER.info("[Futures] 第 {} 日结算完成：到期 {} 笔，合计盈亏 {}",
                gameDay, settled, fmt(totalPnl));
    }

    // ------------------------------------------------------------------ GUI 估算

    public static double estimatedMargin(FuturesItem item, int lots, int leverage) {
        if (item == null || lots <= 0 || leverage < 1) {
            return 0.0D;
        }
        double price = FuturesMarket.executionPrice(item, FuturesPosition.Side.LONG, lots);
        if (!isPositive(price)) {
            return 0.0D;
        }
        return (double) lots * FuturesItem.UNIT * price / (double) leverage;
    }

    /**
     * 强制平仓价：令 {@code 保证金 + 浮动盈亏 = 合约总价值 × 维持保证金率} 解出的价格。
     * 保证金 = 合约总价值 / 杠杆，因此与手数无关：
     * <pre>
     * LONG : P = entry * (1 - 1/lev) / (1 - m)
     * SHORT: P = entry * (1 + 1/lev) / (1 + m)
     * </pre>
     * 杠杆 ≥ 1/m 时开仓即触发（保证金正好等于维持保证金），这是设计上的硬约束。
     */
    public static double estimatedLiquidationPrice(FuturesItem item, FuturesPosition.Side side,
                                                   double entry, int leverage, double maintenanceRate) {
        if (item == null || side == null || leverage < 1 || !isPositive(entry)) {
            return 0.0D;
        }
        double m = maintenanceRate;
        if (!(m > 0.0D) || m >= 1.0D || !Double.isFinite(m)) {
            m = 0.05D;
        }
        double price;
        if (side == FuturesPosition.Side.LONG) {
            price = entry * (1.0D - 1.0D / (double) leverage) / (1.0D - m);
        } else {
            price = entry * (1.0D + 1.0D / (double) leverage) / (1.0D + m);
        }
        return isPositive(price) ? price : 0.0D;
    }

    // ------------------------------------------------------------------ 内部：强平

    /** 按当时盘价（含滑点）平掉整笔持仓。 */
    private static void liquidate(MinecraftServer server, FuturesPosition position) {
        FuturesItem item = FuturesItem.byItemId(position.itemId);
        if (item == null) {
            removePosition(position);
            return;
        }
        FuturesConfig cfg = FuturesConfig.get();
        FuturesPosition.Side closingSide = position.sideEnum() == FuturesPosition.Side.LONG
                ? FuturesPosition.Side.SHORT : FuturesPosition.Side.LONG;
        double price = FuturesMarket.executionPrice(item, closingSide, position.lots);
        if (!isPositive(price)) {
            price = FuturesMarket.quote(item);
        }
        if (!isPositive(price)) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 强平 #{} 时没有有效价格，跳过本次", position.id);
            return;
        }
        double pnl = position.unrealized(price);
        double notional = position.notional(price);
        double fee = cfg.feeOnClose ? cfg.feeRate * notional : 0.0D;
        double proceeds = position.margin + pnl - fee;
        if (!Double.isFinite(proceeds)) {
            proceeds = 0.0D;
        }
        UUID playerId = uuidOf(position.playerId);
        if (playerId == null) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 强平 #{} 的玩家 UUID '{}' 非法，资金无法返还，已丢弃",
                    position.id, position.playerId);
            removePosition(position);
            FuturesStore.savePositions();
            return;
        }
        ServerPlayer online = online(server, playerId);
        String who = position.playerName == null || position.playerName.isBlank()
                ? String.valueOf(position.playerId) : position.playerName;

        if (proceeds > 0.0D) {
            double credited = payOut(server, playerId, proceeds);
            if (online != null) {
                MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesLiquidationEvent(
                        online, position, Math.max(0.0D, -pnl), credited));
            }
            if (cfg.enableLiquidationBroadcast) {
                broadcast(server, Component.translatable("futures.engine.liquidate.broadcast",
                        who, item.cnName, position.lots,
                        MoneyService.format(Math.max(0.0D, -pnl))));
            }
            OneKeyToSetAServer.LOGGER.info("[Futures] 强平 #{}（{}）@ {}，亏损 {}，退还 {}",
                    position.id, who, fmt(price), fmt(Math.max(0.0D, -pnl)), fmt(credited));
        } else {
            double shortfall = -proceeds;
            // 倒欠直接扣成负余额（余额为负即为欠款），不再挂独立台账
            MoneyService.withdrawAllowNegative(server, playerId, shortfall);
            if (online != null) {
                MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesBankruptcyEvent(
                        online, position, shortfall));
            }
            if (cfg.enableLiquidationBroadcast) {
                broadcast(server, Component.translatable("futures.engine.bankrupt.broadcast",
                        who, item.cnName, position.lots, MoneyService.format(shortfall)));
            }
            OneKeyToSetAServer.LOGGER.warn("[Futures] 倒欠 #{}（{}）@ {}，扣款 {}，余额 {}",
                    position.id, who, fmt(price), fmt(shortfall),
                    MoneyService.format(MoneyService.get(server, playerId)));
        }
        removePosition(position);
        FuturesStore.savePositions();
        FuturesStore.saveLedger();
    }

    /** 到期实物交割：具体钱货互换由 C 号的 {@link FuturesDelivery} 负责，失败降级为现金。 */
    private static void deliverPhysical(MinecraftServer server, FuturesPosition position, double price) {
        if (!FuturesConfig.get().enablePhysicalDelivery) {
            OneKeyToSetAServer.LOGGER.info("[Futures] 实物交割已关闭，持仓 #{} 按现金结算", position.id);
            return;
        }
        try {
            FuturesDelivery.deliver(server, position, price);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 的实物交割失败，按现金处理", position.id, t);
        }
    }

    // ------------------------------------------------------------------ 内部：资金

    /**
     * 结算资金。正数进余额，负数直接扣成负余额（欠款不再是独立台账，余额为负即为欠款）。
     * 盈利与亏损都直接落在钱包上，所以玩家后续赚到的钱会自动把负数补正。
     *
     * @return 打进余额的钱；负数结算返回 0（钱已经被扣走，不算"到账"）
     */
    private static double payOut(MinecraftServer server, UUID playerId, double amount) {
        if (playerId == null || !Double.isFinite(amount)) {
            return 0.0D;
        }
        if (amount < 0.0D) {
            MoneyService.withdrawAllowNegative(server, playerId, -amount);
            return 0.0D;
        }
        if (amount <= 0.0D) {
            return 0.0D;
        }
        if (server != null) {
            MoneyService.deposit(server, playerId, amount);
        }
        return amount;
    }

    /**
     * 一次性迁移：老版本把倒欠金额放在 {@code ledger.json} 的 {@code debt} 里，0.3.x 起改为直接扣余额。
     * 启动时把残留欠款补扣成负余额并清空台账，保证不重复计债。
     */
    public static void migrateLegacyDebts(MinecraftServer server) {
        if (server == null) {
            return;
        }
        var debt = FuturesStore.ledger().debt;
        if (debt == null || debt.isEmpty()) {
            return;
        }
        int moved = 0;
        for (var entry : new java.util.ArrayList<>(debt.entrySet())) {
            UUID id = uuidOf(entry.getKey());
            double amount = entry.getValue() == null ? 0.0D : entry.getValue();
            if (id == null || !(amount > 0.0D) || !Double.isFinite(amount)) {
                debt.remove(entry.getKey());
                continue;
            }
            MoneyService.withdrawAllowNegative(server, id, amount);
            debt.remove(entry.getKey());
            moved++;
            OneKeyToSetAServer.LOGGER.warn("[Futures] 迁移旧欠款：{} 扣 {} 到负余额，当前余额 {}",
                    id, MoneyService.format(amount), MoneyService.format(MoneyService.get(server, id)));
        }
        FuturesStore.saveLedger();
        OneKeyToSetAServer.LOGGER.info("[Futures] 旧欠款迁移完成：{} 笔已转为负余额", moved);
    }

    // ------------------------------------------------------------------ 内部：工具

    private static FuturesPosition findPosition(int positionId) {
        for (FuturesPosition position : FuturesStore.positions()) {
            if (position != null && position.id == positionId) {
                return position;
            }
        }
        return null;
    }

    private static FuturesPosition findPosition(int positionId, UUID owner) {
        if (owner == null) {
            return null;
        }
        String key = owner.toString();
        for (FuturesPosition position : FuturesStore.positions()) {
            if (position != null && position.id == positionId && key.equals(position.playerId)) {
                return position;
            }
        }
        return null;
    }

    private static void removePosition(FuturesPosition position) {
        FuturesStore.positions().remove(position);
        FuturesStore.ledger().liquidations.remove(position.id);
    }

    private static int leverageCap() {
        int configured = FuturesConfig.get().maxLeverage;
        return configured <= 0 ? HARD_LEVERAGE_CAP : Math.min(configured, HARD_LEVERAGE_CAP);
    }

    private static long maxDelayTicks() {
        FuturesConfig cfg = FuturesConfig.get();
        return (long) Math.max(0, cfg.liquidationDelayTicks)
                + (long) Math.max(0, cfg.liquidationJitterTicks);
    }

    private static long liquidationDelayTicks() {
        FuturesConfig cfg = FuturesConfig.get();
        long delay = Math.max(0, cfg.liquidationDelayTicks);
        int jitter = Math.max(0, cfg.liquidationJitterTicks);
        if (jitter > 0) {
            delay += ThreadLocalRandom.current().nextInt(-jitter, jitter + 1);
        }
        return Math.max(0L, delay);
    }

    private static UUID uuidOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    private static ServerPlayer online(MinecraftServer server, UUID playerId) {
        if (server == null || playerId == null) {
            return null;
        }
        try {
            return server.getPlayerList().getPlayer(playerId);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void msg(ServerPlayer player, Component text) {
        if (player != null) {
            player.sendSystemMessage(text);
        }
    }

    private static void broadcast(MinecraftServer server, Component text) {
        if (server == null) {
            return;
        }
        server.getPlayerList().broadcastSystemMessage(text, false);
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static boolean isPositive(double value) {
        return value > 0.0D && Double.isFinite(value);
    }
}
