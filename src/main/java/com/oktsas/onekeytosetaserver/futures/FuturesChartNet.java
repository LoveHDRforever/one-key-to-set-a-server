package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * K 线通道 {@code onekeytosetaserver:chart} 的服务端一侧（见 {@code docs/agent-notes/07-chart-contract.md} 第 2、3 节）。
 *
 * <h2>谁注册这个通道</h2>
 * <p>客户端附属 {@code oktsas_chart} 在客户端注册并接收；服务端只在<b>专用服务器</b>注册（{@link #register()}）。
 * 客户端进程里的主 mod 什么都不注册，否则同一个通道名会被注册两次，Forge 直接拒绝启动 - 与
 * {@code ChatButtonNetwork} 遇到的是同一个坑，所以这里的规则是硬性的。</p>
 *
 * <p>通道对象懒加载：静态初始化会在类加载时就建好通道，可能早于 {@link #register()} 的判断。</p>
 *
 * <p>所有对外方法都不抛异常；发送前一律检查 {@code player} 与 {@code player.connection}。</p>
 */
public final class FuturesChartNet {

    public static final String CHANNEL = "onekeytosetaserver:chart";
    public static final int PROTOCOL = 1;

    /** 消息索引，必须与客户端附属一致。 */
    public static final int ID_OPEN_CHART = 0;
    public static final int ID_CHART_DATA = 1;
    public static final int ID_CHART_ERROR = 2;
    public static final int ID_REQUEST_CHART = 3;

    /** 字符串字段上限。 */
    private static final int MAX_STRING = 64;
    /** 单包蜡烛数量上限（一页 60 根，留足余量）。 */
    private static final int MAX_CANDLES = 4096;

    private static final String PREFIX = "[Futures][ChartNet]";

    private static SimpleChannel channel;
    private static boolean registered;

    private FuturesChartNet() {
    }

    private static SimpleChannel channel() {
        if (channel == null) {
            String version = Integer.toString(PROTOCOL);
            channel = NetworkRegistry.newSimpleChannel(
                    new ResourceLocation(CHANNEL),
                    () -> version, v -> true, v -> true);
        }
        return channel;
    }

    // ------------------------------------------------------------------ 注册

    /**
     * 注册通道与四条消息；幂等。只在专用服务器真正注册，客户端/单机主 mod 里是 no-op，
     * 把通道名留给附属。
     */
    public static void register() {
        try {
            if (FMLEnvironment.dist != Dist.DEDICATED_SERVER) {
                OneKeyToSetAServer.LOGGER.debug("{} 当前不是专用服务器，不注册 {}（由客户端附属负责）",
                        PREFIX, CHANNEL);
                return;
            }
            if (registered) {
                return;
            }
            SimpleChannel ch = channel();
            ch.registerMessage(ID_OPEN_CHART, OpenChart.class, OpenChart::encode, OpenChart::decode,
                    OpenChart::handle);
            ch.registerMessage(ID_CHART_DATA, ChartData.class, ChartData::encode, ChartData::decode,
                    ChartData::handle);
            ch.registerMessage(ID_CHART_ERROR, ChartError.class, ChartError::encode, ChartError::decode,
                    ChartError::handle);
            ch.registerMessage(ID_REQUEST_CHART, RequestChart.class, RequestChart::encode, RequestChart::decode,
                    RequestChart::handle);
            registered = true;
            OneKeyToSetAServer.LOGGER.info("{} 已在专用服务器注册通道 {}（协议 {}）", PREFIX, CHANNEL, PROTOCOL);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.error("{} 注册通道 {} 失败（K 线不可用，其余功能不受影响）",
                    PREFIX, CHANNEL, t);
        }
    }

    // ------------------------------------------------------------------ 对外发送

    /** 客户端是否装了附属（即是否在该通道上握手过）。任何异常都当作没有。 */
    public static boolean clientHasAddon(ServerPlayer player) {
        if (player == null || player.connection == null) {
            return false;
        }
        try {
            return channel().isRemotePresent(player.connection.connection);
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.debug("{} 无法判断客户端是否装了附属：{}", PREFIX, t.toString());
            return false;
        }
    }

    /** 通知客户端打开 K 线界面；随后客户端自己发 {@code RequestChart} 要数据。 */
    public static void open(ServerPlayer player, FuturesItem item, FuturesChart.Period period) {
        if (player == null || player.connection == null) {
            return;
        }
        if (item == null || period == null) {
            sendError(player, "BAD_REQUEST");
            return;
        }
        try {
            bootstrap(player);
            channel().send(PacketDistributor.PLAYER.with(() -> player),
                    new OpenChart(item.itemId, period.id));
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.warn("{} 向 {} 发送 OpenChart 失败：{}", PREFIX,
                    player.getGameProfile().getName(), t.toString());
        }
    }

    /** 发一页蜡烛；{@code page < 0} 取 0，超出范围夹到最后一页。 */
    public static void sendPage(ServerPlayer player, FuturesItem item, FuturesChart.Period period, int page) {
        if (player == null || player.connection == null) {
            return;
        }
        if (item == null || period == null) {
            sendError(player, "BAD_REQUEST");
            return;
        }
        try {
            bootstrap(player);
            int totalPages = FuturesChart.pageCount(item, period);
            if (totalPages <= 0) {
                sendError(player, "NO_DATA");
                return;
            }
            int index = page < 0 ? 0 : Math.min(page, totalPages - 1);
            List<FuturesChart.Candle> candles = FuturesChart.page(item, period, index);
            if (candles == null) {
                candles = Collections.emptyList();
            }
            if (candles.size() > MAX_CANDLES) {
                candles = new ArrayList<>(candles.subList(0, MAX_CANDLES));
            }
            channel().send(PacketDistributor.PLAYER.with(() -> player),
                    new ChartData(item.itemId, period.id, index, totalPages, PROTOCOL, candles));
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.warn("{} 向 {} 发送 ChartData 失败：{}", PREFIX,
                    player.getGameProfile().getName(), t.toString());
        }
    }

    /** 发错误码：{@code NO_ADDON} / {@code VERSION} / {@code NO_DATA} / {@code BAD_REQUEST}。 */
    public static void sendError(ServerPlayer player, String code) {
        if (player == null || player.connection == null) {
            return;
        }
        try {
            channel().send(PacketDistributor.PLAYER.with(() -> player),
                    new ChartError(code == null ? "BAD_REQUEST" : code));
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.debug("{} 向 {} 发送 ChartError({}) 失败：{}", PREFIX,
                    player.getGameProfile().getName(), code, t.toString());
        }
    }

    /** 发数据前保证蜡烛已从磁盘恢复（幂等，失败也不阻断）。 */
    private static void bootstrap(ServerPlayer player) {
        try {
            MinecraftServer server = player == null ? null : player.getServer();
            if (server != null) {
                FuturesChart.bootstrap(server);
            }
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.debug("{} 读取蜡烛数据失败（按空处理）：{}", PREFIX, t.toString());
        }
    }

    // ------------------------------------------------------------------ 消息

    /** S2C 0：打开界面。 */
    public static final class OpenChart {

        public final String itemId;
        public final String period;

        public OpenChart(String itemId, String period) {
            this.itemId = itemId == null ? "" : itemId;
            this.period = period == null ? "" : period;
        }

        public static void encode(OpenChart message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.itemId, MAX_STRING);
            buffer.writeUtf(message.period, MAX_STRING);
        }

        public static OpenChart decode(FriendlyByteBuf buffer) {
            return new OpenChart(buffer.readUtf(MAX_STRING), buffer.readUtf(MAX_STRING));
        }

        public static void handle(OpenChart message, Supplier<NetworkEvent.Context> context) {
            // S2C：接收方是客户端附属，服务端里这条处理器不会被执行。
            context.get().setPacketHandled(true);
        }
    }

    /** S2C 1：一页蜡烛，旧→新。 */
    public static final class ChartData {

        public final String itemId;
        public final String period;
        public final int page;
        public final int totalPages;
        public final int protocol;
        public final List<FuturesChart.Candle> candles;

        public ChartData(String itemId, String period, int page, int totalPages, int protocol,
                         List<FuturesChart.Candle> candles) {
            this.itemId = itemId == null ? "" : itemId;
            this.period = period == null ? "" : period;
            this.page = page;
            this.totalPages = totalPages;
            this.protocol = protocol;
            this.candles = candles == null ? Collections.emptyList() : candles;
        }

        public static void encode(ChartData message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.itemId, MAX_STRING);
            buffer.writeUtf(message.period, MAX_STRING);
            // int (not varint): the addon codec uses writeInt/readInt for every numeric field
            buffer.writeInt(message.page);
            buffer.writeInt(message.totalPages);
            buffer.writeInt(message.protocol);
            int count = message.candles == null ? 0 : message.candles.size();
            if (count > MAX_CANDLES) {
                count = MAX_CANDLES;
            }
            buffer.writeInt(count);
            for (int i = 0; i < count; i++) {
                FuturesChart.Candle candle = message.candles.get(i);
                if (candle == null) {
                    buffer.writeLong(0L);
                    for (int k = 0; k < 5; k++) {
                        buffer.writeDouble(0.0D);
                    }
                    continue;
                }
                buffer.writeLong(candle.t);
                buffer.writeDouble(candle.o);
                buffer.writeDouble(candle.h);
                buffer.writeDouble(candle.l);
                buffer.writeDouble(candle.c);
                buffer.writeDouble(candle.v);
            }
        }

        public static ChartData decode(FriendlyByteBuf buffer) {
            String itemId = buffer.readUtf(MAX_STRING);
            String period = buffer.readUtf(MAX_STRING);
            int page = buffer.readInt();
            int totalPages = buffer.readInt();
            int protocol = buffer.readInt();
            int count = buffer.readInt();
            if (count < 0 || count > MAX_CANDLES) {
                throw new IllegalArgumentException("ChartData 蜡烛数量非法: " + count);
            }
            List<FuturesChart.Candle> candles = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                FuturesChart.Candle candle = new FuturesChart.Candle();
                candle.t = buffer.readLong();
                candle.o = buffer.readDouble();
                candle.h = buffer.readDouble();
                candle.l = buffer.readDouble();
                candle.c = buffer.readDouble();
                candle.v = buffer.readDouble();
                candles.add(candle);
            }
            return new ChartData(itemId, period, page, totalPages, protocol, candles);
        }

        public static void handle(ChartData message, Supplier<NetworkEvent.Context> context) {
            // S2C：接收方是客户端附属，服务端里这条处理器不会被执行。
            context.get().setPacketHandled(true);
        }
    }

    /** S2C 2：错误提示。 */
    public static final class ChartError {

        public final String code;

        public ChartError(String code) {
            this.code = code == null ? "BAD_REQUEST" : code;
        }

        public static void encode(ChartError message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.code, MAX_STRING);
        }

        public static ChartError decode(FriendlyByteBuf buffer) {
            return new ChartError(buffer.readUtf(MAX_STRING));
        }

        public static void handle(ChartError message, Supplier<NetworkEvent.Context> context) {
            // S2C：接收方是客户端附属，服务端里这条处理器不会被执行。
            context.get().setPacketHandled(true);
        }
    }

    /** C2S 3：客户端请求某标的某周期的一页数据。 */
    public static final class RequestChart {

        public final String itemId;
        public final String period;
        public final int page;
        public final int protocol;

        public RequestChart(String itemId, String period, int page, int protocol) {
            this.itemId = itemId == null ? "" : itemId;
            this.period = period == null ? "" : period;
            this.page = page;
            this.protocol = protocol;
        }

        public static void encode(RequestChart message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.itemId, MAX_STRING);
            buffer.writeUtf(message.period, MAX_STRING);
            buffer.writeInt(message.page);
            buffer.writeInt(message.protocol);
        }

        public static RequestChart decode(FriendlyByteBuf buffer) {
            return new RequestChart(buffer.readUtf(MAX_STRING), buffer.readUtf(MAX_STRING),
                    buffer.readInt(), buffer.readInt());
        }

        public static void handle(RequestChart message, Supplier<NetworkEvent.Context> context) {
            NetworkEvent.Context ctx = context.get();
            ctx.enqueueWork(() -> {
                try {
                    ServerPlayer player = ctx.getSender();
                    if (player == null) {
                        return;
                    }
                    if (message.protocol != PROTOCOL) {
                        sendError(player, "VERSION");
                        return;
                    }
                    FuturesItem item = FuturesItem.byItemId(message.itemId);
                    FuturesChart.Period period = FuturesChart.Period.byId(message.period);
                    if (item == null || period == null) {
                        sendError(player, "BAD_REQUEST");
                        return;
                    }
                    sendPage(player, item, period, message.page);
                } catch (Throwable t) {
                    OneKeyToSetAServer.LOGGER.warn("{} 处理 RequestChart 失败：{}", PREFIX, t.toString());
                }
            });
            ctx.setPacketHandled(true);
        }
    }
}
