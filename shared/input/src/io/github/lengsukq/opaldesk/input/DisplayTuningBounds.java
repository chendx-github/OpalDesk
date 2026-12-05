package io.github.lengsukq.opaldesk.input;

/** Shared limits for saved display preferences and daemon geometry. */
public final class DisplayTuningBounds {
    private DisplayTuningBounds() {}
    public static final int MIN_DPI_SCALE_PERCENT = 50;
    public static final int MAX_DPI_SCALE_PERCENT = 200;

    public static int clampDpiScalePercent(int value) {
        return Math.max(MIN_DPI_SCALE_PERCENT, Math.min(MAX_DPI_SCALE_PERCENT, value <= 0 ? 100 : value));
    }
}
