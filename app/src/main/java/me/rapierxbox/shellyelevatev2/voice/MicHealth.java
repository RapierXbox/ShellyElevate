package me.rapierxbox.shellyelevatev2.voice;

// tells a mic that stays dead from a short hiccup. one instance per listen loop
final class MicHealth {
    static final int LOST_AFTER_FAILURES = 3;
    // chunks of 100 ms so a mic that dies right after every open still counts as failing
    static final int WORKING_CHUNKS = 10;

    private int failures;
    private int chunks;
    private boolean lost;

    boolean isLost() { return lost; }

    // true when the lost state changed
    boolean onFailure() {
        chunks = 0;
        failures++;
        if (lost || failures < LOST_AFTER_FAILURES) return false;
        lost = true;
        return true;
    }

    // true when the lost state changed
    boolean onChunk() {
        if (failures == 0 || ++chunks < WORKING_CHUNKS) return false;
        failures = 0;
        chunks = 0;
        boolean changed = lost;
        lost = false;
        return changed;
    }
}
