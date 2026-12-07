package com.oktsas.onekeytosetaserver.futures;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.world.MvWorld;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The only mutable state container of the futures market: six files under
 * {@code <server root>/multiverse/futures/}.
 *
 * <table>
 *   <caption>Files and damage policy</caption>
 *   <tr><td>config.json</td><td>all knobs (see {@link FuturesConfig}); missing -> defaults + write back,
 *       unreadable -> defaults in memory, file never rewritten</td></tr>
 *   <tr><td>market.json</td><td>quotes, official price queue, 30 day history, game day; unreadable ->
 *       {@link #tradingAllowed()} false</td></tr>
 *   <tr><td>positions.json</td><td>open positions + the id counter; unreadable -> trading stops, settlement
 *       still possible for the entries that could be read</td></tr>
 *   <tr><td>stats.json</td><td>today's traded quantity/notional plus the last 7 days; unreadable -> today's
 *       statistics are void, money is unaffected</td></tr>
 *   <tr><td>ledger.json</td><td>debt, liquidation queue, last settled day; unreadable -> trading stops</td></tr>
 *   <tr><td>pool.json</td><td>the physical delivery pool; unreadable -> delivery degrades to cash</td></tr>
 * </table>
 *
 * <p>Every write goes through a {@code .tmp} file, keeps one previous generation as {@code .bak} and is
 * moved with {@link StandardCopyOption#ATOMIC_MOVE}. A file that could not be read is <b>never</b>
 * overwritten until an operator runs {@link #unstick()}.</p>
 */
public final class FuturesStore {

    // ------------------------------------------------------------------ persisted shapes

    public static final class Quote {
        public String itemId;
        public double price;
        public double official;
        public long lastUpdateTick;
    }

    public static final class DayStat {
        public String itemId;
        public double qty;
        public double notional;
    }

    public static final class Ledger {
        /** playerUuid -> outstanding debt. */
        public Map<String, Double> debt = new LinkedHashMap<>();
        /** positionId -> tick at which the liquidation is executed. */
        public Map<Integer, Long> liquidations = new LinkedHashMap<>();
        public int lastSettledDay = -1;
    }

    /** {@code market.json}. */
    static final class MarketFile {
        public int gameDay;
        public List<Quote> quotes = new ArrayList<>();
        public List<Map<String, Double>> officialQueue = new ArrayList<>();
        public Map<String, List<Double>> history = new LinkedHashMap<>();
        /** Last game day already appended to {@code history} per item, so a day is never counted twice. */
        public Map<String, Integer> historyDay = new LinkedHashMap<>();
    }

    /** {@code positions.json}. */
    static final class PositionsFile {
        public int nextId = 1;
        public List<FuturesPosition> positions = new ArrayList<>();
    }

    /** One closed day of statistics inside {@code stats.json}. */
    static final class DayBucket {
        public int day;
        public List<DayStat> stats = new ArrayList<>();
    }

    /** {@code stats.json}. */
    static final class StatsFile {
        public int day = -1;
        public List<DayStat> today = new ArrayList<>();
        public List<DayBucket> days = new ArrayList<>();
    }

    // ------------------------------------------------------------------ state

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /** History shown in the GUI: at most this many daily points. */
    private static final int HISTORY_MAX = 30;
    /** Days of statistics kept around (the official price lags 3 days, so 7 is plenty). */
    private static final int STATS_KEEP_DAYS = 7;

    private static Path root;
    private static Path dirPath;
    private static boolean loaded;

    private static final Map<FuturesItem, Quote> QUOTES = new LinkedHashMap<>();
    private static final List<FuturesPosition> POSITIONS = new ArrayList<>();
    private static final List<DayStat> STATS = new ArrayList<>();
    private static final List<DayBucket> STATS_ARCHIVE = new ArrayList<>();
    private static final Ledger LEDGER = new Ledger();
    private static final Map<String, Integer> POOL = new LinkedHashMap<>();
    private static final Deque<Map<String, Double>> OFFICIAL_QUEUE = new ArrayDeque<>();
    private static final Map<String, List<Double>> HISTORY = new LinkedHashMap<>();
    private static final Map<String, Integer> HISTORY_DAY = new LinkedHashMap<>();

    private static int nextPositionId = 1;
    private static int gameDay;
    /** Game day the {@link #STATS} bucket belongs to; -1 while unknown. */
    private static int statsDay = -1;

    private static boolean marketUnreadable;
    private static boolean positionsUnreadable;
    private static boolean statsUnreadable;
    private static boolean ledgerUnreadable;
    private static boolean poolUnreadable;

    private FuturesStore() {
    }

    // ------------------------------------------------------------------ load

    /**
     * Loads (or reloads) every file. Idempotent: all collections are cleared first, so calling it twice
     * never duplicates a position, a statistic or a quote.
     */
    public static void load(Path serverRoot) {
        if (serverRoot == null) {
            OneKeyToSetAServer.LOGGER.error("[Futures] load called without a server root, nothing to do");
            return;
        }
        root = serverRoot;
        dirPath = serverRoot.resolve(MvWorld.CONFIG_DIR).resolve("futures");
        loaded = true;
        resetMemory();

        FuturesConfig.load(dirPath);
        readMarket();
        readPositions();
        readStats();
        readLedger();
        readPool();
        fillQuoteDefaults();

        // missing files are materialised from the defaults; a file that exists is never touched here
        materialiseMissing();

        OneKeyToSetAServer.LOGGER.info("[Futures] loaded {} quote(s), {} position(s), {} debt(s), {} pool "
                        + "entr(ies), day {}; trading={} delivery={} stats={}",
                QUOTES.size(), POSITIONS.size(), LEDGER.debt.size(), POOL.size(), gameDay, tradingAllowed(),
                deliveryAllowed(), statsReadable());
        if (!tradingAllowed() || !deliveryAllowed() || !statsReadable()) {
            OneKeyToSetAServer.LOGGER.error("[Futures] data is incomplete (market={} positions={} ledger={} "
                            + "pool={} stats={}) - the affected files stay untouched until they are repaired and "
                            + "/futures admin unstick is run",
                    marketUnreadable, positionsUnreadable, ledgerUnreadable, poolUnreadable, statsUnreadable);
        }
    }

    /** {@code <server root>/multiverse/futures}; falls back to the game directory before the first load. */
    public static Path dir() {
        if (dirPath != null) {
            return dirPath;
        }
        return serverRoot().resolve(MvWorld.CONFIG_DIR).resolve("futures");
    }

    /** The server root as handed to {@link #load(Path)} (or the Forge game directory before that). */
    public static Path serverRoot() {
        if (root != null) {
            return root;
        }
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            if (gameDir != null) {
                return gameDir;
            }
        } catch (Throwable ignored) {
            // early boot / unit tests: fall through to the working directory
        }
        return Paths.get(".");
    }

    /** True once {@link #load(Path)} ran; the trade tape ignores trades before that. */
    public static boolean isLoaded() {
        return loaded;
    }

    /** market.json, positions.json and ledger.json are all readable. */
    public static boolean tradingAllowed() {
        return loaded && !marketUnreadable && !positionsUnreadable && !ledgerUnreadable;
    }

    /** pool.json is readable, so a physical delivery can actually hand out goods. */
    public static boolean deliveryAllowed() {
        return loaded && !poolUnreadable;
    }

    /** stats.json is readable (recorded trades are meaningful). */
    public static boolean statsReadable() {
        return loaded && !statsUnreadable;
    }

    // ------------------------------------------------------------------ accessors (mutable on purpose)

    public static Map<FuturesItem, Quote> quotes() {
        return QUOTES;
    }

    public static List<FuturesPosition> positions() {
        return POSITIONS;
    }

    /** Today's traded quantity/notional, one entry per item. */
    public static List<DayStat> stats() {
        return STATS;
    }

    public static Ledger ledger() {
        return LEDGER;
    }

    /** itemId -> amount held by the physical delivery pool. */
    public static Map<String, Integer> pool() {
        return POOL;
    }

    /** Delayed official prices: one map {@code {itemId: price}} per game day. */
    public static Deque<Map<String, Double>> officialQueue() {
        return OFFICIAL_QUEUE;
    }

    /** itemId -> recent daily reference prices (at most 30). */
    public static Map<String, List<Double>> history() {
        return HISTORY;
    }

    /** itemId -> last game day written into {@link #history()}. */
    static Map<String, Integer> historyDay() {
        return HISTORY_DAY;
    }

    /** Last game day the store has seen. */
    public static int gameDay() {
        return gameDay;
    }

    public static void setGameDay(int day) {
        gameDay = Math.max(0, day);
    }

    /** Reserves the next position id and persists the counter. */
    public static int nextPositionId() {
        int id = nextPositionId++;
        savePositions();
        return id;
    }

    /** Game day today's statistics belong to, or -1 while nothing was recorded yet. */
    static int statsDay() {
        return statsDay;
    }

    static void setStatsDay(int day) {
        statsDay = day;
    }

    /** Closed days of statistics, oldest first. */
    static List<DayBucket> statsArchive() {
        return STATS_ARCHIVE;
    }

    // ------------------------------------------------------------------ save

    /** Writes all six files (each one only when its data was readable). */
    public static void saveAll() {
        if (!loaded || dirPath == null) {
            return;
        }
        FuturesConfig.save(dirPath);
        saveQuotes();
        savePositions();
        saveStats();
        saveLedger();
        savePool();
    }

    public static void saveQuotes() {
        if (!ready(marketUnreadable, "market.json")) {
            return;
        }
        MarketFile out = new MarketFile();
        out.gameDay = gameDay;
        out.quotes = new ArrayList<>(QUOTES.values());
        out.officialQueue = new ArrayList<>(OFFICIAL_QUEUE);
        out.history = HISTORY;
        out.historyDay = HISTORY_DAY;
        write("market.json", GSON.toJson(out));
    }

    public static void savePositions() {
        if (!ready(positionsUnreadable, "positions.json")) {
            return;
        }
        PositionsFile out = new PositionsFile();
        out.nextId = nextPositionId;
        out.positions = POSITIONS;
        write("positions.json", GSON.toJson(out));
    }

    public static void saveStats() {
        if (!ready(statsUnreadable, "stats.json")) {
            return;
        }
        StatsFile out = new StatsFile();
        out.day = statsDay;
        out.today = STATS;
        out.days = STATS_ARCHIVE;
        write("stats.json", GSON.toJson(out));
    }

    public static void saveLedger() {
        if (!ready(ledgerUnreadable, "ledger.json")) {
            return;
        }
        write("ledger.json", GSON.toJson(LEDGER));
    }

    public static void savePool() {
        if (!ready(poolUnreadable, "pool.json")) {
            return;
        }
        write("pool.json", GSON.toJson(POOL));
    }

    /** Clears the write locks after the operator repaired the files; also unlocks {@code config.json}. */
    public static void unstick() {
        marketUnreadable = false;
        positionsUnreadable = false;
        statsUnreadable = false;
        ledgerUnreadable = false;
        poolUnreadable = false;
        FuturesConfig.unstick();
        OneKeyToSetAServer.LOGGER.warn("[Futures] write locks cleared by an operator ({}) - make sure the files "
                + "under {} are valid before the next write", "admin unstick", dir());
    }

    /** Resets the in-memory state; the headless self-test uses it so repeated runs start from a known state. */
    public static void clearAllForTest() {
        resetMemory();
        fillQuoteDefaults();
    }

    // ------------------------------------------------------------------ reading

    private static void readMarket() {
        Path file = dirPath.resolve("market.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        MarketFile in;
        try {
            in = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), MarketFile.class);
        } catch (Throwable t) {
            marketUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - no new position will be opened and "
                    + "the file will NOT be overwritten. Fix (or restore) it and restart.", file, t);
            return;
        }
        if (in == null) {
            marketUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - it is left "
                    + "as it is", file);
            return;
        }
        gameDay = Math.max(0, in.gameDay);
        if (in.quotes != null) {
            for (Quote quote : in.quotes) {
                if (quote == null || quote.itemId == null) {
                    continue;
                }
                FuturesItem item = FuturesItem.byItemId(quote.itemId);
                if (item == null) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] {} mentions unknown item '{}', ignored",
                            file.getFileName(), quote.itemId);
                    continue;
                }
                if (!(quote.price > 0.0D) || !Double.isFinite(quote.price)) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] dropping invalid quote for {} (price={})",
                            quote.itemId, quote.price);
                    continue;
                }
                QUOTES.put(item, quote);
            }
        }
        if (in.officialQueue != null) {
            for (Map<String, Double> entry : in.officialQueue) {
                if (entry != null && !entry.isEmpty()) {
                    OFFICIAL_QUEUE.addLast(entry);
                }
            }
        }
        if (in.history != null) {
            for (Map.Entry<String, List<Double>> entry : in.history.entrySet()) {
                FuturesItem item = FuturesItem.byItemId(entry.getKey());
                List<Double> values = entry.getValue();
                if (item == null || values == null) {
                    continue;
                }
                List<Double> cleaned = new ArrayList<>();
                for (Double value : values) {
                    if (value != null && value > 0.0D && Double.isFinite(value)) {
                        cleaned.add(value);
                    }
                }
                trimHead(cleaned, HISTORY_MAX);
                HISTORY.put(item.itemId, cleaned);
            }
        }
        if (in.historyDay != null) {
            for (Map.Entry<String, Integer> entry : in.historyDay.entrySet()) {
                FuturesItem item = FuturesItem.byItemId(entry.getKey());
                if (item != null && entry.getValue() != null) {
                    HISTORY_DAY.put(item.itemId, entry.getValue());
                }
            }
        }
    }

    private static void readPositions() {
        Path file = dirPath.resolve("positions.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        PositionsFile in;
        try {
            in = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), PositionsFile.class);
        } catch (Throwable t) {
            positionsUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - trading is disabled, the file will NOT "
                    + "be overwritten. Fix (or restore) it and restart.", file, t);
            return;
        }
        if (in == null) {
            positionsUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - trading is "
                    + "disabled and the file is left as it is", file);
            return;
        }
        nextPositionId = Math.max(1, in.nextId);
        if (in.positions != null) {
            for (FuturesPosition position : in.positions) {
                String problem = problemOf(position);
                if (problem != null) {
                    positionsUnreadable = true;
                    OneKeyToSetAServer.LOGGER.error("[Futures] ignoring a broken position in {}: {} - trading is "
                            + "disabled so nothing new can be written over the file", file, problem);
                    continue;
                }
                normalize(position);
                POSITIONS.add(position);
                nextPositionId = Math.max(nextPositionId, position.id + 1);
            }
        }
    }

    private static void readStats() {
        Path file = dirPath.resolve("stats.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        StatsFile in;
        try {
            in = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), StatsFile.class);
        } catch (Throwable t) {
            statsUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - today's traded volume is void (money "
                    + "and positions are unaffected); the file will not be overwritten", file, t);
            return;
        }
        if (in == null) {
            statsUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - today's "
                    + "traded volume is void", file);
            return;
        }
        statsDay = in.day;
        if (in.today != null) {
            addValidStats(STATS, in.today);
        }
        if (in.days != null) {
            for (DayBucket bucket : in.days) {
                if (bucket == null || bucket.stats == null) {
                    continue;
                }
                DayBucket cleaned = new DayBucket();
                cleaned.day = bucket.day;
                addValidStats(cleaned.stats, bucket.stats);
                if (!cleaned.stats.isEmpty()) {
                    STATS_ARCHIVE.add(cleaned);
                }
            }
            STATS_ARCHIVE.sort((a, b) -> Integer.compare(a.day, b.day));
            while (STATS_ARCHIVE.size() > STATS_KEEP_DAYS) {
                STATS_ARCHIVE.remove(0);
            }
        }
    }

    private static void readLedger() {
        Path file = dirPath.resolve("ledger.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        Ledger in;
        try {
            in = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Ledger.class);
        } catch (Throwable t) {
            ledgerUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - trading is disabled, the file will NOT "
                    + "be overwritten. Fix (or restore) it and restart.", file, t);
            return;
        }
        if (in == null) {
            ledgerUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - trading is "
                    + "disabled and the file is left as it is", file);
            return;
        }
        LEDGER.lastSettledDay = in.lastSettledDay;
        if (in.debt != null) {
            for (Map.Entry<String, Double> entry : in.debt.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                if (entry.getValue() > 0.0D && Double.isFinite(entry.getValue())) {
                    LEDGER.debt.put(entry.getKey(), entry.getValue());
                }
            }
        }
        if (in.liquidations != null) {
            for (Map.Entry<Integer, Long> entry : in.liquidations.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    LEDGER.liquidations.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static void readPool() {
        Path file = dirPath.resolve("pool.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<String, Integer> in;
        try {
            in = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, Integer>>() {
                    }.getType());
        } catch (Throwable t) {
            poolUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - physical delivery degrades to cash "
                    + "payout and the file will NOT be overwritten", file, t);
            return;
        }
        if (in == null) {
            poolUnreadable = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - physical "
                    + "delivery degrades to cash payout", file);
            return;
        }
        for (Map.Entry<String, Integer> entry : in.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                continue;
            }
            int amount = entry.getValue();
            if (amount > 0) {
                POOL.put(entry.getKey().toLowerCase(Locale.ROOT), amount);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Writes a default copy of every file that does not exist yet (missing -> defaults + write back). */
    private static void materialiseMissing() {
        if (!Files.isRegularFile(dirPath.resolve("market.json"))) {
            saveQuotes();
        }
        if (!Files.isRegularFile(dirPath.resolve("positions.json"))) {
            savePositions();
        }
        if (!Files.isRegularFile(dirPath.resolve("stats.json"))) {
            saveStats();
        }
        if (!Files.isRegularFile(dirPath.resolve("ledger.json"))) {
            saveLedger();
        }
        if (!Files.isRegularFile(dirPath.resolve("pool.json"))) {
            savePool();
        }
    }

    /** Defaults for every enum constant the market file did not cover. */
    private static void fillQuoteDefaults() {
        for (FuturesItem item : FuturesItem.values()) {
            Quote quote = QUOTES.get(item);
            if (quote == null) {
                quote = new Quote();
                quote.itemId = item.itemId;
                quote.price = FuturesConfig.get().forItem(item).initialPrice;
                quote.official = quote.price;
                quote.lastUpdateTick = 0L;
                QUOTES.put(item, quote);
                continue;
            }
            quote.itemId = item.itemId;
            if (!(quote.price > 0.0D) || !Double.isFinite(quote.price)) {
                quote.price = FuturesConfig.get().forItem(item).initialPrice;
            }
            if (!(quote.official > 0.0D) || !Double.isFinite(quote.official)) {
                quote.official = quote.price;
            }
            quote.price = FuturesConfig.get().clampPrice(item, quote.price);
            quote.official = FuturesConfig.get().clampPrice(item, quote.official);
        }
    }

    private static void resetMemory() {
        QUOTES.clear();
        POSITIONS.clear();
        STATS.clear();
        STATS_ARCHIVE.clear();
        LEDGER.debt.clear();
        LEDGER.liquidations.clear();
        LEDGER.lastSettledDay = -1;
        POOL.clear();
        OFFICIAL_QUEUE.clear();
        HISTORY.clear();
        HISTORY_DAY.clear();
        nextPositionId = 1;
        gameDay = 0;
        statsDay = -1;
        marketUnreadable = false;
        positionsUnreadable = false;
        statsUnreadable = false;
        ledgerUnreadable = false;
        poolUnreadable = false;
    }

    /** Why a stored position cannot be trusted, or null when it is fine. */
    private static String problemOf(FuturesPosition position) {
        if (position == null) {
            return "empty entry";
        }
        if (position.id <= 0) {
            return "id=" + position.id;
        }
        if (position.playerId == null || position.playerId.isBlank()) {
            return "id=" + position.id + " has no player";
        }
        if (FuturesItem.byItemId(position.itemId) == null) {
            return "id=" + position.id + " has unknown item '" + position.itemId + "'";
        }
        if (position.lots <= 0) {
            return "id=" + position.id + " has lots=" + position.lots;
        }
        if (!(position.entryPrice > 0.0D) || !Double.isFinite(position.entryPrice)) {
            return "id=" + position.id + " has entryPrice=" + position.entryPrice;
        }
        if (!(position.margin >= 0.0D) || !Double.isFinite(position.margin)) {
            return "id=" + position.id + " has margin=" + position.margin;
        }
        if (position.leverage < 1) {
            return "id=" + position.id + " has leverage=" + position.leverage;
        }
        return null;
    }

    private static void normalize(FuturesPosition position) {
        if (position.playerName == null) {
            position.playerName = "";
        }
        position.itemId = FuturesItem.byItemId(position.itemId).itemId;
        position.side = position.sideEnum().name();
        position.mode = position.modeEnum().name();
    }

    private static void addValidStats(List<DayStat> target, List<DayStat> source) {
        for (DayStat stat : source) {
            if (stat == null || FuturesItem.byItemId(stat.itemId) == null) {
                continue;
            }
            if (!(stat.qty > 0.0D) || !(stat.notional > 0.0D)) {
                continue;
            }
            DayStat copy = new DayStat();
            copy.itemId = FuturesItem.byItemId(stat.itemId).itemId;
            copy.qty = stat.qty;
            copy.notional = stat.notional;
            target.add(copy);
        }
    }

    private static void trimHead(List<Double> list, int max) {
        while (list.size() > max) {
            list.remove(0);
        }
    }

    /** Common guard: the store must be loaded and the target file must not be locked. */
    private static boolean ready(boolean locked, String name) {
        if (!loaded || dirPath == null) {
            return false;
        }
        if (locked) {
            OneKeyToSetAServer.LOGGER.error("[Futures] refusing to write {}: the copy on disk could not be read "
                    + "and may be the only one. Repair it and run /futures admin unstick.", name);
            return false;
        }
        return true;
    }

    private static void write(String name, String json) {
        Path target = dirPath.resolve(name);
        Path tmp = dirPath.resolve(name + ".tmp");
        try {
            Files.createDirectories(dirPath);
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            if (Files.isRegularFile(target)) {
                try {
                    Files.copy(target, dirPath.resolve(name + ".bak"), StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] could not keep a backup of {}", target, t);
                }
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] could not write {}", target, t);
            try {
                Files.deleteIfExists(tmp);
            } catch (Throwable ignored) {
                // nothing else to do
            }
        }
    }
}
