package com.oktsas.chart;

import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.fml.LogicalSide;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The client half of the {@code onekeytosetaserver:chart} channel (contract section 2).
 *
 * <p>This addon is the only side that registers the channel in a client process; the server mod registers it
 * only on a dedicated server. The channel version string is accepted unconditionally because the real version
 * negotiation happens in the {@code protocol} field, which lets the server answer with
 * {@code ChartError(VERSION)} instead of the connection being refused by {@link NetworkRegistry}.</p>
 */
public final class ChartNetwork {

    public static final String CHANNEL_PATH = "chart";
    public static final String CHANNEL_NAME = "onekeytosetaserver:chart";
    public static final int PROTOCOL = 1;

    private static final String VERSION = "1";

    private static final int ID_OPEN_CHART = 0;
    private static final int ID_CHART_DATA = 1;
    private static final int ID_CHART_ERROR = 2;
    /** Logically C2S index 0; a {@link SimpleChannel} has a single index space, so it continues after the S2C ids. */
    private static final int ID_REQUEST_CHART = 3;

    private static final int MAX_STRING = 64;
    private static final int MAX_CANDLES = 4096;

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation("onekeytosetaserver", CHANNEL_PATH),
            () -> VERSION, version -> true, version -> true);

    private static boolean registered;

    private ChartNetwork() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        CHANNEL.registerMessage(ID_OPEN_CHART, OpenChart.class, OpenChart::encode, OpenChart::decode,
                OpenChart::handle);
        CHANNEL.registerMessage(ID_CHART_DATA, ChartData.class, ChartData::encode, ChartData::decode,
                ChartData::handle);
        CHANNEL.registerMessage(ID_CHART_ERROR, ChartError.class, ChartError::encode, ChartError::decode,
                ChartError::handle);
        CHANNEL.registerMessage(ID_REQUEST_CHART, RequestChart.class, RequestChart::encode, RequestChart::decode,
                RequestChart::handle);
        LOGGER.info("[OktsasChart] channel {} registered (protocol {})", CHANNEL_NAME, PROTOCOL);
    }

    /** Asks the server for one page of candles; silently does nothing while not connected. */
    public static void request(String itemId, String period, int page) {
        try {
            if (Minecraft.getInstance().getConnection() == null) {
                return;
            }
            CHANNEL.sendToServer(new RequestChart(itemId == null ? "" : itemId,
                    period == null ? "" : period, page, PROTOCOL));
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] could not send RequestChart: {}", t.toString());
        }
    }

    private static boolean isClientbound(NetworkEvent.Context context) {
        return context.getDirection().getReceptionSide() == LogicalSide.CLIENT;
    }

    /** S2C 0: the server asked us to open / retarget the chart window. */
    public record OpenChart(String itemId, String period) {

        public static void encode(OpenChart message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.itemId, MAX_STRING);
            buffer.writeUtf(message.period, MAX_STRING);
        }

        public static OpenChart decode(FriendlyByteBuf buffer) {
            return new OpenChart(buffer.readUtf(MAX_STRING), buffer.readUtf(MAX_STRING));
        }

        public static void handle(OpenChart message, Supplier<NetworkEvent.Context> supplier) {
            NetworkEvent.Context context = supplier.get();
            context.setPacketHandled(true);
            if (!isClientbound(context)) {
                return;
            }
            context.enqueueWork(() -> {
                try {
                    Minecraft minecraft = Minecraft.getInstance();
                    if (minecraft.screen instanceof ChartScreen screen) {
                        screen.updateTarget(message.itemId(), message.period());
                    } else {
                        minecraft.setScreen(new ChartScreen(message.itemId(), message.period()));
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[OktsasChart] could not open chart screen: {}", t.toString());
                }
            });
        }
    }

    /** S2C 1: one page of candles, old to new. */
    public record ChartData(String itemId, String period, int page, int totalPages, int protocol,
                            List<ChartCandle> candles) {

        public static void encode(ChartData message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.itemId, MAX_STRING);
            buffer.writeUtf(message.period, MAX_STRING);
            buffer.writeInt(message.page);
            buffer.writeInt(message.totalPages);
            buffer.writeInt(message.protocol);
            List<ChartCandle> candles = message.candles == null ? List.of() : message.candles;
            buffer.writeInt(candles.size());
            for (ChartCandle candle : candles) {
                candle.write(buffer);
            }
        }

        public static ChartData decode(FriendlyByteBuf buffer) {
            String itemId = buffer.readUtf(MAX_STRING);
            String period = buffer.readUtf(MAX_STRING);
            int page = buffer.readInt();
            int totalPages = buffer.readInt();
            int protocol = buffer.readInt();
            int count = Math.max(0, Math.min(buffer.readInt(), MAX_CANDLES));
            List<ChartCandle> candles = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                candles.add(ChartCandle.read(buffer));
            }
            return new ChartData(itemId, period, page, totalPages, protocol, candles);
        }

        public static void handle(ChartData message, Supplier<NetworkEvent.Context> supplier) {
            NetworkEvent.Context context = supplier.get();
            context.setPacketHandled(true);
            if (!isClientbound(context)) {
                return;
            }
            context.enqueueWork(() -> {
                try {
                    if (message.protocol() != PROTOCOL) {
                        LOGGER.warn("[OktsasChart] ignoring ChartData with protocol {} (expected {})",
                                message.protocol(), PROTOCOL);
                        return;
                    }
                    if (Minecraft.getInstance().screen instanceof ChartScreen screen) {
                        screen.acceptData(message.itemId(), message.period(), message.page(),
                                message.totalPages(), message.candles());
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[OktsasChart] could not apply ChartData: {}", t.toString());
                }
            });
        }
    }

    /** S2C 2: {@code NO_ADDON} / {@code VERSION} / {@code NO_DATA} / {@code BAD_REQUEST}. */
    public record ChartError(String code) {

        public static void encode(ChartError message, FriendlyByteBuf buffer) {
            buffer.writeUtf(message.code == null ? "" : message.code, MAX_STRING);
        }

        public static ChartError decode(FriendlyByteBuf buffer) {
            return new ChartError(buffer.readUtf(MAX_STRING));
        }

        public static void handle(ChartError message, Supplier<NetworkEvent.Context> supplier) {
            NetworkEvent.Context context = supplier.get();
            context.setPacketHandled(true);
            if (!isClientbound(context)) {
                return;
            }
            String code = message.code() == null ? "" : message.code();
            Component text = switch (code) {
                case "VERSION" -> Component.translatable("oktsas_chart.error.version")
                        .withStyle(ChatFormatting.RED);
                case "NO_DATA" -> Component.translatable("oktsas_chart.error.no_data")
                        .withStyle(ChatFormatting.YELLOW);
                case "BAD_REQUEST" -> Component.translatable("oktsas_chart.error.bad_request")
                        .withStyle(ChatFormatting.RED);
                case "NO_ADDON" -> Component.translatable("oktsas_chart.error.no_addon")
                        .withStyle(ChatFormatting.RED);
                default -> Component.translatable("oktsas_chart.error.unknown", code)
                        .withStyle(ChatFormatting.RED);
            };
            context.enqueueWork(() -> {
                try {
                    LocalPlayer player = Minecraft.getInstance().player;
                    if (player != null) {
                        player.displayClientMessage(text, false);
                    } else {
                        LOGGER.info("[OktsasChart] {}", text.getString());
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[OktsasChart] could not show chart error: {}", t.toString());
                }
            });
        }
    }

    /** C2S 0: request one page; {@code page} 0 is the newest page. */
    public record RequestChart(String itemId, String period, int page, int protocol) {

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

        public static void handle(RequestChart message, Supplier<NetworkEvent.Context> supplier) {
            NetworkEvent.Context context = supplier.get();
            context.setPacketHandled(true);
            LOGGER.debug("[OktsasChart] RequestChart arrived on the {} side; nothing to do here",
                    context.getDirection().getReceptionSide());
        }
    }
}
