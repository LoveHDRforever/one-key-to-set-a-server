package com.oktsas.onekeytosetaserver.futures;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code <server root>/multiverse/futures/config.json} - every knob of the futures market.
 *
 * <p>Damage policy (A level, same as {@code market/config.json}): a missing file is materialised from the
 * defaults so the operator has something to edit; a file that cannot be parsed is <b>never</b>
 * overwritten - the defaults are used in memory and the alarm is logged, so a hand written file with a
 * typo can be fixed without losing it.</p>
 */
public final class FuturesConfig {

    /** One tradable commodity. Values left at 0 are filled from {@link FuturesItem}. */
    public static final class ItemCfg {
        public String id;
        public double initialPrice;
        public double vol;
        public double theta;
    }

    public List<ItemCfg> items = new ArrayList<>();
    public double floorRatio = 0.10D;
    public double ceilRatio = 10.0D;
    public int officialLagDays = 3;
    public double recycleRatio = 0.80D;
    public double wOfficial = 0.70D;
    public double wMarket = 0.30D;
    public int quoteIntervalTicks = 100;
    public double slipK = 0.002D;
    public int depth = 200;
    public double maxSlip = 0.25D;
    public int defaultTermDays = 7;
    public int settlementHour = 4;
    public double feeRate = 0.08D;
    public boolean feeOnOpen = true;
    public boolean feeOnClose = true;
    public boolean feeOnDelivery = true;
    /** 0 = no cap (the engine clamps to 100000). */
    public int maxLeverage = 0;
    /**
     * Maintenance margin as a fraction of notional. Kept at 0.5% so that leverage up to ~200x still has a
     * non-degenerate liquidation price; a higher value makes any position liquidated the moment it opens.
     */
    public double maintenanceRate = 0.005D;
    public int liquidationDelayTicks = 6000;
    public int liquidationJitterTicks = 3600;
    public double physicalPenaltyRate = 1.2D;
    /** Where a physical short is confiscated from: inventory / mailbox / enderchest. */
    public List<String> confiscateSources = new ArrayList<>(List.of("inventory", "mailbox", "enderchest"));
    public boolean enablePhysicalDelivery = true;
    public boolean enableLiquidationBroadcast = true;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static FuturesConfig active = new FuturesConfig();
    private static Path file;
    /** True when the file on disk could not be read: it is the only copy, so it is never rewritten. */
    private static boolean locked;

    public FuturesConfig() {
        for (FuturesItem item : FuturesItem.values()) {
            ItemCfg cfg = new ItemCfg();
            cfg.id = item.itemId;
            cfg.initialPrice = item.defaultPrice;
            cfg.vol = item.defaultVol;
            cfg.theta = item.defaultTheta;
            items.add(cfg);
        }
    }

    /** The live instance. Treat it as read-only; the engine never mutates it. */
    public static FuturesConfig get() {
        return active;
    }

    /**
     * Reads {@code <dir>/config.json}. Missing -> defaults written back; unreadable -> defaults in memory,
     * file untouched and a loud error (the next save is refused until {@link #unstick()}).
     */
    public static void load(Path dir) {
        file = dir == null ? null : dir.resolve("config.json");
        locked = false;
        if (file == null) {
            active = new FuturesConfig();
            return;
        }
        if (!Files.isRegularFile(file)) {
            active = new FuturesConfig();
            active.clamp();
            active.fillMissingItems();
            save(dir);
            OneKeyToSetAServer.LOGGER.info("[Futures] {} was missing, wrote the built-in defaults", file);
            return;
        }
        FuturesConfig loaded;
        try {
            loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), FuturesConfig.class);
        } catch (Throwable t) {
            locked = true;
            active = new FuturesConfig();
            active.clamp();
            active.fillMissingItems();
            OneKeyToSetAServer.LOGGER.error("[Futures] could not read {} - running on the built-in defaults "
                    + "and leaving the file untouched. Fix it and run /futures admin reload.", file, t);
            return;
        }
        if (loaded == null) {
            locked = true;
            active = new FuturesConfig();
            active.clamp();
            active.fillMissingItems();
            OneKeyToSetAServer.LOGGER.error("[Futures] {} holds no JSON object (empty or truncated?) - it is "
                    + "left as it is and the built-in defaults are used", file);
            return;
        }
        active = loaded;
        active.clamp();
        active.fillMissingItems();
    }

    /** Writes {@code <dir>/config.json} unless it could not be read at load time. */
    public static void save(Path dir) {
        if (locked) {
            OneKeyToSetAServer.LOGGER.error("[Futures] refusing to write {}: the file on disk could not be read "
                    + "and may be the only copy", file);
            return;
        }
        Path target = dir == null ? file : dir.resolve("config.json");
        if (target == null) {
            return;
        }
        write(target, GSON.toJson(active));
    }

    /** The parameters for one commodity, with the enum defaults merged in. Always returns a fresh object. */
    public static ItemCfg forItem(FuturesItem item) {
        ItemCfg merged = new ItemCfg();
        if (item == null) {
            return merged;
        }
        merged.id = item.itemId;
        merged.initialPrice = item.defaultPrice;
        merged.vol = item.defaultVol;
        merged.theta = item.defaultTheta;
        for (ItemCfg cfg : active.items) {
            if (cfg == null || cfg.id == null) {
                continue;
            }
            if (cfg.id.trim().toLowerCase(Locale.ROOT).equals(item.itemId)) {
                if (cfg.initialPrice > 0.0D && Double.isFinite(cfg.initialPrice)) {
                    merged.initialPrice = cfg.initialPrice;
                }
                if (cfg.vol >= 0.0D && Double.isFinite(cfg.vol)) {
                    merged.vol = cfg.vol;
                }
                if (cfg.theta >= 0.0D && Double.isFinite(cfg.theta)) {
                    merged.theta = cfg.theta;
                }
                break;
            }
        }
        return merged;
    }

    /** Clamps a raw price to {@code [initial * floorRatio, initial * ceilRatio]} of this config. */
    public double clampPrice(FuturesItem item, double raw) {
        ItemCfg cfg = forItem(item);
        double base = cfg.initialPrice > 0.0D ? cfg.initialPrice : 1.0D;
        double floor = base * Math.max(0.0001D, floorRatio);
        double ceil = base * Math.max(Math.max(0.0001D, floorRatio), ceilRatio);
        if (!Double.isFinite(raw)) {
            return base;
        }
        return Math.min(ceil, Math.max(floor, raw));
    }

    /** Allows writes again after the operator repaired (or replaced) the file. */
    static void unstick() {
        locked = false;
    }

    /** True while config.json exists but could not be parsed. */
    static boolean isLocked() {
        return locked;
    }

    private void fillMissingItems() {
        if (items == null) {
            items = new ArrayList<>();
        }
        for (FuturesItem item : FuturesItem.values()) {
            boolean present = false;
            for (ItemCfg cfg : items) {
                if (cfg != null && cfg.id != null
                        && cfg.id.trim().toLowerCase(Locale.ROOT).equals(item.itemId)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                ItemCfg cfg = new ItemCfg();
                cfg.id = item.itemId;
                cfg.initialPrice = item.defaultPrice;
                cfg.vol = item.defaultVol;
                cfg.theta = item.defaultTheta;
                items.add(cfg);
            }
        }
        items.removeIf(cfg -> cfg == null || cfg.id == null || cfg.id.isBlank());
    }

    private void clamp() {
        if (floorRatio <= 0.0D || !Double.isFinite(floorRatio)) {
            floorRatio = 0.10D;
        }
        if (ceilRatio < floorRatio || !Double.isFinite(ceilRatio)) {
            ceilRatio = Math.max(floorRatio, 10.0D);
        }
        if (officialLagDays < 0) {
            officialLagDays = 0;
        }
        if (officialLagDays > 30) {
            officialLagDays = 30;
        }
        if (!Double.isFinite(recycleRatio)) {
            recycleRatio = 0.80D;
        }
        recycleRatio = Math.min(0.99D, Math.max(0.0D, recycleRatio));
        if (!Double.isFinite(wOfficial) || wOfficial < 0.0D) {
            wOfficial = 0.70D;
        }
        if (!Double.isFinite(wMarket) || wMarket < 0.0D) {
            wMarket = 0.30D;
        }
        if (wOfficial <= 0.0D && wMarket <= 0.0D) {
            wOfficial = 0.70D;
            wMarket = 0.30D;
        }
        if (quoteIntervalTicks < 1) {
            quoteIntervalTicks = 1;
        }
        if (!Double.isFinite(slipK) || slipK < 0.0D) {
            slipK = 0.002D;
        }
        if (depth < 1) {
            depth = 1;
        }
        if (!Double.isFinite(maxSlip)) {
            maxSlip = 0.25D;
        }
        maxSlip = Math.min(1.0D, Math.max(0.0D, maxSlip));
        if (defaultTermDays < 1) {
            defaultTermDays = 1;
        }
        if (defaultTermDays > 30) {
            defaultTermDays = 30;
        }
        if (settlementHour < 0 || settlementHour > 23) {
            settlementHour = 4;
        }
        if (!Double.isFinite(feeRate)) {
            feeRate = 0.08D;
        }
        feeRate = Math.min(1.0D, Math.max(0.0D, feeRate));
        if (maxLeverage < 0) {
            maxLeverage = 0;
        }
        if (!Double.isFinite(maintenanceRate) || maintenanceRate <= 0.0D) {
            maintenanceRate = 0.005D;
        }
        maintenanceRate = Math.min(0.99D, Math.max(0.0001D, maintenanceRate));
        if (liquidationDelayTicks < 0) {
            liquidationDelayTicks = 0;
        }
        if (liquidationJitterTicks < 0) {
            liquidationJitterTicks = 0;
        }
        if (!Double.isFinite(physicalPenaltyRate) || physicalPenaltyRate < 1.0D) {
            // below 1.0 a short would be paid more than the goods are worth: free money
            physicalPenaltyRate = 1.2D;
        }
        if (confiscateSources == null) {
            confiscateSources = new ArrayList<>(List.of("inventory", "mailbox", "enderchest"));
        }
        List<String> cleaned = new ArrayList<>();
        for (String source : confiscateSources) {
            if (source != null && !source.isBlank() && !cleaned.contains(source.trim().toLowerCase(Locale.ROOT))) {
                cleaned.add(source.trim().toLowerCase(Locale.ROOT));
            }
        }
        confiscateSources = cleaned;
    }

    private static void write(Path target, String json) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            if (Files.isRegularFile(target)) {
                try {
                    Files.copy(target, target.resolveSibling(target.getFileName() + ".bak"),
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] could not keep a backup of {}", target, t);
                }
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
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
