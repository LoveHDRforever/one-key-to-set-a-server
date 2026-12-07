package com.oktsas.chart;

import net.minecraft.network.FriendlyByteBuf;

/**
 * One candle of the server side OHLC ring buffer. Field names match the server contract, the network form is
 * {@code long t} followed by the five doubles.
 */
public final class ChartCandle {

    public long t;
    public double o;
    public double h;
    public double l;
    public double c;
    public double v;

    public ChartCandle() {
    }

    public ChartCandle(long t, double o, double h, double l, double c, double v) {
        this.t = t;
        this.o = o;
        this.h = h;
        this.l = l;
        this.c = c;
        this.v = v;
    }

    public static ChartCandle read(FriendlyByteBuf buffer) {
        return new ChartCandle(buffer.readLong(), buffer.readDouble(), buffer.readDouble(),
                buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
    }

    public void write(FriendlyByteBuf buffer) {
        buffer.writeLong(t);
        buffer.writeDouble(o);
        buffer.writeDouble(h);
        buffer.writeDouble(l);
        buffer.writeDouble(c);
        buffer.writeDouble(v);
    }

    public boolean rising() {
        return c >= o;
    }
}
