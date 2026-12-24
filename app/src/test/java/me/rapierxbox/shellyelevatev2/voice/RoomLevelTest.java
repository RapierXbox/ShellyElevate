package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RoomLevelTest {
    private static void feed(RoomLevel room, float rms, int chunks) {
        for (int i = 0; i < chunks; i++) room.update(rms);
    }

    @Test
    public void usualNoiseDoesNotStandOut() {
        RoomLevel room = new RoomLevel();
        feed(room, 0.002f, 100);
        feed(room, 0.004f, 10);
        assertFalse(room.standsOut());
    }

    @Test
    public void speechStandsOutUntilItIsTwoSecondsOld() {
        RoomLevel room = new RoomLevel();
        feed(room, 0.002f, 100);
        feed(room, 0.02f, 8);
        assertTrue(room.standsOut());
        feed(room, 0.002f, RoomLevel.RECENT_CHUNKS);
        assertFalse(room.standsOut());
    }

    @Test
    public void lastingNoiseBecomesTheUsualLevel() {
        RoomLevel room = new RoomLevel();
        feed(room, 0.002f, 100);
        feed(room, 0.02f, 300);
        assertFalse(room.standsOut());
    }

    @Test
    public void levelIsKeptOverARestart() {
        RoomLevel room = new RoomLevel();
        feed(room, 0.002f, 100);
        feed(room, 0.02f, 5);
        room.restart();
        assertFalse(room.standsOut());
        feed(room, 0.02f, 1);
        assertTrue(room.standsOut());
    }

    @Test
    public void silentMicDoesNotStandOut() {
        RoomLevel room = new RoomLevel();
        feed(room, 0f, 50);
        assertFalse(room.standsOut());
    }

    @Test
    public void emptyChunksDoNotPullTheLevelDown() {
        RoomLevel room = new RoomLevel();
        feed(room, 0.002f, 100);
        room.restart();
        feed(room, 0f, 10);
        feed(room, 0.004f, 5);
        assertFalse(room.standsOut());
    }
}
