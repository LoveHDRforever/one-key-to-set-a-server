package com.oktsas.onekeytosetaserver.futures;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import com.oktsas.onekeytosetaserver.economy.MoneyService;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * {@code /futures …}：行情、开仓、平仓、持仓、还欠款，以及 {@code admin} 运维分支。
 *
 * <p>玩家命令 op0；{@code /futures admin …} 需要 op4。命令只做参数解析与转发，资金和数据的校验都在
 * {@link FuturesEngine} 里，失败时引擎自己会给玩家发消息，命令返回 0。</p>
 */
public final class FuturesCommands {

    private static final int MAX_LOTS = 1_000_000;
    private static final int MAX_LEVERAGE = 100_000;

    private static final SuggestionProvider<CommandSourceStack> ITEM_SUGGESTIONS =
            (context, builder) -> {
                for (FuturesItem item : FuturesItem.values()) {
                    builder.suggest(item.name().toLowerCase(Locale.ROOT));
                    builder.suggest(item.itemId);
                    builder.suggest(item.cnName);
                }
                return builder.buildFuture();
            };

    private static final SuggestionProvider<CommandSourceStack> MODE_SUGGESTIONS =
            (context, builder) -> {
                builder.suggest("现金");
                builder.suggest("实物");
                return builder.buildFuture();
            };

    private static final SuggestionProvider<CommandSourceStack> PERIOD_SUGGESTIONS =
            (context, builder) -> {
                for (FuturesChart.Period period : FuturesChart.Period.values()) {
                    builder.suggest(period.label);
                }
                return builder.buildFuture();
            };

    private static final SuggestionProvider<CommandSourceStack> PLAYER_SUGGESTIONS =
            (context, builder) -> {
                try {
                    for (ServerPlayer player : context.getSource().getServer().getPlayerList().getPlayers()) {
                        builder.suggest(player.getGameProfile().getName());
                    }
                } catch (Throwable ignored) {
                    // no server yet (command tree building in a test)
                }
                return builder.buildFuture();
            };

    private FuturesCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("futures")
                .executes(FuturesCommands::openOrList)
                .then(Commands.literal("quote")
                        .executes(ctx -> quote(ctx, null))
                        .then(Commands.argument("item", StringArgumentType.word())
                                .suggests(ITEM_SUGGESTIONS)
                                .executes(ctx -> quote(ctx, StringArgumentType.getString(ctx, "item")))))
                .then(trade(Commands.literal("long"), FuturesPosition.Side.LONG))
                .then(trade(Commands.literal("short"), FuturesPosition.Side.SHORT))
                .then(Commands.literal("close")
                        .then(Commands.argument("id", IntegerArgumentType.integer(1, Integer.MAX_VALUE))
                                .executes(ctx -> close(ctx, -1))
                                .then(Commands.argument("lots", IntegerArgumentType.integer(1, MAX_LOTS))
                                        .executes(ctx -> close(ctx,
                                                IntegerArgumentType.getInteger(ctx, "lots"))))))
                .then(Commands.literal("pos").executes(FuturesCommands::positions))
                .then(Commands.literal("pay").executes(FuturesCommands::pay))
                .then(Commands.literal("chart")
                        .executes(ctx -> chart(ctx, null, null))
                        .then(Commands.argument("item", StringArgumentType.word())
                                .suggests(ITEM_SUGGESTIONS)
                                .executes(ctx -> chart(ctx, StringArgumentType.getString(ctx, "item"), null))
                                .then(Commands.argument("period", StringArgumentType.word())
                                        .suggests(PERIOD_SUGGESTIONS)
                                        .executes(ctx -> chart(ctx,
                                                StringArgumentType.getString(ctx, "item"),
                                                StringArgumentType.getString(ctx, "period"))))))
                .then(Commands.literal("admin")
                        .requires(source -> source.hasPermission(4))
                        .then(Commands.literal("price")
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .suggests(ITEM_SUGGESTIONS)
                                        .then(Commands.argument("price", DoubleArgumentType.doubleArg(0.0001D))
                                                .executes(FuturesCommands::adminPrice))))
                        .then(Commands.literal("settle").executes(FuturesCommands::adminSettle))
                        .then(Commands.literal("reload").executes(FuturesCommands::adminReload))
                        .then(Commands.literal("unstick").executes(FuturesCommands::adminUnstick))
                        .then(Commands.literal("pool")
                                .executes(FuturesCommands::adminPool)
                                .then(Commands.literal("clear").executes(FuturesCommands::adminPoolClear)))
                        .then(Commands.literal("debt")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .suggests(PLAYER_SUGGESTIONS)
                                        .executes(FuturesCommands::adminDebt)))));
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> trade(
            com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> root,
            FuturesPosition.Side side) {
        return root.then(Commands.argument("item", StringArgumentType.word())
                .suggests(ITEM_SUGGESTIONS)
                .then(Commands.argument("lots", IntegerArgumentType.integer(1, MAX_LOTS))
                        .then(Commands.argument("leverage", IntegerArgumentType.integer(1, MAX_LEVERAGE))
                                .executes(ctx -> trade(ctx, side, FuturesPosition.Mode.CASH))
                                .then(Commands.argument("mode", StringArgumentType.word())
                                        .suggests(MODE_SUGGESTIONS)
                                        .executes(ctx -> trade(ctx, side, null))))));
    }

    // ------------------------------------------------------------------ 玩家命令

    /** {@code /futures}：玩家打开 GUI，控制台打印行情。 */
    private static int openOrList(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            return quote(ctx, null);
        }
        FuturesMenu.open(player);
        return 1;
    }

    /** {@code /futures quote [item]}：行情列表或单品详情。 */
    private static int quote(CommandContext<CommandSourceStack> ctx, String rawItem) {
        if (rawItem != null) {
            FuturesItem item = FuturesItem.byName(rawItem);
            if (item == null) {
                ctx.getSource().sendFailure(Component.translatable(
                        "futures.command.quote.no_item", rawItem, itemIds()));
                return 0;
            }
            ctx.getSource().sendSuccess(() -> detail(item), false);
            return 1;
        }
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("futures.command.quote.header", FuturesItem.UNIT));
        lines.add(Component.translatable("futures.command.quote.columns"));
        for (FuturesItem item : FuturesItem.values()) {
            double quote = FuturesMarket.quote(item);
            double change = FuturesMarket.changePercent(item, 1);
            lines.add(Component.translatable("futures.command.quote.row",
                    pad(item.cnName, 6), item.itemId));
            lines.add(Component.translatable("futures.command.quote.row_detail",
                    money(quote), money(FuturesMarket.official(item)),
                    changeColor(change), signedPercent(change), poolCount(item)));
        }
        lines.add(Component.translatable("futures.command.quote.footer_trade"));
        lines.add(Component.translatable("futures.command.quote.footer_ui"));
        lines.add(Component.translatable("futures.command.quote.footer_chart"));
        ctx.getSource().sendSuccess(() -> joinLines(lines), false);
        return FuturesItem.values().length;
    }

    /** 开仓：{@code modeArg == null} 表示没写，按现金交割；写了非法值则报错。 */
    private static int trade(CommandContext<CommandSourceStack> ctx, FuturesPosition.Side side,
                             FuturesPosition.Mode modeArg) {
        ServerPlayer player;
        try {
            player = ctx.getSource().getPlayerOrException();
        } catch (Exception e) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.player_only"));
            return 0;
        }
        FuturesItem item = FuturesItem.byName(StringArgumentType.getString(ctx, "item"));
        if (item == null) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.no_item", itemIds()));
            return 0;
        }
        int lots = IntegerArgumentType.getInteger(ctx, "lots");
        int leverage = IntegerArgumentType.getInteger(ctx, "leverage");
        FuturesPosition.Mode mode = modeArg;
        if (mode == null) {
            String raw = StringArgumentType.getString(ctx, "mode");
            mode = parseMode(raw);
            if (mode == null) {
                ctx.getSource().sendFailure(Component.translatable("futures.command.trade.bad_mode"));
                return 0;
            }
        }
        return FuturesEngine.open(player, item, side, lots, leverage, mode) ? 1 : 0;
    }

    /** 平仓；{@code lots <= 0} 表示全平。 */
    private static int close(CommandContext<CommandSourceStack> ctx, int lots) {
        ServerPlayer player;
        try {
            player = ctx.getSource().getPlayerOrException();
        } catch (Exception e) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.player_only"));
            return 0;
        }
        int id = IntegerArgumentType.getInteger(ctx, "id");
        return FuturesEngine.close(player, id, lots) ? 1 : 0;
    }

    /** {@code /futures pos}：我的持仓 + 负余额（欠款）。 */
    private static int positions(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.player_only"));
            return 0;
        }
        List<FuturesPosition> positions = FuturesEngine.positionsOf(player.getUUID());
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("futures.command.positions.header", positions.size()));
        for (FuturesPosition position : positions) {
            FuturesItem item = FuturesItem.byItemId(position.itemId);
            double quote = item == null ? 0.0D : FuturesMarket.quote(item);
            double pnl = position.unrealized(quote);
            double liq = position.liquidationPrice();
            lines.add(Component.translatable("futures.command.positions.row",
                    position.id,
                    item == null ? position.itemId : item.cnName,
                    Component.translatable(position.sideEnum() == FuturesPosition.Side.LONG
                            ? "futures.side.long_colored" : "futures.side.short_colored"),
                    position.lots, position.leverage));
            lines.add(Component.translatable("futures.command.positions.details",
                    money(position.entryPrice), money(quote),
                    money(position.margin), money(position.equity(quote))));
            lines.add(Component.translatable("futures.command.positions.pnl",
                    pnlColor(pnl), signedMoney(pnl), liq > 0.0D ? money(liq) : "—",
                    position.expiryDay,
                    Component.translatable(position.modeEnum() == FuturesPosition.Mode.PHYSICAL
                            ? "futures.mode.physical" : "futures.mode.cash")));
        }
        double debt = FuturesEngine.debtOf(player.getUUID());
        double balance = MoneyService.get(player.getServer(), player.getUUID());
        MutableComponent balanceLine = Component.translatable("futures.command.positions.balance",
                balance < 0.0D ? "§c" : "§f", MoneyService.format(balance));
        if (debt > 0.0D) {
            balanceLine.append(Component.translatable("futures.command.positions.debt_note"));
        }
        lines.add(balanceLine);
        if (positions.isEmpty()) {
            lines.add(Component.translatable("futures.command.positions.empty"));
        }
        ctx.getSource().sendSuccess(() -> joinLines(lines), false);
        return positions.size();
    }

    /** {@code /futures pay}：兼容旧版，解释"欠款已自动扣除"。 */
    private static int pay(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.player_only"));
            return 0;
        }
        return FuturesEngine.repay(player) ? 1 : 0;
    }

    /** {@code /futures chart [标的] [周期]}：默认铁锭 / 5 分钟，交给客户端附属画格子 K 线。 */
    private static int chart(CommandContext<CommandSourceStack> ctx, String rawItem, String rawPeriod) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.player_only"));
            return 0;
        }
        if (!FuturesChartNet.clientHasAddon(player)) {
            ctx.getSource().sendFailure(Component.translatable("futures.chart.missing_addon"));
            return 0;
        }
        FuturesItem item = rawItem == null ? FuturesItem.IRON_INGOT : FuturesItem.byName(rawItem);
        if (item == null) {
            ctx.getSource().sendFailure(Component.translatable(
                    "futures.command.quote.no_item", rawItem, itemIds()));
            return 0;
        }
        FuturesChart.Period period = rawPeriod == null ? FuturesChart.Period.M5
                : FuturesChart.Period.byId(rawPeriod);
        if (period == null) {
            ctx.getSource().sendFailure(Component.translatable(
                    "futures.command.chart.bad_period", rawPeriod));
            return 0;
        }
        FuturesChartNet.open(player, item, period);
        return 1;
    }

    // ------------------------------------------------------------------ admin (op4)

    private static int adminPrice(CommandContext<CommandSourceStack> ctx) {
        FuturesItem item = FuturesItem.byName(StringArgumentType.getString(ctx, "item"));
        if (item == null) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.no_item", itemIds()));
            return 0;
        }
        double price = DoubleArgumentType.getDouble(ctx, "price");
        FuturesMarket.adminSetPrice(item, price);
        OneKeyToSetAServer.LOGGER.info("[Futures] {} 用 admin price 把 {} 的当前价格改为 {}",
                ctx.getSource().getTextName(), item.itemId, price);
        ctx.getSource().sendSuccess(() -> Component.translatable("futures.command.admin.price_done",
                item.cnName, money(FuturesMarket.quote(item))), true);
        return 1;
    }

    private static int adminSettle(CommandContext<CommandSourceStack> ctx) {
        int day = FuturesStore.gameDay();
        if (FuturesStore.ledger().lastSettledDay >= day) {
            ctx.getSource().sendSuccess(() -> Component.translatable(
                    "futures.command.admin.settle_already", day, FuturesStore.ledger().lastSettledDay), false);
            return 0;
        }
        FuturesEngine.settleDay(ctx.getSource().getServer(), day);
        ctx.getSource().sendSuccess(() -> Component.translatable("futures.command.admin.settle_done", day), true);
        return 1;
    }

    private static int adminReload(CommandContext<CommandSourceStack> ctx) {
        try {
            FuturesConfig.load(FuturesStore.dir());
            FuturesMarket.initFromConfig();
            FuturesConfig cfg = FuturesConfig.get();
            Component cap = cfg.maxLeverage <= 0
                    ? Component.translatable("futures.command.admin.reload_no_limit")
                    : Component.literal(String.valueOf(cfg.maxLeverage));
            Component physical = Component.translatable(cfg.enablePhysicalDelivery
                    ? "futures.common.on" : "futures.common.off");
            String fee = String.format(Locale.ROOT, "%.0f%%", cfg.feeRate * 100.0D);
            ctx.getSource().sendSuccess(() -> Component.translatable("futures.command.admin.reload_done",
                    fee, cfg.defaultTermDays, cap, physical), true);
            return 1;
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("[Futures] admin reload 失败", t);
            ctx.getSource().sendFailure(Component.translatable("futures.command.admin.reload_failed"));
            return 0;
        }
    }

    private static int adminUnstick(CommandContext<CommandSourceStack> ctx) {
        FuturesStore.unstick();
        ctx.getSource().sendSuccess(() -> Component.translatable("futures.command.admin.unstick_done"), true);
        return 1;
    }

    private static int adminPool(CommandContext<CommandSourceStack> ctx) {
        Map<String, Integer> pool = FuturesStore.pool();
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("futures.command.admin.pool_header", pool.size()));
        if (pool.isEmpty()) {
            lines.add(Component.translatable("futures.command.admin.pool_empty"));
        } else {
            long total = 0;
            for (Map.Entry<String, Integer> entry : pool.entrySet()) {
                FuturesItem item = FuturesItem.byItemId(entry.getKey());
                lines.add(Component.translatable("futures.command.admin.pool_entry",
                        item == null ? entry.getKey() : item.cnName, entry.getKey(), entry.getValue()));
                total += Math.max(0, entry.getValue());
            }
            lines.add(Component.translatable("futures.command.admin.pool_total", total));
        }
        lines.add(Component.translatable("futures.command.admin.pool_hint"));
        ctx.getSource().sendSuccess(() -> joinLines(lines), false);
        return pool.size();
    }

    private static int adminPoolClear(CommandContext<CommandSourceStack> ctx) {
        if (!FuturesStore.deliveryAllowed()) {
            ctx.getSource().sendFailure(Component.translatable("futures.command.admin.pool_locked"));
            return 0;
        }
        int before = FuturesStore.pool().size();
        FuturesStore.pool().clear();
        FuturesStore.savePool();
        OneKeyToSetAServer.LOGGER.warn("[Futures] {} 清空了系统交割池（原有 {} 种物品）",
                ctx.getSource().getTextName(), before);
        ctx.getSource().sendSuccess(() -> Component.translatable(
                "futures.command.admin.pool_cleared", before), true);
        return 1;
    }

    private static int adminDebt(CommandContext<CommandSourceStack> ctx) {
        String raw = StringArgumentType.getString(ctx, "player");
        UUID id = null;
        ServerPlayer online = ctx.getSource().getServer().getPlayerList().getPlayerByName(raw);
        if (online != null) {
            id = online.getUUID();
        } else {
            try {
                id = UUID.fromString(raw);
            } catch (Throwable ignored) {
                // not a UUID either
            }
        }
        if (id == null) {
            ctx.getSource().sendFailure(Component.translatable(
                    "futures.command.admin.debt_no_player", raw));
            return 0;
        }
        double debt = FuturesEngine.debtOf(id);
        String name = online != null ? online.getGameProfile().getName() : id.toString();
        final String who = name;
        final double amount = debt;
        ctx.getSource().sendSuccess(() -> amount > 0.0D
                ? Component.translatable("futures.command.admin.debt_has", who, MoneyService.format(amount))
                : Component.translatable("futures.command.admin.debt_none", who), false);
        return amount > 0.0D ? 1 : 0;
    }

    // ------------------------------------------------------------------ 工具

    private static FuturesPosition.Mode parseMode(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        if ("cash".equals(key) || "现金".equals(key)) {
            return FuturesPosition.Mode.CASH;
        }
        if ("physical".equals(key) || "实物".equals(key)) {
            return FuturesPosition.Mode.PHYSICAL;
        }
        return null;
    }

    private static Component detail(FuturesItem item) {
        double quote = FuturesMarket.quote(item);
        double official = FuturesMarket.official(item);
        double change = FuturesMarket.changePercent(item, 1);
        double vwap = FuturesStats.todaysVwap(item);
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("futures.command.detail.header", item.cnName, item.itemId));
        lines.add(Component.translatable("futures.command.detail.price", money(quote)));
        lines.add(Component.translatable("futures.command.detail.official", money(official)));
        lines.add(Component.translatable("futures.command.detail.change",
                changeColor(change), signedPercent(change)));
        lines.add(Component.translatable("futures.command.detail.vwap",
                vwap > 0.0D ? Component.literal(money(vwap))
                        : Component.translatable("futures.common.no_trades")));
        lines.add(Component.translatable("futures.command.detail.pool", poolCount(item)));
        lines.add(Component.translatable("futures.command.detail.unit",
                FuturesItem.UNIT, money(quote * FuturesItem.UNIT)));
        lines.add(Component.translatable("futures.command.detail.trade_hint", suggestName(item)));
        return joinLines(lines);
    }

    private static Component joinLines(List<Component> lines) {
        MutableComponent text = Component.empty();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                text.append("\n");
            }
            text.append(lines.get(i));
        }
        return text;
    }

    private static String itemIds() {
        StringBuilder sb = new StringBuilder();
        for (FuturesItem item : FuturesItem.values()) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(item.name().toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    private static String suggestName(FuturesItem item) {
        return item.name().toLowerCase(Locale.ROOT);
    }

    private static int poolCount(FuturesItem item) {
        Integer value = FuturesStore.pool().get(item.itemId.toLowerCase(Locale.ROOT));
        return value == null || value <= 0 ? 0 : value;
    }

    private static String money(double value) {
        return MoneyService.format(value);
    }

    private static String changeColor(double percent) {
        return percent >= 0.0D ? "§c" : "§a";
    }

    private static String pnlColor(double value) {
        return value >= 0.0D ? "§a" : "§c";
    }

    private static String signedPercent(double value) {
        return (value >= 0.0D ? "+" : "") + String.format(Locale.ROOT, "%.2f", value) + "%";
    }

    private static String signedMoney(double value) {
        return (value >= 0.0D ? "+" : "") + MoneyService.format(value);
    }

    private static String pad(String text, int width) {
        StringBuilder sb = new StringBuilder(text == null ? "" : text);
        while (sb.length() < width) {
            sb.append(' ');
        }
        return sb.toString();
    }
}
