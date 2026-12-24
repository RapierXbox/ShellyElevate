package me.rapierxbox.shellyelevatev2.voice;

// the cutoff and the length of the average the sensitivity asks for
final class WakeRule {
    static final float MAX_CUTOFF = 0.99f;
    // the slider clamps at the maximum cutoff long before it ends for models with a high
    // cutoff. the rest of it asks for a longer average instead
    private static final float MAX_STRETCH = 1.4f;

    private final StreamingModel.ScoreWindow window;
    final float cutoff;
    final int windowSize;

    WakeRule(float baseCutoff, int baseWindow, int sensitivity) {
        float wanted = baseCutoff + (50 - sensitivity) / 100f * 0.8f;
        cutoff = Math.max(0.01f, Math.min(MAX_CUTOFF, wanted));
        windowSize = stretchedWindow(baseCutoff, baseWindow, wanted);
        window = new StreamingModel.ScoreWindow(windowSize);
    }

    private static int stretchedWindow(float baseCutoff, int baseWindow, float wanted) {
        float range = baseCutoff + 0.4f - MAX_CUTOFF;
        if (wanted <= MAX_CUTOFF || range <= 0f) return baseWindow;
        return baseWindow + Math.round(baseWindow * MAX_STRETCH * Math.min(1f, (wanted - MAX_CUTOFF) / range));
    }

    float add(float score) { return window.add(score); }

    boolean accept(float average) { return average >= cutoff; }

    // half way from the cutoff to a perfect score. never above the maximum cutoff since the
    // output of a model ends just below 1
    boolean acceptStrict(float average) { return average >= Math.min(MAX_CUTOFF, (cutoff + 1f) / 2f); }

    void reset() { window.reset(); }
}
