package com.oktsas.onekeytosetaserver.futures;

import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.eventbus.api.Event;

import java.util.UUID;

/**
 * 期货对外广播的五个 Forge 事件，全部挂在 {@code MinecraftForge.EVENT_BUS} 上（服务端）。
 *
 * <p>因为一个 .java 文件只能有一个 public 顶层类，五个事件以 <b>静态嵌套类</b> 的形式集中在这里，
 * 外部按 {@code FuturesEvents.FuturesLiquidationEvent} 引用；KubeJS 用
 * {@code ForgeEvents.onEvent('com.oktsas.onekeytosetaserver.futures.FuturesEvents$FuturesLiquidationEvent', ...)}
 * 监听。字段名与 {@code 05-futures-contract.md} 第 10 节一致。</p>
 *
 * <p><b>这里是外部玩法的挂载点</b>：其它 mod / KubeJS 脚本可以监听这些事件来接入自己的惩罚、
 * 广播、成就或商店联动。引擎只负责 post，不假设有人监听。</p>
 */
public final class FuturesEvents {

    private FuturesEvents() {
    }

    /** 保证金不足、已进入强平队列的瞬间（“催缴”提示用）。 */
    public static class FuturesMarginCallEvent extends Event {
        public final ServerPlayer player;
        public final FuturesPosition position;
        public final double equity;
        public final double maintenance;

        public FuturesMarginCallEvent(ServerPlayer player, FuturesPosition position,
                                      double equity, double maintenance) {
            this.player = player;
            this.position = position;
            this.equity = equity;
            this.maintenance = maintenance;
        }
    }

    /** 强平执行完毕且保证金还有剩余（正常爆仓）。 */
    public static class FuturesLiquidationEvent extends Event {
        public final ServerPlayer player;
        public final FuturesPosition position;
        /** 本笔的浮亏（正数），已实现。 */
        public final double loss;
        /** 实际退还给玩家的钱（扣除手续费、抵扣欠款之后）。 */
        public final double returned;

        public FuturesLiquidationEvent(ServerPlayer player, FuturesPosition position,
                                       double loss, double returned) {
            this.player = player;
            this.position = position;
            this.loss = loss;
            this.returned = returned;
        }
    }

    /** 穿仓：保证金全损，差额记为欠款。{@code debt} 是本次新增的欠款额。 */
    public static class FuturesBankruptcyEvent extends Event {
        public final ServerPlayer player;
        public final FuturesPosition position;
        public final double debt;

        public FuturesBankruptcyEvent(ServerPlayer player, FuturesPosition position, double debt) {
            this.player = player;
            this.position = position;
            this.debt = debt;
        }
    }

    /** 每日 04:00 结算摘要。 */
    public static class FuturesSettlementEvent extends Event {
        public final int gameDay;
        public final int settled;
        public final double totalPnl;

        public FuturesSettlementEvent(int gameDay, int settled, double totalPnl) {
            this.gameDay = gameDay;
            this.settled = settled;
            this.totalPnl = totalPnl;
        }
    }

    /**
     * 实物交割完成。{@code shortfall} 是系统补足/折现的缺口（由交割实现统计，
     * 引擎发事件时填 0，具体数值以 {@code FuturesDelivery} 的日志为准）。
     */
    public static class FuturesDeliveryEvent extends Event {
        public final UUID player;
        public final String itemId;
        public final int qty;
        public final String mode;
        public final double shortfall;

        public FuturesDeliveryEvent(UUID player, String itemId, int qty, String mode, double shortfall) {
            this.player = player;
            this.itemId = itemId;
            this.qty = qty;
            this.mode = mode;
            this.shortfall = shortfall;
        }
    }
}
