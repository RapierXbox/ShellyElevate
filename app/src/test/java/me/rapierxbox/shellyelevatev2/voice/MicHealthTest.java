package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MicHealthTest {
    private static MicHealth lost() {
        MicHealth mic = new MicHealth();
        for (int i = 1; i < MicHealth.LOST_AFTER_FAILURES; i++) assertFalse(mic.onFailure());
        assertFalse(mic.isLost());
        assertTrue(mic.onFailure());
        return mic;
    }

    @Test
    public void lostAfterFailuresInARow() {
        MicHealth mic = lost();
        assertTrue(mic.isLost());
        // reported once
        assertFalse(mic.onFailure());
    }

    @Test
    public void clearsOnceRecordingWorks() {
        MicHealth mic = lost();
        for (int i = 1; i < MicHealth.WORKING_CHUNKS; i++) assertFalse(mic.onChunk());
        assertTrue(mic.isLost());
        assertTrue(mic.onChunk());
        assertFalse(mic.isLost());
        assertFalse(mic.onFailure());
    }

    @Test
    public void aWorkingMicResetsTheCount() {
        MicHealth mic = new MicHealth();
        for (int round = 0; round < 5; round++) {
            assertFalse(mic.onFailure());
            for (int i = 0; i < MicHealth.WORKING_CHUNKS; i++) mic.onChunk();
        }
        assertFalse(mic.isLost());
    }

    @Test
    public void aMicThatDiesRightAfterOpeningCountsAsFailing() {
        MicHealth mic = new MicHealth();
        int failures = 0;
        while (!mic.isLost() && failures < 10) {
            mic.onChunk();
            mic.onFailure();
            failures++;
        }
        assertEquals(MicHealth.LOST_AFTER_FAILURES, failures);
    }
}
