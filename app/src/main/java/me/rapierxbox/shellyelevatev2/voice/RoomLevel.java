package me.rapierxbox.shellyelevatev2.voice;

import java.util.Arrays;

// follows how loud the room usually is and tells whether the last two seconds stood out from it
// someone who talks to the display is far louder than that. a voice from the next room is not
final class RoomLevel {
    // about 12 db over the usual level
    static final float RATIO = 4f;
    // chunks of 100 ms so two seconds
    static final int RECENT_CHUNKS = 20;
    // keeps a silent mic from dividing by nothing
    private static final float MIN_LEVEL = 0.00001f;
    // the level drops fast and rises over about ten seconds so a sentence hardly moves it
    private static final float FALL = 0.3f;
    private static final float RISE = 0.01f;

    private final float[] rms = new float[RECENT_CHUNKS];
    private final float[] usual = new float[RECENT_CHUNKS];
    private float level = -1f;
    private int next = 0;

    RoomLevel() { restart(); }

    // forgets the last seconds but keeps the level since the room is still the same
    void restart() {
        Arrays.fill(rms, 0f);
        Arrays.fill(usual, Float.MAX_VALUE);
        next = 0;
    }

    void update(float value) {
        if (level < 0f) level = value;
        rms[next] = value;
        usual[next] = level;
        next = (next + 1) % RECENT_CHUNKS;
        // no room is that quiet. some mics start with empty chunks
        if (value < MIN_LEVEL && level >= MIN_LEVEL) return;
        level += (value - level) * (value < level ? FALL : RISE);
    }

    boolean standsOut() {
        float loudest = 0f;
        float lowest = Float.MAX_VALUE;
        for (int i = 0; i < RECENT_CHUNKS; i++) {
            loudest = Math.max(loudest, rms[i]);
            lowest = Math.min(lowest, usual[i]);
        }
        return loudest >= RATIO * Math.max(lowest, MIN_LEVEL);
    }
}
