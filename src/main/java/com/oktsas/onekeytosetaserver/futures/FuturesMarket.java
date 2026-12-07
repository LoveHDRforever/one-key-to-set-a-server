package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.shop.ShopManager;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 行情盘：三层价格体系里的“盘面价 quote”和“官方价 official”。
 *
 * <p>每个 {@code quoteIntervalTicks} 推进一次对数价格 OU 过程：</p>
 * <pre>
 * ref    = (wOfficial * official + wMarket * 当日VWAP) / (wOfficial + wMarket)
 * ΔlogP  = θ * (log ref - log P) + 冲击 + σ * ε,  ε ~ N(0,1)
 * 冲击   = -impactK * 净持仓 / 64        （多头多则压价、空头多则托价）
 * P'     = clamp(P * exp(ΔlogP), initial*floorRatio, initial*ceilRatio)
 * </pre>
 *
 * <p>结算价就是当日 04:00 的 quote；官方价由 {@link #applyOfficialQueue(int)} 从延迟队列写回商店。
 * 所有对外方法都不抛异常：数据非法时退回上一次的有效值并写日志。</p>
 */
public final class FuturesMarket {

    /** 冲击项系数：每 64 手净持仓对每个报价周期的对数价格影响。config.json 没有这一项，取保守常量。 */
    private static final double IMPACT_K = 0.002D;
    /** 单个周期的冲击项绝对值上限，防止极端持仓把价格一步打穿。 */
    private static final double MAX_IMPACT = 0.05D;
    /** 单个周期的对数价格步长上限（约 ±28%）。 */
    private static final double MAX_STEP = 0.25D;
    /** 盘面价落盘间隔：5 秒一次太频繁，30 秒一次足够，结算时还会整盘写一次。 */
    private static final long QUOTE_SAVE_TICKS = 600L;
    /** GUI 历史保留的收盘点数（与 FuturesStore 的上限一致）。 */
    private static final int HISTORY_MAX = 30;

    private static long lastSaveTick = -1L;

    private FuturesMarket() {
    }

    // ------------------------------------------------------------------ 初始化

    /** 首启/重载后补齐缺失的盘面：quote = official = initialPrice，并把已有值夹到上下限内。 */
    public static void initFromConfig() {
        boolean changed = false;
        for (FuturesItem item : FuturesItem.values()) {
            FuturesConfig.ItemCfg itemCfg = FuturesConfig.forItem(item);
            double initial = initialOf(item, itemCfg);
            FuturesStore.Quote quote = FuturesStore.quotes().get(item);
            if (quote == null) {
                FuturesStore.quotes().put(item, newQuote(item, initial));
                changed = true;
                continue;
            }
            quote.itemId = item.itemId;
            if (!isPositive(quote.official)) {
                quote.official = initial;
                changed = true;
            }
            quote.official = FuturesConfig.get().clampPrice(item, quote.official);
            if (!isPositive(quote.price)) {
                quote.price = quote.official;
                changed = true;
            }
            quote.price = FuturesConfig.get().clampPrice(item, quote.price);
        }
        if (changed) {
            FuturesStore.saveQuotes();
        }
    }

    // ------------------------------------------------------------------ 行情推进

    /**
     * 按 {@code quoteIntervalTicks} 推进盘面价。{@code now} 是服务器 tick 计数（{@code getTickCount()}），
     * 与 {@link FuturesStore.Quote#lastUpdateTick} 同一时间轴。
     */
    public static void tick(MinecraftServer server, long now) {
        Map<FuturesItem, FuturesStore.Quote> quotes = FuturesStore.quotes();
        if (quotes.isEmpty()) {
            return;
        }
        FuturesConfig cfg = FuturesConfig.get();
        int interval = Math.max(1, cfg.quoteIntervalTicks);
        boolean moved = false;
        for (FuturesItem item : FuturesItem.values()) {
            FuturesStore.Quote quote = quotes.get(item);
            if (quote == null) {
                continue;
            }
            // 时钟回退（重启后 tick 计数归零）也要推进，否则行情会停住
            boolean due = quote.lastUpdateTick <= 0L
                    || now < quote.lastUpdateTick
                    || now - quote.lastUpdateTick >= interval;
            if (!due) {
                continue;
            }
            FuturesConfig.ItemCfg itemCfg = FuturesConfig.forItem(item);
            double price = safeQuote(item, quote, itemCfg);
            double official = safeOfficial(item, quote, itemCfg);
            double vwap = FuturesStats.todaysVwap(item);
            double marketRef = vwap > 0.0D ? vwap : official;

            double wOfficial = Math.max(0.0D, cfg.wOfficial);
            double wMarket = Math.max(0.0D, cfg.wMarket);
            double ref = (wOfficial + wMarket) > 0.0D
                    ? (wOfficial * official + wMarket * marketRef) / (wOfficial + wMarket)
                    : official;
            if (!isPositive(ref)) {
                ref = official;
            }

            double theta = itemCfg.theta > 0.0D ? itemCfg.theta : 0.0D;
            double vol = itemCfg.vol > 0.0D ? itemCfg.vol : 0.0D;
            double impact = clamp(-IMPACT_K * (netLots(item) / (double) FuturesItem.UNIT),
                    -MAX_IMPACT, MAX_IMPACT);
            double noise = vol * ThreadLocalRandom.current().nextGaussian();
            double drift = theta * (Math.log(ref) - Math.log(price));
            double step = clamp(drift + impact + noise, -MAX_STEP, MAX_STEP);
            double next = price * Math.exp(step);
            if (!isPositive(next)) {
                OneKeyToSetAServer.LOGGER.warn("[Futures] {} 行情推进得到非法价格 {}（旧价 {}），本周期保持不动",
                        item.itemId, next, price);
                next = price;
            }
            quote.price = cfg.clampPrice(item, next);
            quote.lastUpdateTick = now;
            moved = true;
        }
        if (moved && (lastSaveTick < 0L || now < lastSaveTick || now - lastSaveTick >= QUOTE_SAVE_TICKS)) {
            lastSaveTick = now;
            FuturesStore.saveQuotes();
        }
    }

    // ------------------------------------------------------------------ 查询

    /** 当前盘面价；数据缺失时退回官方价 / 初始价。 */
    public static double quote(FuturesItem item) {
        if (item == null) {
            return 0.0D;
        }
        return safeQuote(item, FuturesStore.quotes().get(item), FuturesConfig.forItem(item));
    }

    /** 当前官方价；数据缺失时退回盘面价 / 初始价。 */
    public static double official(FuturesItem item) {
        if (item == null) {
            return 0.0D;
        }
        return safeOfficial(item, FuturesStore.quotes().get(item), FuturesConfig.forItem(item));
    }

    /**
     * 相对 {@code days} 天前的收盘价的涨跌幅（百分数）。历史不足时用最早的一点，
     * 完全没有历史返回 0。{@code days <= 0} 视作 1 天。
     */
    public static double changePercent(FuturesItem item, int days) {
        if (item == null) {
            return 0.0D;
        }
        List<Double> history = FuturesStore.history().get(item.itemId);
        if (history == null || history.isEmpty()) {
            return 0.0D;
        }
        int back = Math.max(1, days);
        int index = Math.max(0, history.size() - back);
        Double past = history.get(index);
        if (past == null || !isPositive(past)) {
            return 0.0D;
        }
        double now = quote(item);
        return (now - past) / past * 100.0D;
    }

    /**
     * 成交价 = 盘面价 ± 滑点，方向对玩家不利。
     *
     * <p>{@code side} 表示“这笔交易对应的持仓方向”：{@code LONG} 是买入方向（价格抬高），
     * {@code SHORT} 是卖出方向（价格压低）。因此平多仓要传 {@code SHORT}、平空仓要传 {@code LONG}。</p>
     */
    public static double executionPrice(FuturesItem item, FuturesPosition.Side side, int lots) {
        double base = quote(item);
        if (!isPositive(base)) {
            return 0.0D;
        }
        if (lots <= 0) {
            return base;
        }
        FuturesConfig cfg = FuturesConfig.get();
        int depth = Math.max(1, cfg.depth);
        double slip = cfg.slipK * Math.sqrt((double) lots / (double) depth);
        if (!Double.isFinite(slip) || slip < 0.0D) {
            slip = 0.0D;
        }
        slip = Math.min(Math.max(0.0D, cfg.maxSlip), slip);
        double factor = side == FuturesPosition.Side.SHORT ? 1.0D - slip : 1.0D + slip;
        double price = base * factor;
        return isPositive(price) ? price : base;
    }

    /** 当日结算价 = 04:00 的盘面价。 */
    public static double settlementPrice(FuturesItem item) {
        return quote(item);
    }

    /** GUI 用：{@code daysAgo} 天前的历史价（越界时取最早一点，无历史时取当前盘面价）。 */
    public static double firstHistoryPrice(FuturesItem item, int daysAgo) {
        if (item == null) {
            return 0.0D;
        }
        List<Double> history = FuturesStore.history().get(item.itemId);
        if (history == null || history.isEmpty()) {
            return quote(item);
        }
        int back = Math.max(1, daysAgo);
        int index = Math.max(0, history.size() - back);
        Double value = history.get(index);
        return value != null && isPositive(value) ? value : quote(item);
    }

    // ------------------------------------------------------------------ 官方价写回

    /**
     * 结算日用：把延迟队列里“坐满 {@code officialLagDays} 天”的 VWAP 写回官方价，并同步商店。
     *
     * <p>写回商店失败（物品不在商店里、回收价被拒）只写日志，不影响官方价本身。</p>
     */
    public static void applyOfficialQueue(int gameDay) {
        Deque<Map<String, Double>> queue = FuturesStore.officialQueue();
        int lag = Math.max(0, FuturesConfig.get().officialLagDays);
        boolean changed = false;
        int guard = 0;
        while (queue.size() > lag && guard++ < 1024) {
            Map<String, Double> entry = queue.pollFirst();
            if (entry == null || entry.isEmpty()) {
                continue;
            }
            changed |= applyQueueEntry(entry);
        }
        if (changed) {
            FuturesStore.saveQuotes();
        }
    }

    /** op 改盘价（夹到官方上下限内，不改官方价）。 */
    public static void adminSetPrice(FuturesItem item, double price) {
        if (item == null) {
            return;
        }
        if (!isPositive(price)) {
            OneKeyToSetAServer.LOGGER.warn("[Futures] 拒绝把 {} 的盘面价改成非法值 {}", item.itemId, price);
            return;
        }
        double clamped = FuturesConfig.get().clampPrice(item, price);
        FuturesStore.Quote quote = FuturesStore.quotes().get(item);
        if (quote == null) {
            quote = newQuote(item, clamped);
            FuturesStore.quotes().put(item, quote);
        }
        quote.price = clamped;
        quote.lastUpdateTick = 0L;      // 让下一个 tick 立刻按新价格重新定价
        FuturesStore.saveQuotes();
        OneKeyToSetAServer.LOGGER.info("[Futures] 管理员把 {} 的盘面价设为 {}（请求 {}）",
                item.itemId, String.format(Locale.ROOT, "%.4f", clamped),
                String.format(Locale.ROOT, "%.4f", price));
    }

    // ------------------------------------------------------------------ 日收盘（供结算调用）

    /**
     * 把当日收盘价（= 结算价）记进 history，供 GUI 涨跌显示。
     * 每个游戏日最多写一次；若 {@link FuturesStats#rollDay(int)} 已经写过同一天则跳过。
     */
    static void recordDayClose(int gameDay) {
        for (FuturesItem item : FuturesItem.values()) {
            Integer last = FuturesStore.historyDay().get(item.itemId);
            if (last != null && last >= gameDay) {
                continue;
            }
            double close = quote(item);
            if (!isPositive(close)) {
                continue;
            }
            List<Double> history = FuturesStore.history()
                    .computeIfAbsent(item.itemId, key -> new ArrayList<>());
            history.add(close);
            while (history.size() > HISTORY_MAX) {
                history.remove(0);
            }
            FuturesStore.historyDay().put(item.itemId, gameDay);
        }
    }

    // ------------------------------------------------------------------ 内部

    private static boolean applyQueueEntry(Map<String, Double> entry) {
        boolean changed = false;
        for (Map.Entry<String, Double> e : entry.entrySet()) {
            FuturesItem item = FuturesItem.byItemId(e.getKey());
            if (item == null || e.getValue() == null) {
                continue;
            }
            double raw = e.getValue();
            if (!isPositive(raw)) {
                continue;
            }
            double price = FuturesConfig.get().clampPrice(item, raw);
            FuturesStore.Quote quote = FuturesStore.quotes().get(item);
            if (quote != null) {
                quote.official = price;
                changed = true;
            }
            writeToShop(item, price);
        }
        return changed;
    }

    /** 官方价 → 商店买价；回收价 = 官方价 × recycleRatio（略低于买价，避免无风险套利）。 */
    private static void writeToShop(FuturesItem item, double officialPrice) {
        double current = ShopManager.priceOf(item.itemId);
        if (!isPositive(current)) {
            OneKeyToSetAServer.LOGGER.info("[Futures] {} 不在商店里，跳过官方价写回（盘面官方价仍更新为 {}）",
                    item.itemId, String.format(Locale.ROOT, "%.2f", officialPrice));
            return;
        }
        ShopManager.setBuyPrice(item.itemId, officialPrice);
        double recycle = officialPrice * FuturesConfig.get().recycleRatio;
        if (recycle >= officialPrice) {
            recycle = officialPrice * 0.99D;
        }
        if (isPositive(recycle)) {
            boolean ok = ShopManager.setRecyclePrice(item.itemId, recycle);
            if (!ok) {
                OneKeyToSetAServer.LOGGER.warn("[Futures] 回收价写回失败：{} 的 {} 被商店拒绝",
                        item.itemId, String.format(Locale.ROOT, "%.2f", recycle));
            }
        }
        OneKeyToSetAServer.LOGGER.info("[Futures] 官方价写回 {}：买价 {} → {}，回收价 {}",
                item.itemId, String.format(Locale.ROOT, "%.2f", current),
                String.format(Locale.ROOT, "%.2f", officialPrice),
                String.format(Locale.ROOT, "%.2f", recycle));
    }

    /** 全部未平仓位的净手数（多头为正、空头为负），用于冲击项。 */
    private static double netLots(FuturesItem item) {
        double net = 0.0D;
        for (FuturesPosition position : FuturesStore.positions()) {
            if (position == null || position.itemId == null
                    || !position.itemId.equalsIgnoreCase(item.itemId)) {
                continue;
            }
            net += position.sideEnum() == FuturesPosition.Side.LONG ? position.lots : -position.lots;
        }
        return Double.isFinite(net) ? net : 0.0D;
    }

    private static FuturesStore.Quote newQuote(FuturesItem item, double price) {
        FuturesStore.Quote quote = new FuturesStore.Quote();
        quote.itemId = item.itemId;
        quote.price = price;
        quote.official = price;
        quote.lastUpdateTick = 0L;
        return quote;
    }

    private static double safeQuote(FuturesItem item, FuturesStore.Quote quote,
                                    FuturesConfig.ItemCfg itemCfg) {
        double fallback = initialOf(item, itemCfg);
        if (quote == null) {
            return fallback;
        }
        if (isPositive(quote.price)) {
            return quote.price;
        }
        if (isPositive(quote.official)) {
            return quote.official;
        }
        return fallback;
    }

    private static double safeOfficial(FuturesItem item, FuturesStore.Quote quote,
                                       FuturesConfig.ItemCfg itemCfg) {
        double fallback = initialOf(item, itemCfg);
        if (quote == null) {
            return fallback;
        }
        if (isPositive(quote.official)) {
            return quote.official;
        }
        if (isPositive(quote.price)) {
            return quote.price;
        }
        return fallback;
    }

    private static double initialOf(FuturesItem item, FuturesConfig.ItemCfg itemCfg) {
        if (itemCfg != null && isPositive(itemCfg.initialPrice)) {
            return itemCfg.initialPrice;
        }
        return item != null && isPositive(item.defaultPrice) ? item.defaultPrice : 1.0D;
    }

    private static boolean isPositive(double value) {
        return value > 0.0D && Double.isFinite(value);
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) {
            return 0.0D;
        }
        return Math.min(max, Math.max(min, value));
    }
}
