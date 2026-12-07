package com.oktsas.chart;

import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The K-line window: a box-shaped cell matrix (45 x 18 cells of 8 px by default) with one column per candle.
 *
 * <p>The matrix is the price area. Every cell is an independent little box (1 px border + dark fill); candles,
 * wicks and volume bars only ever fill whole cells, so nothing is drawn at half-cell precision. Prices are
 * mapped linearly onto the {@link #rows} visible price levels with one level of padding above and below.</p>
 */
public class ChartScreen extends Screen {

    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int DEFAULT_COLS = 45;
    public static final int DEFAULT_ROWS = 18;
    public static final int DEFAULT_CELL = 8;

    private static final int[] CELL_SIZES = {6, 8, 10, 12};
    private static final int MAX_COLS = 60;
    private static final int MAX_ROWS = 24;

    private static final int WINDOW_WIDTH = 420;
    private static final int WINDOW_HEIGHT = 260;
    private static final int TITLE_HEIGHT = 22;
    private static final int GRID_TOP_OFFSET = 26;
    private static final int GRID_MAX_HEIGHT = 144;
    private static final int GRID_MARGIN = 8;
    private static final int AXIS_WIDTH = 44;
    private static final int VOLUME_ROWS = 3;
    private static final int TIME_GAP = 14;

    private static final int COLOR_PANEL = 0xF0101010;
    private static final int COLOR_BORDER = 0xFF2A2A2A;
    private static final int COLOR_CHART_BG = 0xFF1E1E1E;
    private static final int COLOR_TEXT = 0xFFE0E0E0;
    private static final int COLOR_MUTED = 0xFF808080;
    private static final int COLOR_UP = 0xFF4CAF50;
    private static final int COLOR_DOWN = 0xFFE53935;
    private static final int COLOR_BUTTON = 0xFF161616;
    private static final int COLOR_BUTTON_HOVER = 0xFF2C3442;
    private static final int COLOR_BUTTON_BORDER_HOVER = 0xFF4F7BC4;
    private static final int COLOR_COLUMN_HIGHLIGHT = 0x33FFFFFF;
    private static final int COLOR_CLOSE_LINE = 0xFFFFFFFF;
    private static final int COLOR_MA5 = 0xFFFFD54F;
    private static final int COLOR_MA20 = 0xFF9575CD;
    private static final int COLOR_LEGEND_OFF = 0xFF444444;

    private static final int LINES_ALL = 0;
    private static final int LINES_CLOSE = 1;
    private static final int LINES_MA = 2;
    private static final int LINES_OFF = 3;

    private static final String[] ITEMS = {
            "minecraft:iron_ingot",
            "minecraft:copper_ingot",
            "minecraft:gold_ingot",
            "minecraft:cobblestone",
            "minecraft:andesite",
            "minecraft:sand"
    };
    private static final String[] PERIODS = {"5s", "1m", "5m", "1d"};
    /** 面向普通玩家的周期标签 i18n key，按 {@link #PERIODS} 的顺序排列（界面不再显示 5s/1m 这类缩写）。 */
    private static final String[] PERIOD_LABEL_KEYS = {
            "oktsas_chart.screen.period.5s",
            "oktsas_chart.screen.period.1m",
            "oktsas_chart.screen.period.5m",
            "oktsas_chart.screen.period.1d"
    };

    /** 按当前语言解析翻译键；返回值保留 {@code §} 颜色码，可直接交给 drawString。 */
    private static String translate(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }

    /** 把协议里的周期 id 换成玩家可见的周期标签；未知值原样返回。 */
    private static String periodLabel(String id) {
        for (int i = 0; i < PERIODS.length; i++) {
            if (PERIODS[i].equalsIgnoreCase(id)) {
                return translate(PERIOD_LABEL_KEYS[i]);
            }
        }
        return id == null || id.isBlank() ? "?" : id;
    }

    /** 全部周期标签（用于切换周期按钮的提示）。 */
    private static String periodLabelList() {
        String[] labels = new String[PERIOD_LABEL_KEYS.length];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = translate(PERIOD_LABEL_KEYS[i]);
        }
        return String.join(" / ", labels);
    }

    private String itemId;
    private String period;
    private int page;
    private int totalPages = 1;
    private int cellSize = DEFAULT_CELL;
    private int cols = DEFAULT_COLS;
    private int rows = DEFAULT_ROWS;
    private List<ChartCandle> candles = List.of();
    private boolean waiting = true;
    private boolean requested;
    private long requestedAt;
    private boolean dragging;
    private double dragAnchorX;
    private int lineMode = LINES_ALL;

    private double priceTop = 1.0;
    private double priceBottom = 0.0;
    private double priceUnit = 1.0;
    private boolean priceValid;

    private int left;
    private int top;
    private int gridLeft;
    private int gridTop;

    public ChartScreen(String itemId, String period) {
        super(Component.translatable("oktsas_chart.screen.window_title"));
        this.itemId = itemId == null ? "" : itemId;
        this.period = period == null ? "" : period;
    }

    @Override
    protected void init() {
        layout();
        if (!requested) {
            requested = true;
            requestPage();
        }
    }

    private void layout() {
        this.left = (this.width - WINDOW_WIDTH) / 2;
        this.top = (this.height - WINDOW_HEIGHT) / 2;
        int contentWidth = Math.max(1, WINDOW_WIDTH - GRID_MARGIN * 2 - AXIS_WIDTH);
        this.cols = Math.max(1, Math.min(MAX_COLS, contentWidth / this.cellSize));
        this.rows = Math.max(1, Math.min(MAX_ROWS, GRID_MAX_HEIGHT / this.cellSize));
        int gridWidth = this.cols * this.cellSize;
        this.gridLeft = this.left + GRID_MARGIN + (contentWidth - gridWidth) / 2;
        this.gridTop = this.top + GRID_TOP_OFFSET;
    }

    private int gridRight() {
        return this.gridLeft + this.cols * this.cellSize;
    }

    private int gridBottom() {
        return this.gridTop + this.rows * this.cellSize;
    }

    private int volumeTop() {
        return gridBottom() + TIME_GAP;
    }

    private int volumeHeight() {
        return VOLUME_ROWS * this.cellSize;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        try {
            drawWindow(graphics, mouseX, mouseY);
            renderGrid(graphics);
            renderCandles(graphics, this.candles);
            renderLines(graphics);
            drawColumnHighlight(graphics, mouseX, mouseY);
            drawAxes(graphics);
            drawVolume(graphics);
            drawFooter(graphics);
            drawLegend(graphics);
            drawTooltip(graphics, mouseX, mouseY);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart render failed: {}", t.toString());
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics) {
        graphics.fill(0, 0, this.width, this.height, 0x99000000);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void drawWindow(GuiGraphics graphics, int mouseX, int mouseY) {
        graphics.fill(this.left - 1, this.top - 1, this.left + WINDOW_WIDTH + 1, this.top + WINDOW_HEIGHT + 1,
                COLOR_BORDER);
        graphics.fill(this.left, this.top, this.left + WINDOW_WIDTH, this.top + WINDOW_HEIGHT, COLOR_PANEL);
        graphics.fill(this.left, this.top + TITLE_HEIGHT, this.left + WINDOW_WIDTH, this.top + TITLE_HEIGHT + 1,
                COLOR_BORDER);
        graphics.drawString(this.font, titleText(), this.left + 12, this.top + 7, COLOR_TEXT, false);

        for (Button button : buttons()) {
            boolean hover = button.contains(mouseX, mouseY);
            graphics.fill(button.x() - 1, button.y() - 1, button.x() + button.width() + 1, button.y() + button.height() + 1,
                    hover ? COLOR_BUTTON_BORDER_HOVER : COLOR_BORDER);
            graphics.fill(button.x(), button.y(), button.x() + button.width(), button.y() + button.height(),
                    hover ? COLOR_BUTTON_HOVER : COLOR_BUTTON);
            int textX = button.x() + (button.width() - this.font.width(button.label())) / 2;
            graphics.drawString(this.font, button.label(), textX, button.y() + 3,
                    hover ? 0xFFFFFFFF : COLOR_TEXT, false);
        }
    }

    private String titleText() {
        return translate("oktsas_chart.screen.title", displayName(this.itemId), periodLabel(this.period));
    }

    /**
     * Draws the matrix background: a 1 px frame, the dark chart plate and one separator line between cells.
     */
    protected void renderGrid(GuiGraphics graphics) {
        int width = this.cols * this.cellSize;
        int height = this.rows * this.cellSize;
        graphics.fill(this.gridLeft - 1, this.gridTop - 1, this.gridLeft + width + 1,
                this.gridTop + height + 1, COLOR_BORDER);
        graphics.fill(this.gridLeft, this.gridTop, this.gridLeft + width, this.gridTop + height, COLOR_CHART_BG);
        for (int column = 1; column < this.cols; column++) {
            int x = this.gridLeft + column * this.cellSize;
            graphics.fill(x, this.gridTop, x + 1, this.gridTop + height, COLOR_BORDER);
        }
        for (int row = 1; row < this.rows; row++) {
            int y = this.gridTop + row * this.cellSize;
            graphics.fill(this.gridLeft, y, this.gridLeft + width, y + 1, COLOR_BORDER);
        }
    }

    /**
     * One column per candle, oldest of the visible window on the left. The price range of the visible candles
     * is padded by one level at each end, then each level is one whole cell: bodies fill the cells between open
     * and close, wicks fill the cells beyond the body up to high / low.
     */
    protected void renderCandles(GuiGraphics graphics, List<ChartCandle> data) {
        this.priceValid = false;
        if (data == null || data.isEmpty()) {
            String empty = translate("oktsas_chart.screen.empty");
            int x = this.gridLeft + (this.cols * this.cellSize - this.font.width(empty)) / 2;
            int y = this.gridTop + (this.rows * this.cellSize - 8) / 2;
            graphics.drawString(this.font, empty, x, y, COLOR_MUTED, false);
            return;
        }

        int start = displayStart(data.size());
        int shown = Math.min(this.cols, data.size() - start);
        double low = Double.POSITIVE_INFINITY;
        double high = Double.NEGATIVE_INFINITY;
        for (int i = start; i < start + shown; i++) {
            ChartCandle candle = data.get(i);
            if (!isUsable(candle)) {
                continue;
            }
            low = Math.min(low, candle.l);
            high = Math.max(high, candle.h);
        }
        if (!isFinite(low) || !isFinite(high) || low > high) {
            return;
        }
        if (high - low < 1.0E-9) {
            double bump = Math.max(Math.abs(high) * 0.005, 0.5);
            low -= bump;
            high += bump;
        }
        double pad = (high - low) / this.rows;
        this.priceTop = high + pad;
        this.priceBottom = low - pad;
        this.priceUnit = (this.priceTop - this.priceBottom) / this.rows;
        if (!(this.priceUnit > 0.0) || !isFinite(this.priceUnit)) {
            return;
        }
        this.priceValid = true;

        for (int i = start; i < start + shown; i++) {
            ChartCandle candle = data.get(i);
            if (!isUsable(candle)) {
                continue;
            }
            int column = i - start;
            int color = candle.rising() ? COLOR_UP : COLOR_DOWN;
            int cellX = this.gridLeft + column * this.cellSize;

            int wickLeft = cellX + Math.max(1, (this.cellSize - 2) / 2);
            int wickRight = Math.min(cellX + this.cellSize - 1, wickLeft + 2);
            int wickTop = rowFor(candle.h);
            int wickBottom = rowFor(candle.l);
            for (int row = Math.min(wickTop, wickBottom); row <= Math.max(wickTop, wickBottom); row++) {
                int y = this.gridTop + row * this.cellSize;
                graphics.fill(wickLeft, y + 1, wickRight, y + this.cellSize, color);
            }

            int bodyTop = rowFor(Math.max(candle.o, candle.c));
            int bodyBottom = rowFor(Math.min(candle.o, candle.c));
            for (int row = Math.min(bodyTop, bodyBottom); row <= Math.max(bodyTop, bodyBottom); row++) {
                fillCell(graphics, column, row, color);
            }
        }
    }

    private void fillCell(GuiGraphics graphics, int column, int row, int color) {
        int x = this.gridLeft + column * this.cellSize;
        int y = this.gridTop + row * this.cellSize;
        graphics.fill(x + 1, y + 1, x + this.cellSize, y + this.cellSize, color);
    }

    private int rowFor(double price) {
        if (!this.priceValid || !isFinite(price)) {
            return this.rows - 1;
        }
        int row = (int) Math.floor((this.priceTop - price) / this.priceUnit);
        return Math.max(0, Math.min(this.rows - 1, row));
    }

    private void renderLines(GuiGraphics graphics) {
        if (!this.priceValid || this.candles.isEmpty()) {
            return;
        }
        int start = displayStart(this.candles.size());
        int shown = Math.min(this.cols, this.candles.size() - start);
        if (shown <= 0) {
            return;
        }
        double[] closes = visibleCloses(start, shown);
        if (showMaLine()) {
            drawLine(graphics, movingAverage(closes, 20), COLOR_MA20);
            drawLine(graphics, movingAverage(closes, 5), COLOR_MA5);
        }
        if (showCloseLine()) {
            drawLine(graphics, closes, COLOR_CLOSE_LINE);
        }
    }

    private double[] visibleCloses(int start, int count) {
        double[] values = new double[count];
        for (int i = 0; i < count; i++) {
            ChartCandle candle = this.candles.get(start + i);
            values[i] = isUsable(candle) ? candle.c : Double.NaN;
        }
        return values;
    }

    private double[] movingAverage(double[] closes, int period) {
        double[] values = new double[closes.length];
        for (int i = 0; i < closes.length; i++) {
            double sum = 0.0;
            int count = 0;
            for (int k = Math.max(0, i - period + 1); k <= i; k++) {
                if (isFinite(closes[k])) {
                    sum += closes[k];
                    count++;
                }
            }
            values[i] = count > 0 && isFinite(closes[i]) ? sum / count : Double.NaN;
        }
        return values;
    }

    private double priceToY(double price) {
        if (!this.priceValid || !isFinite(price) || !(this.priceUnit > 0.0)) {
            return Double.NaN;
        }
        double y = this.gridTop + (this.priceTop - price) / this.priceUnit * this.cellSize;
        return Math.max(this.gridTop, Math.min(gridBottom() - 1.0, y));
    }

    private void drawLine(GuiGraphics graphics, double[] prices, int color) {
        if (prices == null || prices.length == 0) {
            return;
        }
        int minY = this.gridTop;
        int maxY = gridBottom() - 1;
        for (int i = 0; i < prices.length; i++) {
            int x = this.gridLeft + i * this.cellSize + this.cellSize / 2;
            double y = priceToY(prices[i]);
            if (i + 1 >= prices.length) {
                if (isFinite(y)) {
                    int py = clampPixel((int) Math.round(y), minY, maxY);
                    graphics.fill(x, py, x + 1, py + 1, color);
                }
                continue;
            }
            double nextY = priceToY(prices[i + 1]);
            if (!isFinite(y) || !isFinite(nextY)) {
                continue;
            }
            int nextX = this.gridLeft + (i + 1) * this.cellSize + this.cellSize / 2;
            for (int px = x; px <= nextX; px++) {
                double t = (double) (px - x) / (double) (nextX - x);
                int py = clampPixel((int) Math.round(y + (nextY - y) * t), minY, maxY);
                graphics.fill(px, py, px + 1, py + 1, color);
            }
        }
    }

    private static int clampPixel(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void drawLegend(GuiGraphics graphics) {
        int y = volumeTop() + volumeHeight() + 4;
        int right = this.left + WINDOW_WIDTH - 12;
        String hint = translate("oktsas_chart.screen.legend.toggle");
        right -= this.font.width(hint);
        graphics.drawString(this.font, hint, right, y, COLOR_MUTED, false);
        right -= 10;
        right = drawLegendItem(graphics, translate("oktsas_chart.screen.legend.ma20"), COLOR_MA20,
                showMaLine(), right, y);
        right = drawLegendItem(graphics, translate("oktsas_chart.screen.legend.ma5"), COLOR_MA5,
                showMaLine(), right, y);
        drawLegendItem(graphics, translate("oktsas_chart.screen.legend.close"), COLOR_CLOSE_LINE,
                showCloseLine(), right, y);
    }

    private int drawLegendItem(GuiGraphics graphics, String label, int color, boolean active,
                               int right, int y) {
        int itemWidth = 5 + 3 + this.font.width(label);
        int left = right - itemWidth;
        graphics.fill(left, y + 1, left + 5, y + 6, active ? color : COLOR_LEGEND_OFF);
        graphics.drawString(this.font, label, left + 8, y, active ? color : COLOR_MUTED, false);
        return left - 9;
    }

    private boolean showCloseLine() {
        return this.lineMode == LINES_ALL || this.lineMode == LINES_CLOSE;
    }

    private boolean showMaLine() {
        return this.lineMode == LINES_ALL || this.lineMode == LINES_MA;
    }

    private void cycleLineMode() {
        switch (this.lineMode) {
            case LINES_ALL -> this.lineMode = LINES_CLOSE;
            case LINES_CLOSE -> this.lineMode = LINES_MA;
            case LINES_MA -> this.lineMode = LINES_OFF;
            default -> this.lineMode = LINES_ALL;
        }
    }

    private void drawColumnHighlight(GuiGraphics graphics, int mouseX, int mouseY) {
        int index = hoveredIndex(mouseX, mouseY);
        if (index < 0) {
            return;
        }
        int column = index - displayStart(this.candles.size());
        int x = this.gridLeft + column * this.cellSize;
        graphics.fill(x, this.gridTop, x + this.cellSize, gridBottom(), COLOR_COLUMN_HIGHLIGHT);
    }

    private void drawAxes(GuiGraphics graphics) {
        int axisRight = this.left + WINDOW_WIDTH - 8;
        if (this.priceValid) {
            drawPriceLabel(graphics, this.priceTop - this.priceUnit * 0.5,
                    this.gridTop + this.cellSize / 2 - 4, axisRight);
            drawPriceLabel(graphics, (this.priceTop + this.priceBottom) * 0.5,
                    this.gridTop + (gridBottom() - this.gridTop) / 2 - 4, axisRight);
            drawPriceLabel(graphics, this.priceBottom + this.priceUnit * 0.5,
                    gridBottom() - this.cellSize / 2 - 4, axisRight);
        }
        if (this.candles.isEmpty()) {
            return;
        }
        int start = displayStart(this.candles.size());
        int shown = Math.min(this.cols, this.candles.size() - start);
        int[] picks = {start, start + shown / 2, start + shown - 1};
        int y = gridBottom() + 2;
        for (int pick : picks) {
            if (pick < start || pick >= start + shown) {
                continue;
            }
            String text = formatTime(this.candles.get(pick).t);
            int column = pick - start;
            int cellCenter = this.gridLeft + column * this.cellSize + this.cellSize / 2;
            int textX = cellCenter - this.font.width(text) / 2;
            textX = Math.max(this.gridLeft, Math.min(gridRight() - this.font.width(text), textX));
            graphics.drawString(this.font, text, textX, y, COLOR_MUTED, false);
        }
    }

    private void drawPriceLabel(GuiGraphics graphics, double price, int y, int right) {
        String text = formatPrice(price);
        graphics.drawString(this.font, text, right - this.font.width(text), y, COLOR_MUTED, false);
    }

    private void drawVolume(GuiGraphics graphics) {
        int top = volumeTop();
        int bottom = top + volumeHeight();
        graphics.fill(this.gridLeft, top, gridRight(), bottom, COLOR_CHART_BG);
        graphics.fill(this.gridLeft, top, gridRight(), top + 1, COLOR_BORDER);
        if (!this.priceValid || this.candles.isEmpty()) {
            return;
        }
        int start = displayStart(this.candles.size());
        int shown = Math.min(this.cols, this.candles.size() - start);
        double max = 0.0;
        for (int i = start; i < start + shown; i++) {
            ChartCandle candle = this.candles.get(i);
            if (isUsable(candle) && candle.v > 0.0) {
                max = Math.max(max, candle.v);
            }
        }
        if (!(max > 0.0)) {
            max = 1.0;
        }
        for (int i = start; i < start + shown; i++) {
            ChartCandle candle = this.candles.get(i);
            if (!isUsable(candle) || candle.v <= 0.0) {
                continue;
            }
            int cells = (int) Math.ceil(candle.v / max * VOLUME_ROWS);
            cells = Math.max(1, Math.min(VOLUME_ROWS, cells));
            int color = ((candle.rising() ? COLOR_UP : COLOR_DOWN) & 0x00FFFFFF) | 0xC0000000;
            int column = i - start;
            for (int level = 0; level < cells; level++) {
                int y = bottom - (level + 1) * this.cellSize;
                int x = this.gridLeft + column * this.cellSize;
                graphics.fill(x + 1, y + 1, x + this.cellSize, y + this.cellSize, color);
            }
        }
    }

    private void drawFooter(GuiGraphics graphics) {
        int y = volumeTop() + volumeHeight() + 4;
        String status;
        boolean timedOut = this.waiting && this.candles.isEmpty()
                && System.currentTimeMillis() - this.requestedAt > 2500L;
        if (timedOut) {
            status = translate("oktsas_chart.screen.status.timeout");
        } else if (this.waiting) {
            status = translate("oktsas_chart.screen.status.waiting");
        } else if (this.candles.isEmpty()) {
            status = translate("oktsas_chart.screen.status.timeout");
        } else {
            status = translate("oktsas_chart.screen.status.page", this.candles.size(), this.page + 1,
                    this.totalPages, this.cellSize);
        }
        graphics.drawString(this.font, status, this.left + 12, y, COLOR_MUTED, false);
        graphics.drawString(this.font, translate("oktsas_chart.screen.hint.navigation"),
                this.left + 12, this.top + WINDOW_HEIGHT - 14, COLOR_MUTED, false);
    }

    private void drawTooltip(GuiGraphics graphics, int mouseX, int mouseY) {
        for (Button button : buttons()) {
            if (button.contains(mouseX, mouseY)) {
                graphics.renderComponentTooltip(this.font, List.of(
                        Component.literal(button.label()).withStyle(ChatFormatting.WHITE),
                        hintFor(button.id()).withStyle(ChatFormatting.GRAY)),
                        mouseX, mouseY);
                return;
            }
        }
        int index = hoveredIndex(mouseX, mouseY);
        if (index < 0) {
            return;
        }
        ChartCandle candle = this.candles.get(index);
        List<Component> lines = new ArrayList<>(5);
        lines.add(Component.literal(formatTimeFull(candle.t)).withStyle(ChatFormatting.WHITE));
        lines.add(priceTooltip("oktsas_chart.screen.tooltip.open", formatPrice(candle.o))
                .append(Component.literal("   "))
                .append(priceTooltip("oktsas_chart.screen.tooltip.high", formatPrice(candle.h))));
        lines.add(priceTooltip("oktsas_chart.screen.tooltip.low", formatPrice(candle.l))
                .append(Component.literal("   "))
                .append(priceTooltip("oktsas_chart.screen.tooltip.close_price", formatPrice(candle.c))));
        lines.add(priceTooltip("oktsas_chart.screen.tooltip.volume", formatVolume(candle.v)));
        if (isFinite(candle.o) && isFinite(candle.c) && candle.o != 0.0) {
            double percent = (candle.c - candle.o) / Math.abs(candle.o) * 100.0;
            lines.add(Component.literal((percent >= 0.0 ? "+" : "")
                    + String.format(Locale.ROOT, "%.2f", percent) + "%")
                    .withStyle(percent >= 0.0 ? ChatFormatting.GREEN : ChatFormatting.RED));
        }
        graphics.renderComponentTooltip(this.font, lines, mouseX, mouseY);
    }

    private static net.minecraft.network.chat.MutableComponent priceTooltip(String labelKey, String value) {
        return Component.translatable(labelKey, Component.literal(value).withStyle(ChatFormatting.WHITE))
                .withStyle(ChatFormatting.GRAY);
    }

    private static net.minecraft.network.chat.MutableComponent hintFor(String id) {
        return switch (id) {
            case "close" -> Component.translatable("oktsas_chart.screen.tooltip.close");
            case "zoomIn" -> Component.translatable("oktsas_chart.screen.tooltip.zoom_in");
            case "zoomOut" -> Component.translatable("oktsas_chart.screen.tooltip.zoom_out");
            case "period" -> Component.translatable("oktsas_chart.screen.tooltip.period", periodLabelList());
            case "item" -> Component.translatable("oktsas_chart.screen.tooltip.item");
            default -> Component.empty();
        };
    }

    private int hoveredIndex(double mouseX, double mouseY) {
        if (this.candles.isEmpty() || !insideGrid(mouseX, mouseY)) {
            return -1;
        }
        int column = (int) ((mouseX - this.gridLeft) / this.cellSize);
        int index = displayStart(this.candles.size()) + column;
        return index >= 0 && index < this.candles.size() ? index : -1;
    }

    private int displayStart(int size) {
        return Math.max(0, size - this.cols);
    }

    private boolean insideGrid(double mouseX, double mouseY) {
        return mouseX >= this.gridLeft && mouseX < gridRight()
                && mouseY >= this.gridTop && mouseY < gridBottom();
    }

    private boolean insideWindow(double mouseX, double mouseY) {
        return mouseX >= this.left && mouseX < this.left + WINDOW_WIDTH
                && mouseY >= this.top && mouseY < this.top + WINDOW_HEIGHT;
    }

    private List<Button> buttons() {
        List<Button> list = new ArrayList<>(5);
        int y = this.top + 4;
        int height = 14;
        int x = this.left + WINDOW_WIDTH - 8;
        x = addButton(list, "close", translate("oktsas_chart.screen.button.close"), x, y, height);
        x = addButton(list, "zoomIn", "+", x, y, height);
        x = addButton(list, "zoomOut", "-", x, y, height);
        x = addButton(list, "period",
                this.period.isBlank() ? translate("oktsas_chart.screen.button.period") : periodLabel(this.period),
                x, y, height);
        addButton(list, "item", displayName(this.itemId), x, y, height);
        return list;
    }

    private int addButton(List<Button> list, String id, String label, int rightEdge, int y, int height) {
        int width = this.font.width(label) + 10;
        int x = rightEdge - width;
        list.add(new Button(id, label, x, y, width, height));
        return x - 4;
    }

    private void activate(String id) {
        switch (id) {
            case "close" -> onClose();
            case "zoomIn" -> setCellSize(stepCell(1));
            case "zoomOut" -> setCellSize(stepCell(-1));
            case "period" -> {
                this.period = nextOf(PERIODS, this.period, PERIODS[2]);
                retarget();
            }
            case "item" -> {
                this.itemId = nextOf(ITEMS, this.itemId, ITEMS[0]);
                retarget();
            }
            default -> {
                // no-op
            }
        }
    }

    private int stepCell(int direction) {
        int index = 0;
        for (int i = 0; i < CELL_SIZES.length; i++) {
            if (CELL_SIZES[i] == this.cellSize) {
                index = i;
                break;
            }
        }
        int next = Math.max(0, Math.min(CELL_SIZES.length - 1, index + direction));
        return CELL_SIZES[next];
    }

    private void retarget() {
        this.page = 0;
        this.totalPages = 1;
        this.candles = List.of();
        this.waiting = true;
        requestPage();
    }

    private boolean shiftPage(int delta) {
        int target = Math.max(0, Math.min(this.totalPages - 1, this.page + delta));
        if (target == this.page) {
            return false;
        }
        this.page = target;
        requestPage();
        return true;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        try {
            if (button == 0) {
                if (insideGrid(mouseX, mouseY)) {
                    this.dragging = true;
                    this.dragAnchorX = mouseX;
                    return true;
                }
                for (Button candidate : buttons()) {
                    if (candidate.contains(mouseX, mouseY)) {
                        activate(candidate.id());
                        return true;
                    }
                }
            }
            return super.mouseClicked(mouseX, mouseY, button);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart mouse click failed: {}", t.toString());
            return true;
        }
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        try {
            this.dragging = false;
            return super.mouseReleased(mouseX, mouseY, button);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart mouse release failed: {}", t.toString());
            return true;
        }
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        try {
            if (this.dragging && button == 0) {
                double delta = mouseX - this.dragAnchorX;
                int threshold = Math.max(10, this.cellSize * 2);
                if (delta >= threshold) {
                    shiftPage(1);
                    this.dragAnchorX = mouseX;
                    return true;
                }
                if (delta <= -threshold) {
                    shiftPage(-1);
                    this.dragAnchorX = mouseX;
                    return true;
                }
                return true;
            }
            return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart mouse drag failed: {}", t.toString());
            return true;
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        try {
            if (insideWindow(mouseX, mouseY)) {
                if (delta == 0.0) {
                    return true;
                }
                int current = 0;
                for (int i = 0; i < CELL_SIZES.length; i++) {
                    if (CELL_SIZES[i] == this.cellSize) {
                        current = i;
                        break;
                    }
                }
                int next = Math.max(0, Math.min(CELL_SIZES.length - 1, current + (delta > 0.0 ? 1 : -1)));
                if (next != current) {
                    setCellSize(CELL_SIZES[next]);
                }
                return true;
            }
            return super.mouseScrolled(mouseX, mouseY, delta);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart mouse scroll failed: {}", t.toString());
            return true;
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        try {
            if (keyCode == GLFW.GLFW_KEY_R) {
                requestPage();
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_L) {
                cycleLineMode();
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] chart key press failed: {}", t.toString());
            return true;
        }
    }

    /** Sends the current target / page to the server; failures only log. */
    public void requestPage() {
        this.waiting = true;
        this.requestedAt = System.currentTimeMillis();
        try {
            ChartNetwork.request(this.itemId, this.period, this.page);
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] could not request chart page: {}", t.toString());
        }
    }

    /** Retargets an already open screen (the server sent another {@code OpenChart}). */
    public void updateTarget(String itemId, String period) {
        try {
            this.itemId = itemId == null ? "" : itemId;
            this.period = period == null ? "" : period;
            this.requested = true;
            retarget();
        } catch (Throwable t) {
            LOGGER.warn("[OktsasChart] could not retarget chart: {}", t.toString());
        }
    }

    /** Feeds a decoded {@code ChartData} message; stale answers for another item / period are ignored. */
    public void acceptData(String itemId, String period, int page, int totalPages, List<ChartCandle> data) {
        if (!Objects.equals(this.itemId, itemId) || !Objects.equals(this.period, period)) {
            return;
        }
        this.totalPages = Math.max(1, totalPages);
        this.page = Math.max(0, Math.min(page, this.totalPages - 1));
        List<ChartCandle> copy = new ArrayList<>();
        if (data != null) {
            for (ChartCandle candle : data) {
                if (candle != null) {
                    copy.add(candle);
                }
            }
        }
        this.candles = List.copyOf(copy);
        this.waiting = false;
    }

    /** Cell size in px; the contract allows 6 / 8 / 10 / 12 and the column / row count adapts. */
    public void setCellSize(int pixels) {
        int size = DEFAULT_CELL;
        for (int allowed : CELL_SIZES) {
            if (allowed == pixels) {
                size = pixels;
                break;
            }
        }
        this.cellSize = size;
        layout();
    }

    public String itemId() {
        return this.itemId;
    }

    public String period() {
        return this.period;
    }

    public int page() {
        return this.page;
    }

    public int cellSize() {
        return this.cellSize;
    }

    public List<ChartCandle> candles() {
        return this.candles;
    }

    private static boolean isFinite(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    private static boolean isUsable(ChartCandle candle) {
        return candle != null && isFinite(candle.o) && isFinite(candle.h)
                && isFinite(candle.l) && isFinite(candle.c) && isFinite(candle.v);
    }

    private static String nextOf(String[] values, String current, String fallback) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equalsIgnoreCase(current)) {
                return values[(i + 1) % values.length];
            }
        }
        return fallback;
    }

    private static String formatPrice(double value) {
        if (!isFinite(value)) {
            return "-";
        }
        double abs = Math.abs(value);
        if (abs >= 1000.0) {
            return String.format(Locale.ROOT, "%.0f", value);
        }
        if (abs >= 100.0) {
            return String.format(Locale.ROOT, "%.1f", value);
        }
        if (abs >= 1.0) {
            return String.format(Locale.ROOT, "%.2f", value);
        }
        if (abs >= 0.01) {
            return String.format(Locale.ROOT, "%.3f", value);
        }
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static String formatVolume(double value) {
        if (!isFinite(value)) {
            return "-";
        }
        double abs = Math.abs(value);
        if (abs >= 1_000_000.0) {
            return String.format(Locale.ROOT, "%.2fM", value / 1_000_000.0);
        }
        if (abs >= 1_000.0) {
            return String.format(Locale.ROOT, "%.2fk", value / 1_000.0);
        }
        return String.format(Locale.ROOT, "%.0f", value);
    }

    private static String formatTime(long ticks) {
        long day = Math.floorDiv(ticks, 24000L);
        long timeOfDay = Math.floorMod(ticks, 24000L);
        int hour = (int) (timeOfDay / 1000L);
        int minute = (int) ((timeOfDay % 1000L) * 60L / 1000L);
        return "D" + day + " " + two(hour) + ":" + two(minute);
    }

    private static String formatTimeFull(long ticks) {
        long day = Math.floorDiv(ticks, 24000L);
        long timeOfDay = Math.floorMod(ticks, 24000L);
        int hour = (int) (timeOfDay / 1000L);
        int minute = (int) ((timeOfDay % 1000L) * 60L / 1000L);
        int second = (int) ((timeOfDay % 1000L) * 60L / 1000L);
        return "D" + day + " " + two(hour) + ":" + two(minute) + ":" + two(second);
    }

    private static String two(int value) {
        return value < 10 ? "0" + value : Integer.toString(value);
    }

    private static String displayName(String itemId) {
        try {
            ResourceLocation id = ResourceLocation.tryParse(itemId);
            if (id != null) {
                Optional<Item> item = BuiltInRegistries.ITEM.getOptional(id);
                if (item.isPresent()) {
                    String name = item.get().getDescription().getString();
                    if (name != null && !name.isBlank()) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall back to the raw id below
        }
        return itemId == null || itemId.isEmpty() ? "?" : itemId;
    }

    private record Button(String id, String label, int x, int y, int width, int height) {

        boolean contains(double mouseX, double mouseY) {
            return mouseX >= this.x && mouseX < this.x + this.width
                    && mouseY >= this.y && mouseY < this.y + this.height;
        }
    }
}
