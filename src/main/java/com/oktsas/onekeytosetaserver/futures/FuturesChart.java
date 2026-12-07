package com.oktsas.onekeytosetaserver.futures;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * 服务端蜡烛数据管线：把 {@link FuturesMarket#quote(FuturesItem)} 的采样聚合成 5s/1m/5m/1d 四档蜡烛，
 * 每个标的每个周期保留最近 {@link #CAPACITY} 根，落盘到 {@code <主世界>/multiverse/futures/candles-<itemKey>.json}。
 *
 * <p>采样节流：{@link #tick(MinecraftServer)} 每 tick 调用，内部每 {@value #SAMPLE_TICKS} tick 取一个样本；
 * 桶边界用绝对游戏时间 {@code overworld.getGameTime()}，桶起点 = {@code t - t % period.ticks}。
 * D1 的桶因此从游戏时间 0 起算的 24000 tick 整数倍切分（与 {@code dayTime / 24000} 对齐；结算在 22000，
 * 两者不是同一个时间点，命令行输出不必为此调整）。</p>
 *
 * <p>所有公开方法都不抛异常：入参非法或磁盘出错只写日志（前缀 {@code [Futures][Chart]}），tick 不受影响。
 * 读盘损坏的标的会被标记，写盘时跳过它，绝不覆盖可能唯一的那份文件。</p>
 */
public final class FuturesChart {

    private static final String PREFIX = "[Futures][Chart]";

    /** 采样间隔（tick）。5s 蜡烛 = 100 tick = 5 个样本。 */
    private static final int SAMPLE_TICKS = 20;
    /** 落盘间隔（tick）。 */
    private static final long SAVE_TICKS = 6000L;

    public enum Period {
        S5("5s", "5 秒", 100),
        M1("1m", "1 分钟", 1200),
        M5("5m", "5 分钟", 6000),
        D1("1d", "1 天", 24000);

        /** 协议与存档用的短 id（5s/1m/5m/1d）。 */
        public final String id;
        /** 面向普通玩家的中文标签，界面与提示里只显示这个。 */
        public final String label;
        public final int ticks;

        Period(String id, String label, int ticks) {
            this.id = id;
            this.label = label;
            this.ticks = ticks;
        }

        /** 忽略大小写；接受 id 与中文别名（5 秒 / 1 分钟 / 5 分钟 / 1 天）；未知返回 null。 */
        public static Period byId(String id) {
            if (id == null) {
                return null;
            }
            String key = id.trim().replace(" ", "");
            if (key.isEmpty()) {
                return null;
            }
            for (Period p : values()) {
                if (p.id.equalsIgnoreCase(key) || p.label.replace(" ", "").equals(key)) {
                    return p;
                }
            }
            // 常见口语写法
            return switch (key) {
                case "5秒", "5秒钟", "五秒" -> S5;
                case "1分", "1分钟", "一分钟" -> M1;
                case "5分", "5分钟", "五分钟" -> M5;
                case "1日", "1天", "一天", "一日" -> D1;
                default -> null;
            };
        }
    }

    /** 一根蜡烛；字段名即 JSON 键名。 */
    public static final class Candle {
        public long t;
        public double o, h, l, c, v;

        public Candle() {
        }

        Candle(long t, double o, double h, double l, double c, double v) {
            this.t = t;
            this.o = o;
            this.h = h;
            this.l = l;
            this.c = c;
            this.v = v;
        }
    }

    /** 环形缓冲容量（每标的每周期）。 */
    public static final int CAPACITY = 200;
    /** 一页 60 根。 */
    public static final int PAGE_SIZE = 60;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** 磁盘结构：{@code {"item":"...","periods":{"5s":[...]}}}。 */
    private static final class ChartFile {
        String item;
        Map<String, List<Candle>> periods = new LinkedHashMap<>();
    }

    /** 当前未收盘的桶。 */
    private static final class Bucket {
        long t;
        boolean open;
        double o, h, l, c, v;

        void begin(long start, double price) {
            this.t = start;
            this.open = true;
            this.o = price;
            this.h = price;
            this.l = price;
            this.c = price;
            this.v = 0.0D;
        }
    }

    private static final Map<FuturesItem, EnumMap<Period, Deque<Candle>>> CLOSED = new LinkedHashMap<>();
    private static final Map<FuturesItem, EnumMap<Period, Bucket>> OPEN = new LinkedHashMap<>();
    private static final Set<FuturesItem> UNREADABLE = new HashSet<>();

    private static Path dirPath;
    private static boolean bootstrapped;
    private static long lastSampleTick = -1L;
    private static long lastSaveTick = -1L;

    private FuturesChart() {
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 读盘；幂等。世界目录变了（单机换存档）会重新加载。损坏的标的只记日志并保持空白，原文件不动。
     */
    public static void bootstrap(MinecraftServer server) {
        try {
            Path d = dir(server);
            if (bootstrapped && d.equals(dirPath)) {
                return;
            }
            CLOSED.clear();
            OPEN.clear();
            UNREADABLE.clear();
            lastSampleTick = -1L;
            lastSaveTick = -1L;
            dirPath = d;
            bootstrapped = true;

            if (!Files.isDirectory(d)) {
                OneKeyToSetAServer.LOGGER.info("{} 蜡烛目录尚不存在，按空数据处理：{}", PREFIX, d);
                return;
            }
            int loaded = 0;
            for (FuturesItem item : FuturesItem.values()) {
                if (loadItem(d, item)) {
                    loaded++;
                }
            }
            OneKeyToSetAServer.LOGGER.info("{} 已加载 {}/{} 个标的的蜡烛，目录 {}", PREFIX, loaded,
                    FuturesItem.values().length, d);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} bootstrap 失败，蜡烛数据按空处理（不影响交易）", PREFIX, t);
        }
    }

    /** 落盘并允许下一次 bootstrap 重新加载。 */
    public static void shutdown() {
        try {
            saveAll();
            bootstrapped = false;
            OneKeyToSetAServer.LOGGER.info("{} 已落盘并停止采样", PREFIX);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} shutdown 落盘失败", PREFIX, t);
        }
    }

    /** 每 tick 调用；内部每 20 tick 采样一次。 */
    public static void tick(MinecraftServer server) {
        try {
            if (server == null || !bootstrapped) {
                return;
            }
            long now = server.overworld() == null ? -1L : server.overworld().getGameTime();
            if (now < 0L) {
                return;
            }
            if (lastSampleTick >= 0L && now >= lastSampleTick && now - lastSampleTick < SAMPLE_TICKS) {
                return;
            }
            lastSampleTick = now;
            sample(now);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} tick 采样异常（已忽略）", PREFIX, t);
        }
    }

    /** 成交量喂入：累加到四个周期的当前桶。 */
    public static void onTrade(FuturesItem item, int qty) {
        if (item == null || qty <= 0) {
            return;
        }
        try {
            EnumMap<Period, Bucket> buckets = OPEN.get(item);
            if (buckets == null) {
                return;
            }
            for (Bucket bucket : buckets.values()) {
                if (bucket != null && bucket.open) {
                    bucket.v += qty;
                }
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} onTrade 异常（已忽略）", PREFIX, t);
        }
    }

    // ------------------------------------------------------------------ 查询

    /** 已收盘蜡烛，旧→新，最多 {@link #CAPACITY} 根。 */
    public static List<Candle> candles(FuturesItem item, Period period) {
        if (item == null || period == null) {
            return Collections.emptyList();
        }
        try {
            Deque<Candle> deque = deque(item, period, false);
            if (deque == null || deque.isEmpty()) {
                return Collections.emptyList();
            }
            List<Candle> out = new ArrayList<>(deque.size());
            for (Candle c : deque) {
                out.add(copyOf(c));
            }
            return out;
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} candles 异常（返回空）", PREFIX, t);
            return Collections.emptyList();
        }
    }

    /** 总页数；无数据为 0。 */
    public static int pageCount(FuturesItem item, Period period) {
        try {
            int n = candles(item, period).size();
            return n <= 0 ? 0 : (n + PAGE_SIZE - 1) / PAGE_SIZE;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** page 0 = 最新一页；返回旧→新切片，不足一页时返回实际根数；页码越界返回空表。 */
    public static List<Candle> page(FuturesItem item, Period period, int page) {
        try {
            List<Candle> all = candles(item, period);
            if (all.isEmpty() || page < 0) {
                return Collections.emptyList();
            }
            int total = (all.size() + PAGE_SIZE - 1) / PAGE_SIZE;
            if (page >= total) {
                return Collections.emptyList();
            }
            int end = all.size() - page * PAGE_SIZE;
            int start = Math.max(0, end - PAGE_SIZE);
            if (end <= start) {
                return Collections.emptyList();
            }
            return new ArrayList<>(all.subList(start, end));
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} page 异常（返回空）", PREFIX, t);
            return Collections.emptyList();
        }
    }

    // ------------------------------------------------------------------ 落盘

    /** 每 {@value #SAVE_TICKS} tick 全量落盘一次；首次调用只记时，避免刚启动就刷空文件。 */
    public static void saveIfDue(long serverTick) {
        try {
            if (!bootstrapped || dirPath == null) {
                return;
            }
            if (lastSaveTick < 0L) {
                lastSaveTick = serverTick;
                return;
            }
            if (serverTick >= lastSaveTick && serverTick - lastSaveTick < SAVE_TICKS) {
                return;
            }
            lastSaveTick = serverTick;
            saveAll();
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} saveIfDue 落盘失败", PREFIX, t);
        }
    }

    /** {@code <主世界>/multiverse/futures}；拿不到服务器时退回相对路径（调用方仍可安全使用）。 */
    public static Path dir(MinecraftServer server) {
        if (server == null) {
            return Paths.get("multiverse", "futures");
        }
        try {
            return server.getWorldPath(LevelResource.ROOT).resolve("multiverse").resolve("futures");
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.warn("{} 无法解析主世界路径，退回相对路径", PREFIX, t);
            return Paths.get("multiverse", "futures");
        }
    }

    private static void saveAll() {
        if (!bootstrapped || dirPath == null) {
            return;
        }
        int written = 0;
        for (FuturesItem item : FuturesItem.values()) {
            if (saveItem(dirPath, item)) {
                written++;
            }
        }
        if (written > 0) {
            OneKeyToSetAServer.LOGGER.info("{} 已落盘 {} 个标的的蜡烛到 {}", PREFIX, written, dirPath);
        }
    }

    private static boolean saveItem(Path dir, FuturesItem item) {
        if (item == null || UNREADABLE.contains(item)) {
            return false;
        }
        ChartFile file = new ChartFile();
        file.item = item.itemId;
        boolean any = false;
        for (Period p : Period.values()) {
            List<Candle> list = new ArrayList<>();
            Deque<Candle> deque = deque(item, p, false);
            if (deque != null) {
                for (Candle c : deque) {
                    list.add(copyOf(c));
                }
            }
            any |= !list.isEmpty();
            file.periods.put(p.id, list);
        }
        if (!any) {
            return false;
        }
        write(dir.resolve(fileName(item)), GSON.toJson(file));
        return true;
    }

    private static void write(Path target, String json) {
        Path parent = target.getParent();
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Path bak = target.resolveSibling(target.getFileName() + ".bak");
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            if (Files.isRegularFile(target)) {
                try {
                    Files.copy(target, bak, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("{} 无法保留备份 {}", PREFIX, target, t);
                }
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} 写入失败 {}", PREFIX, target, t);
            try {
                Files.deleteIfExists(tmp);
            } catch (Throwable ignored) {
                // 没有别的办法
            }
        }
    }

    // ------------------------------------------------------------------ 读盘

    private static boolean loadItem(Path dir, FuturesItem item) {
        Path file = dir.resolve(fileName(item));
        if (!Files.isRegularFile(file)) {
            return false;
        }
        ChartFile in;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            in = GSON.fromJson(raw, ChartFile.class);
        } catch (Throwable t) {
            UNREADABLE.add(item);
            OneKeyToSetAServer.LOGGER.warn("{} 无法读取 {}，该标的蜡烛按空处理，且不会覆盖原文件",
                    PREFIX, file, t);
            return false;
        }
        if (in == null) {
            UNREADABLE.add(item);
            OneKeyToSetAServer.LOGGER.warn("{} {} 不是有效的 JSON 对象（空/被截断？），按空处理且不覆盖", PREFIX, file);
            return false;
        }
        int total = 0;
        if (in.periods != null) {
            for (Map.Entry<String, List<Candle>> entry : in.periods.entrySet()) {
                Period p = Period.byId(entry.getKey());
                if (p == null) {
                    OneKeyToSetAServer.LOGGER.warn("{} {} 里有未知周期 '{}'，已忽略", PREFIX, file, entry.getKey());
                    continue;
                }
                total += restore(item, p, entry.getValue());
            }
        }
        if (total > 0) {
            OneKeyToSetAServer.LOGGER.info("{} {} 恢复 {} 根蜡烛", PREFIX, item.itemId, total);
        }
        return total > 0;
    }

    private static int restore(FuturesItem item, Period period, List<Candle> source) {
        if (source == null || source.isEmpty()) {
            return 0;
        }
        List<Candle> valid = new ArrayList<>(source.size());
        for (Candle c : source) {
            if (c == null) {
                continue;
            }
            if (!isPositive(c.o) || !isPositive(c.h) || !isPositive(c.l) || !isPositive(c.c)) {
                continue;
            }
            if (!Double.isFinite(c.v) || c.v < 0.0D) {
                c.v = 0.0D;
            }
            valid.add(new Candle(c.t, c.o, c.h, c.l, c.c, c.v));
        }
        if (valid.isEmpty()) {
            return 0;
        }
        Deque<Candle> deque = deque(item, period, true);
        for (Candle c : valid) {
            deque.addLast(c);
        }
        while (deque.size() > CAPACITY) {
            deque.removeFirst();
        }
        return valid.size();
    }

    // ------------------------------------------------------------------ 采样

    private static void sample(long now) {
        for (FuturesItem item : FuturesItem.values()) {
            double price;
            try {
                price = FuturesMarket.quote(item);
            } catch (Throwable t) {
                continue;
            }
            if (!isPositive(price)) {
                continue;
            }
            for (Period p : Period.values()) {
                try {
                    long start = now - Math.floorMod(now, (long) p.ticks);
                    Bucket bucket = bucket(item, p, true);
                    if (bucket.open && bucket.t < start) {
                        close(item, p, bucket);
                        bucket.begin(start, price);
                    } else if (bucket.open && bucket.t > start) {
                        // 时钟回退（重启/换存档）：丢掉旧桶，重新开始，不产生时间倒流的蜡烛
                        bucket.begin(start, price);
                    } else if (!bucket.open) {
                        bucket.begin(start, price);
                    } else {
                        bucket.h = Math.max(bucket.h, price);
                        bucket.l = Math.min(bucket.l, price);
                        bucket.c = price;
                    }
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.error("{} {} 的 {} 采样异常（已忽略）", PREFIX, item.itemId, p.id, t);
                }
            }
        }
    }

    private static void close(FuturesItem item, Period period, Bucket bucket) {
        if (!isPositive(bucket.o) || !isPositive(bucket.h) || !isPositive(bucket.l) || !isPositive(bucket.c)) {
            return;
        }
        double v = Double.isFinite(bucket.v) && bucket.v > 0.0D ? bucket.v : 0.0D;
        Deque<Candle> deque = deque(item, period, true);
        deque.addLast(new Candle(bucket.t, bucket.o, bucket.h, bucket.l, bucket.c, v));
        while (deque.size() > CAPACITY) {
            deque.removeFirst();
        }
    }

    // ------------------------------------------------------------------ 内部工具

    private static Deque<Candle> deque(FuturesItem item, Period period, boolean create) {
        EnumMap<Period, Deque<Candle>> map = CLOSED.get(item);
        if (map == null) {
            if (!create) {
                return null;
            }
            map = new EnumMap<>(Period.class);
            CLOSED.put(item, map);
        }
        Deque<Candle> deque = map.get(period);
        if (deque == null && create) {
            deque = new ArrayDeque<>();
            map.put(period, deque);
        }
        return deque;
    }

    private static Bucket bucket(FuturesItem item, Period period, boolean create) {
        EnumMap<Period, Bucket> map = OPEN.get(item);
        if (map == null) {
            if (!create) {
                return null;
            }
            map = new EnumMap<>(Period.class);
            OPEN.put(item, map);
        }
        Bucket bucket = map.get(period);
        if (bucket == null && create) {
            bucket = new Bucket();
            map.put(period, bucket);
        }
        return bucket;
    }

    private static String fileName(FuturesItem item) {
        return "candles-" + item.itemId.replace(':', '_') + ".json";
    }

    private static Candle copyOf(Candle c) {
        return c == null ? null : new Candle(c.t, c.o, c.h, c.l, c.c, c.v);
    }

    private static boolean isPositive(double value) {
        return value > 0.0D && Double.isFinite(value);
    }
}
