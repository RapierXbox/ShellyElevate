package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class WakeWordDetectorTest {
    @Test
    public void micRetryBacksOff() {
        long ms = 0L;
        long[] expected = {1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L};
        for (long e : expected) {
            ms = WakeWordDetector.nextRetryMs(ms, 0L);
            assertEquals(e, ms);
        }
    }

    @Test
    public void micRetryStartsOverAfterAWorkingMic() {
        assertEquals(WakeWordDetector.RETRY_MIN_MS,
                WakeWordDetector.nextRetryMs(WakeWordDetector.RETRY_MAX_MS, WakeWordDetector.RETRY_RESET_MS));
    }
}
