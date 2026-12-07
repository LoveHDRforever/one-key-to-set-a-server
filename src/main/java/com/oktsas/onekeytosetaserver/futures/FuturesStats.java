package com.oktsas.onekeytosetaserver.futures;

import java.util.ArrayList;
import java.util.List;

/**
 * Trade tape and daily aggregation used by the official price (VWAP behind an {@code officialLagDays}
 * delay).
 *
 * <p>Two call sites feed it: {@code ShopManager.buy/sell} and {@code MarketManager.buy}. Anything that is not
 * one of the six {@link FuturesItem} commodities is ignored, so the price of iron is not moved by trading
 * dirt. Statistics are aggregated per game day; {@link #rollDay(int)} closes the current bucket, keeps the
 * day's VWAP in {@link FuturesStore#history()} and clears today's numbers.</p>
 *
 * <p>A damaged {@code stats.json} only voids statistics - it never touches money or positions.</p>
 */
public final class FuturesStats {

    private FuturesStats() {
    }

    /**
     * Records one executed trade. {@code unitPrice} is the price of <b>one</b> item (not the whole stack),
     * {@code qty} the number of items traded.
     *
     * <p>Called from the success branch of the shop and the free market, after the money and the items have
     * moved. It never throws: a broken store simply means the trade is not counted.</p>
     */
    public static void recordTrade(String itemId, double unitPrice, int qty) {
        try {
            if (itemId == null || itemId.isBlank() || qty <= 0) {
                return;
            }
            if (!(unitPrice > 0.0D) || !Double.isFinite(unitPrice)) {
                return;
            }
            FuturesItem item = FuturesItem.byItemId(itemId);
            if (item == null) {
                return;         // six commodities only: the tape must not be moved by unrelated items
            }
            if (!FuturesStore.statsReadable()) {
                return;         // stats.json is unreadable: the day's statistics are void, money is not affected
            }
            int today = FuturesStore.gameDay();
            int bucket = FuturesStore.statsDay();
            if (bucket >= 0 && bucket < today) {
                rollDay(today);     // the day changed without a settlement: close the old bucket first
            } else if (bucket < 0) {
                FuturesStore.setStatsDay(today);
            }
            FuturesStore.DayStat stat = find(FuturesStore.stats(), item);
            if (stat == null) {
                stat = new FuturesStore.DayStat();
                stat.itemId = item.itemId;
                FuturesStore.stats().add(stat);
            }
            stat.qty += qty;
            stat.notional += unitPrice * (double) qty;
            // 同一笔成交也喂给 K 线成交量（图表用，与 VWAP 互不影响）
            FuturesChart.onTrade(item, qty);
            FuturesStore.saveStats();
        } catch (Throwable t) {
            // a statistic is never worth breaking a completed trade over
            com.oktsas.onekeytosetaserver.OneKeyToSetAServer.LOGGER.error(
                    "[Futures] could not record a trade of {} ({} x {})", itemId, qty, unitPrice, t);
        }
    }

    /** VWAP of one item on one game day, or -1 when nothing was traded that day. */
    public static double vwap(FuturesItem item, int gameDay) {
        if (item == null) {
            return -1.0D;
        }
        if (gameDay == FuturesStore.statsDay()) {
            return vwapOf(FuturesStore.stats(), item);
        }
        for (FuturesStore.DayBucket bucket : FuturesStore.statsArchive()) {
            if (bucket.day == gameDay) {
                return vwapOf(bucket.stats, item);
            }
        }
        return -1.0D;
    }

    /** VWAP of the bucket that is still open, or -1 when nothing was traded yet. */
    public static double todaysVwap(FuturesItem item) {
        if (item == null) {
            return -1.0D;
        }
        return vwapOf(FuturesStore.stats(), item);
    }

    /**
     * Closes the current statistics bucket and starts {@code newDay}.
     *
     * <p>The closed bucket is archived under its own day number (at most 7 days are kept) and every item
     * that actually traded that day gets its VWAP appended to {@link FuturesStore#history()} (at most 30
     * points). Calling it again with the same day is a no-op, so a retried settlement cannot count a day
     * twice.</p>
     */
    public static void rollDay(int newDay) {
        if (newDay < 0) {
            newDay = 0;
        }
        int closingDay = FuturesStore.statsDay();
        if (closingDay < 0) {
            FuturesStore.setStatsDay(newDay);
            FuturesStore.saveStats();
            return;
        }
        if (closingDay >= newDay) {
            return;         // already rolled for this day (or the clock went backwards): never archive twice
        }
        List<FuturesStore.DayStat> today = FuturesStore.stats();
        List<FuturesStore.DayStat> closed = new ArrayList<>(today);
        if (!closed.isEmpty()) {
            FuturesStore.DayBucket bucket = new FuturesStore.DayBucket();
            bucket.day = closingDay;
            bucket.stats.addAll(closed);
            FuturesStore.statsArchive().add(bucket);
        }
        today.clear();
        for (FuturesItem item : FuturesItem.values()) {
            double vwap = vwapOf(closed, item);
            if (vwap > 0.0D) {
                appendHistory(item, closingDay, vwap);
            }
        }
        while (FuturesStore.statsArchive().size() > 7) {
            FuturesStore.statsArchive().remove(0);
        }
        FuturesStore.setStatsDay(newDay);
        FuturesStore.saveStats();
        FuturesStore.saveQuotes();      // the day's VWAP lives in market.json's history
    }

    // ------------------------------------------------------------------ helpers

    private static FuturesStore.DayStat find(List<FuturesStore.DayStat> list, FuturesItem item) {
        for (FuturesStore.DayStat stat : list) {
            if (stat != null && stat.itemId != null && stat.itemId.equalsIgnoreCase(item.itemId)) {
                return stat;
            }
        }
        return null;
    }

    private static double vwapOf(List<FuturesStore.DayStat> list, FuturesItem item) {
        if (list == null) {
            return -1.0D;
        }
        for (FuturesStore.DayStat stat : list) {
            if (stat == null || stat.itemId == null || !stat.itemId.equalsIgnoreCase(item.itemId)) {
                continue;
            }
            if (stat.qty <= 0.0D || stat.notional <= 0.0D) {
                return -1.0D;
            }
            return stat.notional / stat.qty;
        }
        return -1.0D;
    }

    /** One point per game day: a day already present is never appended twice. */
    private static void appendHistory(FuturesItem item, int day, double price) {
        Integer last = FuturesStore.historyDay().get(item.itemId);
        if (last != null && last >= day) {
            return;
        }
        List<Double> history = FuturesStore.history()
                .computeIfAbsent(item.itemId, key -> new ArrayList<>());
        history.add(price);
        while (history.size() > 30) {
            history.remove(0);
        }
        FuturesStore.historyDay().put(item.itemId, day);
    }
}
