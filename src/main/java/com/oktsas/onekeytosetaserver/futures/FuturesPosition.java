package com.oktsas.onekeytosetaserver.futures;

/**
 * One open futures contract. Plain public fields because it is serialised with Gson; the enums are stored as
 * strings so a hand edited {@code positions.json} stays readable.
 */
public final class FuturesPosition {

    public enum Side { LONG, SHORT }

    public enum Mode { CASH, PHYSICAL }

    public int id;
    /** Player UUID as a string. */
    public String playerId = "";
    public String playerName = "";
    /** {@link FuturesItem#itemId}. */
    public String itemId = "";
    /** "LONG" / "SHORT". */
    public String side = "LONG";
    /** "CASH" / "PHYSICAL". */
    public String mode = "CASH";
    public int lots;
    public int leverage = 1;
    public double entryPrice;
    /** Frozen at open time. */
    public double margin;
    public int openDay;
    public int expiryDay;
    public double openFee;

    public Side sideEnum() {
        return "SHORT".equalsIgnoreCase(side) ? Side.SHORT : Side.LONG;
    }

    public Mode modeEnum() {
        return "PHYSICAL".equalsIgnoreCase(mode) ? Mode.PHYSICAL : Mode.CASH;
    }

    /** Notional value at the given price: {@code lots * 64 * price}. */
    public double notional(double price) {
        return (double) lots * FuturesItem.UNIT * price;
    }

    /** Unrealised PnL at the given price; positive means profit for a long. */
    public double unrealized(double price) {
        double diff = price - entryPrice;
        if (sideEnum() == Side.SHORT) {
            diff = -diff;
        }
        return diff * FuturesItem.UNIT * lots;
    }

    /** Margin plus unrealised PnL. */
    public double equity(double price) {
        return margin + unrealized(price);
    }

    /**
     * Price at which {@link #equity(double)} equals the maintenance margin
     * ({@code notional * maintenanceRate}).
     *
     * <p>LONG: {@code margin + Q(P-E) = m*Q*P} -> {@code P = (margin - Q*E) / (Q*(m-1))}.<br>
     * SHORT: {@code margin + Q(E-P) = m*Q*P} -> {@code P = (margin + Q*E) / (Q*(m+1))}.</p>
     *
     * <p>Returns 0 when the position is already past its liquidation level or the maths has no positive
     * answer, which the engine reads as "liquidate now".</p>
     */
    public double liquidationPrice() {
        double q = (double) lots * FuturesItem.UNIT;
        if (q <= 0.0D) {
            return 0.0D;
        }
        double m = FuturesConfig.get().maintenanceRate;
        if (!Double.isFinite(m) || m <= 0.0D) {
            m = 0.05D;
        }
        double price;
        if (sideEnum() == Side.LONG) {
            price = (margin - q * entryPrice) / (q * (m - 1.0D));
        } else {
            price = (margin + q * entryPrice) / (q * (m + 1.0D));
        }
        if (!Double.isFinite(price) || price < 0.0D) {
            return 0.0D;
        }
        return price;
    }

    /** PnL booked at expiry at the given settlement price (fees are applied by the engine). */
    public double settlementPnl(double price) {
        return unrealized(price);
    }
}
