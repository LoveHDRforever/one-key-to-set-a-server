package com.oktsas.onekeytosetaserver.futures;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * The six commodities a futures contract can be written on.
 *
 * <p>This enum is the only hard coded list of ids; {@code futures/config.json} may override the three
 * numeric parameters per item but cannot add items the enum does not know (the store, the statistics and
 * the GUI all key on the enum). Missing entries in the config are filled from the values here.</p>
 */
public enum FuturesItem {
    IRON_INGOT("minecraft:iron_ingot", "铁锭", 21.0D, 0.020D, 0.05D),
    COPPER_INGOT("minecraft:copper_ingot", "铜锭", 15.75D, 0.025D, 0.05D),
    GOLD_INGOT("minecraft:gold_ingot", "金锭", 31.5D, 0.018D, 0.05D),
    COBBLESTONE("minecraft:cobblestone", "圆石", 0.68D, 0.040D, 0.08D),
    ANDESITE("minecraft:andesite", "安山岩", 0.72D, 0.040D, 0.08D),
    SAND("minecraft:sand", "沙子", 0.50D, 0.045D, 0.08D);

    /** Registry id, e.g. {@code minecraft:iron_ingot}. */
    public final String itemId;
    /** Player facing Chinese name. */
    public final String cnName;
    /** Official price used when the config has no entry for this item. */
    public final double defaultPrice;
    /** Log volatility sigma of the quote process. */
    public final double defaultVol;
    /** Mean reversion strength theta of the quote process. */
    public final double defaultTheta;

    /** Units per contract (one lot). */
    public static final int UNIT = 64;

    FuturesItem(String itemId, String cnName, double defaultPrice, double defaultVol, double defaultTheta) {
        this.itemId = itemId;
        this.cnName = cnName;
        this.defaultPrice = defaultPrice;
        this.defaultVol = defaultVol;
        this.defaultTheta = defaultTheta;
    }

    /** Case insensitive lookup by registry id; also accepts the id without the {@code minecraft:} prefix. */
    public static FuturesItem byItemId(String itemId) {
        if (itemId == null) {
            return null;
        }
        String key = itemId.trim();
        if (key.isEmpty()) {
            return null;
        }
        for (FuturesItem item : values()) {
            if (item.itemId.equalsIgnoreCase(key)) {
                return item;
            }
        }
        for (FuturesItem item : values()) {
            if (stripNamespace(item.itemId).equalsIgnoreCase(key)) {
                return item;
            }
        }
        return null;
    }

    /** Accepts the Chinese name ("铁锭"), the enum name ("IRON_INGOT") or a registry id. */
    public static FuturesItem byName(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim();
        if (key.isEmpty()) {
            return null;
        }
        for (FuturesItem item : values()) {
            if (item.name().equalsIgnoreCase(key) || item.cnName.equals(key)) {
                return item;
            }
        }
        return byItemId(key);
    }

    /**
     * A stack of this commodity, or {@link ItemStack#EMPTY} when the registry has no such item (a datapack
     * or modpack that removes it must not crash the futures screen).
     */
    public ItemStack stack(int count) {
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        if (id == null || !ForgeRegistries.ITEMS.containsKey(id)) {
            return ItemStack.EMPTY;
        }
        Item item = ForgeRegistries.ITEMS.getValue(id);
        return item == null ? ItemStack.EMPTY : new ItemStack(item, Math.max(1, count));
    }

    private static String stripNamespace(String id) {
        int colon = id.indexOf(':');
        return colon < 0 ? id : id.substring(colon + 1);
    }
}
