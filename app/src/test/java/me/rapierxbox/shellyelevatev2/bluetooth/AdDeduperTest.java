package me.rapierxbox.shellyelevatev2.bluetooth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AdDeduperTest {
    private static final byte[] ADV = {0x02, 0x01, 0x06};
    private static final byte[] ADV_RSP = {0x02, 0x01, 0x06, 0x03, 0x09, 'h', 'i'};
    private static final byte[] OTHER = {0x02, 0x01, 0x05};

    @Test
    public void repeatsInsideTheWindowAreDropped() {
        AdDeduper d = new AdDeduper(1_000, 16);
        assertTrue(d.shouldForward(1, ADV, 0));
        assertFalse(d.shouldForward(1, ADV.clone(), 500));
        assertTrue(d.shouldForward(1, ADV, 1_000));
        assertFalse(d.shouldForward(1, ADV, 1_999));
    }

    @Test
    public void changedDataAndOtherDevicesGoOut() {
        AdDeduper d = new AdDeduper(1_000, 16);
        assertTrue(d.shouldForward(1, ADV, 0));
        assertTrue(d.shouldForward(2, ADV, 10));
        assertTrue(d.shouldForward(1, OTHER, 20));
    }

    // android alternates adverts with and without the scan response
    @Test
    public void twoAlternatingPayloadsAreBothDeduplicated() {
        AdDeduper d = new AdDeduper(1_000, 16);
        assertTrue(d.shouldForward(1, ADV, 0));
        assertTrue(d.shouldForward(1, ADV_RSP, 100));
        assertFalse(d.shouldForward(1, ADV, 200));
        assertFalse(d.shouldForward(1, ADV_RSP, 300));
        // a third payload replaces the older slot
        assertTrue(d.shouldForward(1, OTHER, 400));
        assertTrue(d.shouldForward(1, ADV, 500));
        assertFalse(d.shouldForward(1, OTHER, 600));
    }

    @Test
    public void missingDataIsNeverHeldBack() {
        AdDeduper d = new AdDeduper(1_000, 16);
        assertTrue(d.shouldForward(1, null, 0));
        assertTrue(d.shouldForward(1, null, 1));
    }

    @Test
    public void staysBoundedAndForgetsQuietDevices() {
        AdDeduper d = new AdDeduper(1_000, 4);
        for (int i = 0; i < 4; i++) d.shouldForward(i, ADV, 0);
        assertEquals(4, d.size());
        // full of fresh devices so the map starts over
        assertTrue(d.shouldForward(99, ADV, 10));
        assertEquals(1, d.size());
        d.shouldForward(100, ADV, AdDeduper.FORGET_MS);
        d.prune(AdDeduper.FORGET_MS + 20);
        assertEquals(1, d.size());
        d.clear();
        assertTrue(d.shouldForward(100, ADV, AdDeduper.FORGET_MS + 30));
    }
}
