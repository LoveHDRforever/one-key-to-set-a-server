package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.economy.MoneyService;
import com.oktsas.onekeytosetaserver.market.MarketManager;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.MinecraftForge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 到期实物交割：多头付钱收货、空头收钱交货。
 *
 * <p>结算盈亏本身由 {@link FuturesEngine#settleDay} 完成，这里只做“钱货互换”，<b>不重复结算、不发</b>
 * {@code FuturesDeliveryEvent}（引擎已经发过一次，见 {@code FuturesEngine#settleDay}）。</p>
 *
 * <p>多头：按 {@code 数量 × 结算价} 扣款（余额不够就降级为现金交割），货先从系统池
 * {@link FuturesStore#pool()} 取，不足部分凭空补足并写日志 {@code [Futures] minted ...}，最后按每 64 个
 * 一包投进本 mod 邮箱（装了 Create 时用 Create 包裹）。</p>
 *
 * <p>空头：从背包（0-35）→ 末影箱 → 本 mod 邮箱搜刮标的物，收到的货进系统池；缺口按
 * {@code 结算价 × physicalPenaltyRate} 折现**直接扣成负余额**（余额为负即为欠款），并 post
 * {@link FuturesEvents.FuturesBankruptcyEvent}。</p>
 *
 * <p>所有失败路径只写日志和玩家消息，不向 tick 抛异常。</p>
 */
public final class FuturesDelivery {

    /** 小于这个数的欠款视作没有（与引擎的精度一致）。 */
    private static final double DEBT_EPSILON = 0.005D;

    private FuturesDelivery() {
    }

    /**
     * 到期实物交割入口（由 {@link FuturesEngine#settleDay} 调用）。
     *
     * @param settlePrice 当日结算价；非法时退回 {@link FuturesMarket#settlementPrice(FuturesItem)}
     */
    public static void deliver(MinecraftServer server, FuturesPosition pos, double settlePrice) {
        if (server == null || pos == null) {
            return;
        }
        try {
            run(server, pos, settlePrice);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 的实物交割抛出异常", pos.id, t);
        }
    }

    /**
     * 从玩家的背包、末影箱和本 mod 邮箱里搜刮 {@code need} 个标的物。
     *
     * <p>顺序固定为 背包 → 末影箱 → 邮箱（邮箱通过 {@link MarketManager#deliverMail(ServerPlayer)} 先领到
     * 背包再一并搜刮，这是 {@code MarketManager} 唯一公开的读取方式）。</p>
     *
     * @return 实际搜刮到的数量，可能小于 {@code need}
     */
    public static int confiscate(ServerPlayer player, FuturesItem item, int need) {
        if (player == null || item == null || need <= 0) {
            return 0;
        }
        ItemStack probe = item.stack(1);
        if (probe.isEmpty()) {
            return 0;
        }
        Item target = probe.getItem();
        FuturesConfig cfg = FuturesConfig.get();
        List<String> sources = cfg.confiscateSources == null
                ? List.of("inventory", "mailbox", "enderchest") : cfg.confiscateSources;
        int remaining = need;
        int taken = 0;
        try {
            if (remaining > 0 && sources.contains("inventory")) {
                int got = takeFrom(player.getInventory(), target, remaining);
                remaining -= got;
                taken += got;
            }
            if (remaining > 0 && sources.contains("enderchest")) {
                try {
                    int got = takeFrom(player.getEnderChestInventory(), target, remaining);
                    remaining -= got;
                    taken += got;
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] 读取 {} 的末影箱失败: {}",
                            player.getGameProfile().getName(), t.toString());
                }
            }
            if (remaining > 0 && sources.contains("mailbox")) {
                try {
                    int pending = MarketManager.mailboxSize(player.getUUID());
                    if (pending > 0) {
                        MarketManager.deliverMail(player);
                        int got = takeFrom(player.getInventory(), target, remaining);
                        remaining -= got;
                        taken += got;
                        OneKeyToSetAServer.LOGGER.info("[Futures] 从 {} 的邮箱领取了 {} 封邮件用于交割，搜到 {} 个 {}",
                                player.getGameProfile().getName(), pending, got, item.itemId);
                    }
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("[Futures] 读取 {} 的邮箱失败: {}",
                            player.getGameProfile().getName(), t.toString());
                }
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 搜刮 {} 的 {} 失败", item.itemId,
                    player.getGameProfile().getName(), t);
        }
        return taken;
    }

    // ------------------------------------------------------------------ 内部

    private static void run(MinecraftServer server, FuturesPosition pos, double settlePrice) {
        if (pos.modeEnum() != FuturesPosition.Mode.PHYSICAL) {
            return;
        }
        FuturesConfig cfg = FuturesConfig.get();
        if (!cfg.enablePhysicalDelivery) {
            OneKeyToSetAServer.LOGGER.info("[Futures] 实物交割已关闭，持仓 #{} 按现金结算", pos.id);
            return;
        }
        FuturesItem item = FuturesItem.byItemId(pos.itemId);
        if (item == null) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 的标的 '{}' 不存在，实物交割跳过",
                    pos.id, pos.itemId);
            return;
        }
        UUID playerId = uuidOf(pos.playerId);
        if (playerId == null) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 的玩家 UUID '{}' 非法，实物交割跳过",
                    pos.id, pos.playerId);
            return;
        }
        if (!FuturesStore.deliveryAllowed()) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 系统交割池不可读（pool.json 损坏），持仓 #{} 降级为现金交割",
                    pos.id);
            notify(server, playerId, Component.translatable("futures.delivery.pool_broken"));
            return;
        }
        double price = settlePrice;
        if (!(price > 0.0D) || !Double.isFinite(price)) {
            price = FuturesMarket.settlementPrice(item);
        }
        if (!(price > 0.0D) || !Double.isFinite(price)) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 没有有效的结算价，实物交割跳过", pos.id);
            notify(server, playerId, Component.translatable("futures.delivery.no_price"));
            return;
        }
        int qty = pos.lots * FuturesItem.UNIT;
        if (qty <= 0) {
            return;
        }
        ServerPlayer online = server.getPlayerList().getPlayer(playerId);
        if (pos.sideEnum() == FuturesPosition.Side.LONG) {
            deliverLong(server, pos, item, playerId, online, qty, price);
        } else {
            deliverShort(server, pos, item, playerId, online, qty, price, cfg);
        }
    }

    /** 多头：付钱取货，池不足则凭空补足，按 64 个一包投邮箱。 */
    private static void deliverLong(MinecraftServer server, FuturesPosition pos, FuturesItem item,
                                    UUID playerId, ServerPlayer online, int qty, double settlePrice) {
        double cost = qty * settlePrice;
        if (!Double.isFinite(cost) || cost < 0.0D) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 的交割金额非法（qty={} price={}），跳过",
                    pos.id, qty, settlePrice);
            return;
        }
        double balance = MoneyService.get(server, playerId);
        if (balance + 0.001D < cost) {
            OneKeyToSetAServer.LOGGER.warn("[Futures] {} 的余额 {} 不足以支付交割款 {}（持仓 #{}），实物交割取消，"
                            + "按现金结算", pos.playerName, fmt(balance), fmt(cost), pos.id);
            notify(server, playerId, Component.translatable("futures.delivery.insufficient",
                    MoneyService.format(cost), MoneyService.format(balance)));
            return;
        }
        if (!MoneyService.withdraw(server, playerId, cost)) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 持仓 #{} 扣除交割款 {} 失败，实物交割取消",
                    pos.id, fmt(cost));
            notify(server, playerId, Component.translatable("futures.delivery.withdraw_failed"));
            return;
        }

        String key = item.itemId.toLowerCase(Locale.ROOT);
        int inPool = Math.min(qty, poolCount(key));
        if (inPool > 0) {
            setPool(key, poolCount(key) - inPool);
            OneKeyToSetAServer.LOGGER.info("[Futures] 从系统交割池取出 {} 个 {}（持仓 #{}）",
                    inPool, item.itemId, pos.id);
        }
        int minted = qty - inPool;
        if (minted > 0) {
            OneKeyToSetAServer.LOGGER.warn("[Futures] minted {} x {} for {} (position #{}) - the physical pool was "
                    + "short", minted, item.itemId, nameOf(pos), pos.id);
        }
        FuturesStore.savePool();

        int remaining = qty;
        int mailed = 0;
        while (remaining > 0) {
            int amount = Math.min(FuturesItem.UNIT, remaining);
            ItemStack stack = item.stack(amount);
            if (stack.isEmpty()) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 无法创建 {} 的物品堆（注册表里没有这个物品），"
                        + "剩余 {} 个未投递", item.itemId, remaining);
                break;
            }
            if (CreatePackageBridge.available()) {
                List<ItemStack> contents = new ArrayList<>();
                contents.add(stack);
                ItemStack packed = CreatePackageBridge.packageOf(contents);
                if (!packed.isEmpty()) {
                    stack = packed;
                }
            }
            MarketManager.sendMail(server, playerId, stack);
            remaining -= amount;
            mailed += amount;
        }
        MutableComponent longDone = Component.translatable("futures.delivery.long.success",
                mailed, item.cnName, MoneyService.format(cost));
        if (minted > 0) {
            longDone.append(Component.translatable("futures.delivery.long.minted", minted));
        }
        notify(server, playerId, longDone);
        OneKeyToSetAServer.LOGGER.info("[Futures] 多头交割 #{}（{}）{} x {} @ {}，付款 {}，池出 {}，补足 {}，投递 {}",
                pos.id, nameOf(pos), qty, item.itemId, fmt(settlePrice), fmt(cost), inPool, minted, mailed);
    }

    /** 空头：搜刮现货，缺口折现扣款，不够记欠款。 */
    private static void deliverShort(MinecraftServer server, FuturesPosition pos, FuturesItem item,
                                     UUID playerId, ServerPlayer online, int qty, double settlePrice,
                                     FuturesConfig cfg) {
        int found = 0;
        if (online != null) {
            found = confiscate(online, item, qty);
        } else {
            OneKeyToSetAServer.LOGGER.warn("[Futures] 空头交割 #{}（{}）时玩家不在线，无法搜刮现货，"
                    + "全部 {} 个按现金折价处理", pos.id, nameOf(pos), qty);
        }
        found = Math.min(qty, Math.max(0, found));
        if (found > 0) {
            String key = item.itemId.toLowerCase(Locale.ROOT);
            setPool(key, poolCount(key) + found);
            FuturesStore.savePool();
        }
        int missing = qty - found;
        double penalty = 0.0D;
        if (missing > 0) {
            double rate = Math.max(1.0D, cfg.physicalPenaltyRate);
            penalty = missing * settlePrice * rate;
            if (!Double.isFinite(penalty) || penalty < 0.0D) {
                OneKeyToSetAServer.LOGGER.error("[Futures] 空头交割 #{} 的折价金额非法（missing={} price={} rate={}），"
                        + "按 0 处理", pos.id, missing, settlePrice, rate);
                penalty = 0.0D;
            }
        }
        double paid = 0.0D;
        if (penalty > 0.0D) {
            // 折现款直接扣成负余额（余额为负即为欠款），不再挂独立台账
            MoneyService.withdrawAllowNegative(server, playerId, penalty);
            paid = penalty;
            if (online != null) {
                MinecraftForge.EVENT_BUS.post(new FuturesEvents.FuturesBankruptcyEvent(online, pos, penalty));
            }
            OneKeyToSetAServer.LOGGER.warn("[Futures] 空头交割 #{}（{}）缺货折价 {}，已扣款，余额 {}",
                    pos.id, nameOf(pos), fmt(penalty),
                    MoneyService.format(MoneyService.get(server, playerId)));
        }
        MutableComponent shortDone = Component.translatable("futures.delivery.short.success",
                found, item.cnName);
        if (missing > 0) {
            shortDone.append(Component.translatable("futures.delivery.short.missing",
                    missing, String.format(Locale.ROOT, "%.2f", Math.max(1.0D, cfg.physicalPenaltyRate)),
                    MoneyService.format(penalty)));
        } else {
            shortDone.append(Component.translatable("futures.delivery.short.enough"));
        }
        if (paid > 0.0D) {
            shortDone.append(Component.translatable("futures.delivery.short.paid",
                    MoneyService.format(paid)));
        }
        notify(server, playerId, shortDone);
        OneKeyToSetAServer.LOGGER.info("[Futures] 空头交割 #{}（{}）应交 {} 个 {}，收到 {}，缺 {}，折价 {}，实扣 {}，"
                        + "结算价 {}",
                pos.id, nameOf(pos), qty, item.itemId, found, missing, fmt(penalty), fmt(paid), fmt(settlePrice));
    }

    // ------------------------------------------------------------------ 容器搜刮

    /** 从一个容器里取走最多 {@code want} 个目标物品，返回实际取走的数量。 */
    private static int takeFrom(Container container, Item target, int want) {
        if (container == null || target == null || want <= 0) {
            return 0;
        }
        int taken = 0;
        for (int i = 0; i < container.getContainerSize() && taken < want; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || !stack.is(target)) {
                continue;
            }
            int amount = Math.min(want - taken, stack.getCount());
            if (amount <= 0) {
                continue;
            }
            stack.shrink(amount);
            taken += amount;
            if (stack.isEmpty()) {
                container.setItem(i, ItemStack.EMPTY);
            } else {
                container.setItem(i, stack);
            }
        }
        if (taken > 0) {
            try {
                container.setChanged();
            } catch (Throwable ignored) {
                // a container that refuses the flag (read-only view) still had its items removed
            }
        }
        return taken;
    }

    // ------------------------------------------------------------------ 工具

    private static int poolCount(String key) {
        Integer value = FuturesStore.pool().get(key);
        return value == null || value <= 0 ? 0 : value;
    }

    private static void setPool(String key, int amount) {
        if (amount > 0) {
            FuturesStore.pool().put(key, amount);
        } else {
            FuturesStore.pool().remove(key);
        }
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

    private static String nameOf(FuturesPosition pos) {
        return pos.playerName == null || pos.playerName.isBlank() ? String.valueOf(pos.playerId) : pos.playerName;
    }

    private static void notify(MinecraftServer server, UUID playerId, Component text) {
        if (server == null || playerId == null) {
            return;
        }
        try {
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player != null) {
                player.sendSystemMessage(text);
            }
        } catch (Throwable ignored) {
            // the player left between the lookup and the message
        }
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
