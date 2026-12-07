package com.oktsas.chart;

import com.mojang.logging.LogUtils;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

/**
 * Client side K-line addon for <b>onekeytosetaserver</b>: draws the futures chart window.
 *
 * <p>{@code mods.toml} marks this mod {@code clientSideOnly}; the constructor still guards on
 * {@link FMLEnvironment#dist} so no client class is ever touched outside a client process. The channel is
 * registered during {@code FMLClientSetupEvent} because this jar is the only owner of
 * {@code onekeytosetaserver:chart} on a client.</p>
 */
@Mod(ChartBridge.MODID)
@Mod.EventBusSubscriber(modid = ChartBridge.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ChartBridge {

    public static final String MODID = "oktsas_chart";
    public static final String LOG_PREFIX = "[OktsasChart]";
    public static final Logger LOGGER = LogUtils.getLogger();

    public ChartBridge() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        LOGGER.info("{} loading - client side K-line addon for onekeytosetaserver", LOG_PREFIX);
    }

    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        event.enqueueWork(() -> {
            try {
                ChartNetwork.register();
            } catch (Throwable t) {
                LOGGER.error("{} could not register the chart channel", LOG_PREFIX, t);
            }
        });
    }
}
