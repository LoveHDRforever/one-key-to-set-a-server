package com.oktsas.onekeytosetaserver.futures;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.economy.MoneyService;
import com.oktsas.onekeytosetaserver.menu.MenuSlots;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 期货箱子界面（服务端构建的纯箱子，客户端不需要装本 mod）。
 *
 * <p>6 行箱子：上面 2 行（0-17）是内容区，最下面一行（45-53）是导航；中间三行留空，玩家槽 36 个由
 * {@link MenuSlots#playerInventorySlot} 按方块客户端 {@code ChestMenu} 的位置注册。所有点击都在服务端
 * {@code clicked} 里处理，显示槽禁止 quickMove、禁止放置/拿取。</p>
 *
 * <p>页面：{@link Page#QUOTES 行情} → {@link Page#TRADE 下单} → {@link Page#POSITIONS 持仓}，首次打开先出
 * {@link Page#DISCLAIMER 免责声明}（“我知道风险”写进 {@code multiverse/futures/ack.json}）。</p>
 */
public final class FuturesMenu {

    /** 容器槽总数：6 行。 */
    private static final int DISPLAY_SLOTS = 54;
    /** 内容区：上面两行。 */
    private static final int CONTENT_SLOTS = 18;
    /** 下单页的两次点击确认窗口。 */
    private static final long CONFIRM_WINDOW_MS = 3000L;
    /** 手数上限（GUI 里按 ± 调整，防手滑）。 */
    private static final int MAX_LOTS = 100_000;
    /** 杠杆硬上限，与引擎的 {@code HARD_LEVERAGE_CAP} 一致。 */
    private static final int HARD_LEVERAGE_CAP = 100_000;

    private static final Component TITLE = Component.translatable("futures.menu.title");

    // ------------------------------------------------------------------ 状态

    private enum Page { QUOTES, TRADE, POSITIONS, DISCLAIMER }

    /** 每个玩家一份的界面状态，关掉再打开会回到上次的页面。 */
    private static final class View {
        Page page = Page.QUOTES;
        FuturesItem item;
        int lots = 1;
        int leverage = 10;
        FuturesPosition.Mode mode = FuturesPosition.Mode.CASH;
        /** 当前等待二次确认的动作，例如 {@code LONG|2|10|CASH} 或 {@code CLOSE|7}。 */
        String confirmKey;
        long confirmUntil;
    }

    private static final Map<UUID, View> VIEWS = new HashMap<>();

    /** 已确认风险提示的玩家 UUID。 */
    private static final Set<String> ACKNOWLEDGED = new HashSet<>();
    private static boolean ackLoaded;
    /** ack.json 损坏时按“已确认”处理，避免把所有人挡在门外；文件不会被覆盖。 */
    private static boolean ackBroken;

    private FuturesMenu() {
    }

    // ------------------------------------------------------------------ 入口

    /** 打开期货界面；首次打开先出免责声明。 */
    public static void open(ServerPlayer player) {
        if (player == null) {
            return;
        }
        View view = viewOf(player.getUUID());
        if (!acknowledged(player.getUUID())) {
            view.page = Page.DISCLAIMER;
        } else if (view.page == Page.DISCLAIMER) {
            view.page = Page.QUOTES;
        }
        view.confirmKey = null;
        openMenu(player);
    }

    /** 直接打开某个标的的下单页。 */
    public static void openTrade(ServerPlayer player, FuturesItem item) {
        if (player == null || item == null) {
            return;
        }
        View view = viewOf(player.getUUID());
        view.item = item;
        view.lots = Math.max(1, view.lots);
        view.confirmKey = null;
        view.page = acknowledged(player.getUUID()) ? Page.TRADE : Page.DISCLAIMER;
        openMenu(player);
    }

    /** 无头自测用：直接构造菜单实例。 */
    public static AbstractContainerMenu createForTest(int id, Inventory inventory, ServerPlayer player) {
        return new Menu(id, inventory, player);
    }

    private static void openMenu(ServerPlayer player) {
        player.openMenu(new SimpleMenuProvider(
                (id, inventory, p) -> new Menu(id, inventory, player), TITLE));
    }

    private static View viewOf(UUID player) {
        return VIEWS.computeIfAbsent(player, key -> new View());
    }

    // ------------------------------------------------------------------ ack.json

    private static Path ackFile() {
        return FuturesStore.dir().resolve("ack.json");
    }

    private static synchronized void loadAck() {
        if (ackLoaded) {
            return;
        }
        ackLoaded = true;
        Path file = ackFile();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> list = new Gson().fromJson(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeToken<List<String>>() {
                    }.getType());
            if (list != null) {
                for (String id : list) {
                    if (id != null && !id.isBlank()) {
                        ACKNOWLEDGED.add(id.trim());
                    }
                }
            }
        } catch (Throwable t) {
            ackBroken = true;
            OneKeyToSetAServer.LOGGER.error("[Futures] 无法读取 {}，本次按“已确认风险”处理且不覆盖该文件",
                    file, t);
        }
    }

    private static boolean acknowledged(UUID player) {
        loadAck();
        if (ackBroken) {
            return true;
        }
        return ACKNOWLEDGED.contains(player.toString());
    }

    private static synchronized void acknowledge(UUID player) {
        loadAck();
        ACKNOWLEDGED.add(player.toString());
        if (ackBroken) {
            return;         // 原文件可能是唯一副本，不覆盖
        }
        Path file = ackFile();
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(tmp, new GsonBuilder().setPrettyPrinting().create()
                    .toJson(new ArrayList<>(ACKNOWLEDGED)), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] 无法写入 {}", file, t);
            try {
                Files.deleteIfExists(tmp);
            } catch (Throwable ignored) {
                // nothing else to do
            }
        }
    }

    // ------------------------------------------------------------------ 菜单

    private static final class Menu extends AbstractContainerMenu {

        private final ServerPlayer player;
        private final SimpleContainer container = new SimpleContainer(DISPLAY_SLOTS);
        private final List<Runnable> actions = new ArrayList<>();

        Menu(int id, Inventory inventory, ServerPlayer player) {
            super(MenuType.GENERIC_9x6, id);
            this.player = player;
            for (int slot = 0; slot < DISPLAY_SLOTS; slot++) {
                addSlot(new DisplaySlot(container, slot, 8 + (slot % 9) * 18, 18 + (slot / 9) * 18));
            }
            if (MenuSlots.showPlayerInventory()) {
                for (int i = 0; i < MenuSlots.PLAYER_SLOTS; i++) {
                    addSlot(MenuSlots.playerInventorySlot(inventory, i, 6));
                }
            }
            rebuild();
        }

        private View view() {
            return viewOf(player.getUUID());
        }

        private void rebuild() {
            for (int i = 0; i < DISPLAY_SLOTS; i++) {
                container.setItem(i, ItemStack.EMPTY);
            }
            actions.clear();
            while (actions.size() < DISPLAY_SLOTS) {
                actions.add(null);
            }
            switch (view().page) {
                case TRADE -> fillTrade();
                case POSITIONS -> fillPositions();
                case DISCLAIMER -> fillDisclaimer();
                default -> fillQuotes();
            }
            try {
                broadcastChanges();
            } catch (Throwable ignored) {
                // closed menu or headless test
            }
        }

        // -------------------------------------------------------------- QUOTES

        private void fillQuotes() {
            for (int i = 0; i < FuturesItem.values().length && i < 6; i++) {
                FuturesItem item = FuturesItem.values()[i];
                double quote = FuturesMarket.quote(item);
                double change = FuturesMarket.changePercent(item, 1);
                ItemStack stack = item.stack(1);
                if (stack.isEmpty()) {
                    stack = new ItemStack(Items.BARRIER);
                }
                stack.setHoverName(Component.translatable("futures.menu.quotes.name", i + 1, item.cnName));
                List<Component> lore = new ArrayList<>();
                lore.add(Component.translatable("futures.menu.quotes.item_id", item.itemId));
                lore.add(Component.translatable("futures.menu.quotes.price", money(quote)));
                lore.add(Component.translatable("futures.menu.quotes.official", money(FuturesMarket.official(item))));
                lore.add(Component.translatable("futures.menu.quotes.change",
                        changeColor(change), signedPercent(change)));
                double vwap = FuturesStats.todaysVwap(item);
                lore.add(Component.translatable("futures.menu.quotes.vwap",
                        vwap > 0.0D ? Component.literal(money(vwap))
                                : Component.translatable("futures.common.no_trades")));
                lore.add(Component.translatable("futures.menu.quotes.pool", poolCount(item)));
                lore.add(Component.translatable("futures.menu.quotes.unit_notional",
                        FuturesItem.UNIT, money(quote * FuturesItem.UNIT)));
                lore.add(Component.translatable("futures.menu.quotes.click_trade"));
                stack.getOrCreateTagElement("display").put("Lore", loreTag(lore));
                int index = i;
                set(i, stack, () -> {
                    view().item = FuturesItem.values()[index];
                    view().lots = 1;
                    view().confirmKey = null;
                    view().page = Page.TRADE;
                });
            }
            set(8, playerHead(), null);
            set(45, icon(Items.CHEST, Component.translatable("futures.menu.nav.positions"),
                            Component.translatable("futures.menu.nav.positions.lore")),
                    () -> {
                        view().confirmKey = null;
                        view().page = Page.POSITIONS;
                    });
            set(46, icon(Items.BOOK, Component.translatable("futures.menu.nav.help"),
                            Component.translatable("futures.menu.nav.help.lore_1", leverageCap()),
                            Component.translatable("futures.menu.nav.help.lore_2",
                                    FuturesItem.UNIT, percent(FuturesConfig.get().feeRate)),
                            Component.translatable("futures.menu.nav.help.lore_3")),
                    () -> player.sendSystemMessage(Component.translatable("futures.menu.nav.help.message")));
            set(47, icon(Items.PAPER, Component.translatable("futures.menu.nav.risk"),
                            Component.translatable("futures.menu.risk.name"),
                            Component.translatable("futures.menu.nav.risk.lore")),
                    () -> {
                        view().confirmKey = null;
                        view().page = Page.DISCLAIMER;
                    });
            set(49, icon(Items.BARRIER, Component.translatable("futures.menu.close"),
                    Component.translatable("futures.menu.close.lore")), this::close);
            set(53, riskIcon(), null);
        }

        // -------------------------------------------------------------- TRADE

        private void fillTrade() {
            View view = view();
            FuturesItem item = view.item;
            if (item == null) {
                view.page = Page.QUOTES;
                fillQuotes();
                return;
            }
            FuturesConfig cfg = FuturesConfig.get();
            int lots = Math.max(1, Math.min(MAX_LOTS, view.lots));
            int leverage = Math.max(1, Math.min(leverageCap(), view.leverage));
            view.lots = lots;
            view.leverage = leverage;
            double quote = FuturesMarket.quote(item);
            double longPrice = FuturesMarket.executionPrice(item, FuturesPosition.Side.LONG, lots);
            double shortPrice = FuturesMarket.executionPrice(item, FuturesPosition.Side.SHORT, lots);
            double longNotional = lots * (double) FuturesItem.UNIT * longPrice;
            double shortNotional = lots * (double) FuturesItem.UNIT * shortPrice;
            double longMargin = longNotional / leverage;
            double shortMargin = shortNotional / leverage;
            double fee = (cfg.feeOnOpen ? cfg.feeRate : 0.0D) * longNotional;
            double longLiq = FuturesEngine.estimatedLiquidationPrice(item, FuturesPosition.Side.LONG,
                    longPrice, leverage, cfg.maintenanceRate);
            double shortLiq = FuturesEngine.estimatedLiquidationPrice(item, FuturesPosition.Side.SHORT,
                    shortPrice, leverage, cfg.maintenanceRate);
            boolean physical = view.mode == FuturesPosition.Mode.PHYSICAL;

            ItemStack display = item.stack(Math.min(64, Math.max(1, lots * FuturesItem.UNIT)));
            if (display.isEmpty()) {
                display = new ItemStack(Items.BARRIER);
            }
            display.setHoverName(Component.translatable("futures.menu.trade.name", item.cnName));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.translatable("futures.menu.quotes.item_id", item.itemId));
            lore.add(Component.translatable("futures.menu.quotes.price", money(quote)));
            lore.add(Component.translatable("futures.menu.trade.lots", lots, lots * FuturesItem.UNIT));
            lore.add(Component.translatable("futures.menu.trade.leverage", leverage));
            lore.add(Component.translatable("futures.menu.trade.long_price", money(longPrice)));
            lore.add(Component.translatable("futures.menu.trade.short_price", money(shortPrice)));
            lore.add(Component.translatable("futures.menu.trade.notional", money(longNotional)));
            lore.add(Component.translatable("futures.menu.trade.margin",
                    money(longMargin), money(shortMargin)));
            lore.add(Component.translatable("futures.menu.trade.fee", money(fee),
                    percent(cfg.feeOnOpen ? cfg.feeRate : 0.0D)));
            lore.add(Component.translatable("futures.menu.trade.liquidation",
                    priceOrDash(longLiq), priceOrDash(shortLiq)));
            lore.add(Component.translatable("futures.menu.trade.mode",
                    Component.translatable(physical ? "futures.mode.physical" : "futures.mode.cash")));
            lore.add(Component.translatable("futures.menu.expiry",
                    FuturesStore.gameDay() + cfg.defaultTermDays));
            lore.add(Component.translatable("futures.menu.trade.balance", money(balance())));
            display.getOrCreateTagElement("display").put("Lore", loreTag(lore));
            set(4, display, null);

            set(9, step(Items.MAGENTA_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.lots_minus_10")), () -> view.lots = dec(lots, 10));
            set(10, step(Items.MAGENTA_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.lots_minus_1")), () -> view.lots = dec(lots, 1));
            set(11, icon(Items.PAPER, Component.translatable("futures.menu.trade.lots_info", lots),
                            Component.translatable("futures.menu.trade.lots_info.lore_1", lots * FuturesItem.UNIT),
                            Component.translatable("futures.menu.trade.lots_info.lore_2")), null);
            set(12, step(Items.LIGHT_BLUE_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.lots_plus_1")), () -> view.lots = inc(lots, 1));
            set(13, step(Items.LIGHT_BLUE_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.lots_plus_10")), () -> view.lots = inc(lots, 10));

            set(18, step(Items.MAGENTA_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.leverage_minus_10")),
                    () -> view.leverage = decLeverage(leverage, 10));
            set(19, step(Items.MAGENTA_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.leverage_minus_1")),
                    () -> view.leverage = decLeverage(leverage, 1));
            set(20, icon(Items.PAPER, Component.translatable("futures.menu.trade.leverage_info", leverage),
                            Component.translatable("futures.menu.trade.leverage_info.lore_1", leverageCap()),
                            Component.translatable("futures.menu.trade.leverage_info.lore_2")), null);
            set(21, step(Items.LIGHT_BLUE_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.leverage_plus_1")),
                    () -> view.leverage = incLeverage(leverage, 1));
            set(22, step(Items.LIGHT_BLUE_STAINED_GLASS_PANE,
                    Component.translatable("futures.menu.trade.leverage_plus_10")),
                    () -> view.leverage = incLeverage(leverage, 10));

            set(27, icon(physical ? Items.ENDER_CHEST : Items.GOLD_INGOT,
                            Component.translatable(physical ? "futures.menu.trade.mode_physical"
                                    : "futures.menu.trade.mode_cash"),
                            Component.translatable("futures.menu.trade.mode_switch_lore"),
                            Component.translatable(physical ? "futures.menu.trade.mode_physical.lore"
                                    : "futures.menu.trade.mode_cash.lore")),
                    () -> {
                        view.mode = physical ? FuturesPosition.Mode.CASH : FuturesPosition.Mode.PHYSICAL;
                        view.confirmKey = null;
                    });

            // 二级菜单里的K 线图入口：只在装了客户端附属时可用，没装则只给提示
            set(25, icon(Items.FILLED_MAP, Component.translatable("futures.menu.trade.chart"),
                            Component.translatable("futures.menu.trade.chart.lore_1"),
                            Component.translatable("futures.menu.trade.chart.lore_2", item.cnName),
                            Component.translatable("futures.menu.trade.chart.lore_3"),
                            Component.translatable("futures.menu.trade.chart.lore_4")),
                    () -> {
                        if (!FuturesChartNet.clientHasAddon(player)) {
                            player.sendSystemMessage(Component.translatable("futures.chart.missing_addon"));
                            return;
                        }
                        // 先关掉箱子界面，避免客户端的容器界面和K 线图叠在一起
                        player.closeContainer();
                        FuturesChartNet.open(player, item, FuturesChart.Period.M5);
                    });

            boolean longArmed = armed("LONG|" + lots + "|" + leverage + "|" + view.mode);
            boolean shortArmed = armed("SHORT|" + lots + "|" + leverage + "|" + view.mode);
            set(29, icon(longArmed ? Items.GOLD_BLOCK : Items.LIME_DYE,
                            Component.translatable(longArmed ? "futures.menu.trade.long_armed"
                                    : "futures.menu.trade.long"),
                            Component.translatable("futures.menu.trade.fill_price", money(longPrice)),
                            Component.translatable("futures.menu.trade.margin_fee",
                                    money(longMargin), money(fee)),
                            Component.translatable(longArmed ? "futures.menu.trade.armed_lore"
                                    : "futures.menu.trade.armed_hint")),
                    () -> confirmOpen(FuturesPosition.Side.LONG, lots, leverage, view.mode, longArmed));
            set(33, icon(shortArmed ? Items.GOLD_BLOCK : Items.RED_DYE,
                            Component.translatable(shortArmed ? "futures.menu.trade.short_armed"
                                    : "futures.menu.trade.short"),
                            Component.translatable("futures.menu.trade.fill_price", money(shortPrice)),
                            Component.translatable("futures.menu.trade.margin_fee",
                                    money(shortMargin), money(fee)),
                            Component.translatable(shortArmed ? "futures.menu.trade.armed_lore"
                                    : "futures.menu.trade.armed_hint")),
                    () -> confirmOpen(FuturesPosition.Side.SHORT, lots, leverage, view.mode, shortArmed));

            set(45, icon(Items.ARROW, Component.translatable("futures.menu.nav.back"),
                            Component.translatable("futures.menu.nav.back.lore")),
                    () -> {
                        view.confirmKey = null;
                        view.page = Page.QUOTES;
                    });
            set(49, icon(Items.BARRIER, Component.translatable("futures.menu.close"),
                    Component.translatable("futures.menu.close.lore")), this::close);
            set(53, riskIcon(), null);
        }

        private void confirmOpen(FuturesPosition.Side side, int lots, int leverage,
                                 FuturesPosition.Mode mode, boolean alreadyArmed) {
            View view = view();
            String key = side.name() + "|" + lots + "|" + leverage + "|" + mode;
            if (!alreadyArmed || !armed(key)) {
                view.confirmKey = key;
                view.confirmUntil = System.currentTimeMillis() + CONFIRM_WINDOW_MS;
                player.sendSystemMessage(Component.translatable("futures.menu.trade.confirm",
                        Component.translatable(side == FuturesPosition.Side.LONG
                                ? "futures.side.long" : "futures.side.short"),
                        lots, leverage,
                        Component.translatable(mode == FuturesPosition.Mode.PHYSICAL
                                ? "futures.mode.physical" : "futures.mode.cash")));
                return;
            }
            view.confirmKey = null;
            if (FuturesEngine.open(player, view.item, side, lots, leverage, mode)) {
                view.page = Page.POSITIONS;
            }
        }

        // -------------------------------------------------------------- POSITIONS

        private void fillPositions() {
            List<FuturesPosition> positions = FuturesEngine.positionsOf(player.getUUID());
            double totalMargin = 0.0D;
            double totalPnl = 0.0D;
            int shown = 0;
            for (int i = 0; i < positions.size() && i < CONTENT_SLOTS; i++) {
                FuturesPosition position = positions.get(i);
                FuturesItem item = FuturesItem.byItemId(position.itemId);
                if (item == null) {
                    continue;
                }
                double quote = FuturesMarket.quote(item);
                double pnl = position.unrealized(quote);
                double equity = position.equity(quote);
                double liq = position.liquidationPrice();
                totalMargin += position.margin;
                totalPnl += pnl;
                ItemStack stack = item.stack(1);
                if (stack.isEmpty()) {
                    stack = new ItemStack(Items.BARRIER);
                }
                stack.setHoverName(Component.translatable("futures.menu.positions.name",
                        position.id, item.cnName,
                        Component.translatable(position.sideEnum() == FuturesPosition.Side.LONG
                                ? "futures.side.long_colored" : "futures.side.short_colored")));
                List<Component> lore = new ArrayList<>();
                lore.add(Component.translatable("futures.menu.positions.lots",
                        position.lots, position.leverage, position.lots * FuturesItem.UNIT));
                lore.add(Component.translatable("futures.menu.positions.entry",
                        money(position.entryPrice), money(quote)));
                lore.add(Component.translatable("futures.menu.positions.margin", money(position.margin)));
                lore.add(Component.translatable("futures.menu.positions.equity", money(equity)));
                lore.add(Component.translatable("futures.menu.positions.pnl",
                        pnlColor(pnl), signedMoney(pnl)));
                lore.add(Component.translatable("futures.menu.positions.liquidation", priceOrDash(liq)));
                lore.add(Component.translatable("futures.menu.expiry", position.expiryDay));
                lore.add(Component.translatable("futures.menu.positions.mode",
                        Component.translatable(position.modeEnum() == FuturesPosition.Mode.PHYSICAL
                                ? "futures.mode.physical" : "futures.mode.cash")));
                boolean armed = armed("CLOSE|" + position.id);
                lore.add(Component.translatable(armed ? "futures.menu.positions.armed"
                        : "futures.menu.positions.hint"));
                stack.getOrCreateTagElement("display").put("Lore", loreTag(lore));
                int positionId = position.id;
                set(i, stack, () -> confirmClose(positionId));
                shown++;
            }
            if (shown == 0) {
                set(4, icon(Items.MAP, Component.translatable("futures.menu.positions.empty"),
                                Component.translatable("futures.menu.positions.empty.lore_1"),
                                Component.translatable("futures.menu.positions.empty.lore_2")), null);
            }
            double balance = com.oktsas.onekeytosetaserver.economy.MoneyService.get(
                    player.getServer(), player.getUUID());
            set(18, icon(Items.GOLD_INGOT, Component.translatable("futures.menu.positions.summary"),
                            Component.translatable("futures.menu.positions.summary.margin", money(totalMargin)),
                            Component.translatable("futures.menu.positions.summary.pnl",
                                    pnlColor(totalPnl), signedMoney(totalPnl)),
                            Component.translatable("futures.menu.positions.balance",
                                    balance < 0.0D ? "§c" : "§f", money(balance),
                                    balance < 0.0D
                                            ? Component.translatable("futures.menu.positions.balance.negative")
                                            : Component.empty())), null);
            set(45, icon(Items.ARROW, Component.translatable("futures.menu.nav.back"),
                            Component.translatable("futures.menu.nav.back.lore")),
                    () -> {
                        view().confirmKey = null;
                        view().page = Page.QUOTES;
                    });
            set(49, icon(Items.BARRIER, Component.translatable("futures.menu.close"),
                    Component.translatable("futures.menu.close.lore")), this::close);
            set(53, riskIcon(), null);
        }

        private void confirmClose(int positionId) {
            View view = view();
            String key = "CLOSE|" + positionId;
            if (!armed(key)) {
                view.confirmKey = key;
                view.confirmUntil = System.currentTimeMillis() + CONFIRM_WINDOW_MS;
                player.sendSystemMessage(Component.translatable(
                        "futures.menu.positions.confirm_close", positionId));
                return;
            }
            view.confirmKey = null;
            FuturesEngine.close(player, positionId, 0);
            view.page = Page.POSITIONS;
        }

        // -------------------------------------------------------------- DISCLAIMER

        private void fillDisclaimer() {
            FuturesConfig cfg = FuturesConfig.get();
            set(4, icon(Items.WRITABLE_BOOK, Component.translatable("futures.menu.disclaimer.name"),
                            Component.translatable("futures.menu.disclaimer.lore_1"),
                            Component.translatable("futures.menu.disclaimer.lore_2"),
                            Component.translatable("futures.menu.disclaimer.lore_3", percent(cfg.feeRate)),
                            Component.translatable("futures.menu.disclaimer.lore_4"),
                            Component.translatable("futures.menu.disclaimer.lore_5",
                                    String.format(Locale.ROOT, "%.2f", Math.max(1.0D, cfg.physicalPenaltyRate))),
                            Component.translatable("futures.menu.disclaimer.lore_6")), null);
            for (int slot : new int[]{11, 12, 13, 14, 15}) {
                set(slot, icon(Items.RED_STAINED_GLASS_PANE,
                        Component.translatable("futures.menu.risk.name")), null);
            }
            set(22, icon(Items.LIME_DYE, Component.translatable("futures.menu.disclaimer.ack"),
                            Component.translatable("futures.menu.disclaimer.ack.lore_1"),
                            Component.translatable("futures.menu.disclaimer.ack.lore_2")),
                    () -> {
                        acknowledge(player.getUUID());
                        view().page = Page.QUOTES;
                        view().confirmKey = null;
                    });
            set(49, icon(Items.BARRIER, Component.translatable("futures.menu.close"),
                    Component.translatable("futures.menu.disclaimer.close_lore")), this::close);
            set(53, riskIcon(), null);
        }

        // -------------------------------------------------------------- 组件

        private boolean armed(String key) {
            View view = view();
            return key != null && key.equals(view.confirmKey) && System.currentTimeMillis() <= view.confirmUntil;
        }

        private ItemStack playerHead() {
            ItemStack head = new ItemStack(Items.PLAYER_HEAD);
            try {
                net.minecraft.nbt.CompoundTag owner = new net.minecraft.nbt.CompoundTag();
                net.minecraft.nbt.NbtUtils.writeGameProfile(owner, player.getGameProfile());
                head.getOrCreateTag().put("SkullOwner", owner);
            } catch (Throwable ignored) {
                // a head without a profile still renders
            }
            head.setHoverName(Component.literal("§f" + player.getGameProfile().getName()));
            List<Component> lore = new ArrayList<>();
            double balance = balance();
            lore.add(Component.translatable("futures.menu.player.balance",
                    balance < 0.0D ? "§c" : "§f", money(balance),
                    balance < 0.0D
                            ? Component.translatable("futures.menu.positions.balance.negative")
                            : Component.empty()));
            lore.add(Component.translatable("futures.menu.player.positions",
                    FuturesEngine.positionsOf(player.getUUID()).size()));
            lore.add(Component.translatable("futures.menu.player.risk"));
            head.getOrCreateTagElement("display").put("Lore", loreTag(lore));
            return head;
        }

        private ItemStack riskIcon() {
            return icon(Items.RED_STAINED_GLASS_PANE, Component.translatable("futures.menu.risk.name"),
                    Component.translatable("futures.menu.risk.lore"));
        }

        private ItemStack step(Item item, Component name) {
            return icon(item, name, Component.translatable("futures.menu.click_adjust"));
        }

        private void set(int slot, ItemStack icon, Runnable action) {
            if (slot < 0 || slot >= DISPLAY_SLOTS) {
                return;
            }
            container.setItem(slot, icon);
            if (actions.size() > slot) {
                actions.set(slot, action);
            }
        }

        private ItemStack icon(Item item, Component name, Component... lore) {
            ItemStack stack = new ItemStack(item);
            stack.setHoverName(name);
            List<Component> lines = new ArrayList<>();
            for (Component line : lore) {
                lines.add(line);
            }
            if (!lines.isEmpty()) {
                stack.getOrCreateTagElement("display").put("Lore", loreTag(lines));
            }
            return stack;
        }

        private void close() {
            player.closeContainer();
        }

        private double balance() {
            return player.getServer() == null ? 0.0D
                    : MoneyService.get(player.getServer(), player.getUUID());
        }

        @Override
        public boolean stillValid(Player p) {
            return true;
        }

        @Override
        public ItemStack quickMoveStack(Player p, int index) {
            // Display rows are labels: never move anything, resync undoes the client's prediction.
            return MenuSlots.noQuickMove();
        }

        @Override
        public void clicked(int slotId, int button, ClickType clickType, Player clicker) {
            if (MenuSlots.allowVanillaClick(slotId, DISPLAY_SLOTS)) {
                super.clicked(slotId, button, clickType, clicker);
                MenuSlots.resync(this, clicker);
                return;
            }
            Runnable action = slotId >= 0 && slotId < actions.size() ? actions.get(slotId) : null;
            if (action != null) {
                action.run();
                rebuild();
            }
            MenuSlots.resync(this, clicker);
        }
    }

    /** 显示槽：不能放、不能拿。 */
    private static final class DisplaySlot extends Slot {
        DisplaySlot(net.minecraft.world.Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 数值与文案

    private static int leverageCap() {
        int configured = FuturesConfig.get().maxLeverage;
        return configured <= 0 ? HARD_LEVERAGE_CAP : Math.min(configured, HARD_LEVERAGE_CAP);
    }

    private static int inc(int value, int by) {
        return (int) Math.min(MAX_LOTS, (long) value + by);
    }

    private static int dec(int value, int by) {
        return (int) Math.max(1L, (long) value - by);
    }

    private static int incLeverage(int value, int by) {
        return (int) Math.min(leverageCap(), (long) value + by);
    }

    private static int decLeverage(int value, int by) {
        return (int) Math.max(1L, (long) value - by);
    }

    private static int poolCount(FuturesItem item) {
        Integer value = FuturesStore.pool().get(item.itemId.toLowerCase(Locale.ROOT));
        return value == null || value <= 0 ? 0 : value;
    }

    private static String changeColor(double percent) {
        return percent >= 0.0D ? "§c" : "§a";
    }

    private static String pnlColor(double value) {
        return value >= 0.0D ? "§a" : "§c";
    }

    private static String signedPercent(double value) {
        String text = String.format(Locale.ROOT, "%.2f", value);
        return (value >= 0.0D ? "+" : "") + text + "%";
    }

    private static String signedMoney(double value) {
        return (value >= 0.0D ? "+" : "") + MoneyService.format(value);
    }

    private static String money(double value) {
        return MoneyService.format(value);
    }

    private static String priceOrDash(double value) {
        return value > 0.0D && Double.isFinite(value)
                ? String.format(Locale.ROOT, "%.2f", value) : "—";
    }

    private static String percent(double ratio) {
        return String.format(Locale.ROOT, "%.0f%%", ratio * 100.0D);
    }

    private static ListTag loreTag(List<Component> lines) {
        ListTag tag = new ListTag();
        for (Component line : lines) {
            tag.add(StringTag.valueOf(Component.Serializer.toJson(line)));
        }
        return tag;
    }
}
