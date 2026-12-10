package me.rapierxbox.shellyelevatev2.bluetooth;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.bluetooth.le.ScanSettings;

import org.junit.Test;

public class BleScannerTest {
    @Test
    public void steadyStateIsBalancedAndTheBurstIsLowLatency() {
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, BleScanner.scanModeFor(false, false));
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, BleScanner.scanModeFor(false, true));
    }

    @Test
    public void lowPowerWinsOverTheBurst() {
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, BleScanner.scanModeFor(true, true));
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, BleScanner.scanModeFor(true, false));
    }

    // a lower duty cycle hears a quiet room less often so it may stay silent longer
    @Test
    public void silenceToleranceGrowsAsTheDutyCycleDrops() {
        long lowLatency = BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_LOW_LATENCY);
        long balanced = BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED);
        long lowPower = BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_LOW_POWER);
        assertEquals(45_000, lowLatency);
        assertTrue(balanced > lowLatency);
        assertTrue(lowPower > balanced);
        // the watchdog ticks every 15 s so the burst ends long before it could call a scan silent
        assertTrue(BleScanner.SCAN_BURST_MS < lowLatency);
    }

    @Test
    public void silentRestartsBackOffUpToACap() {
        long balanced = BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED);
        assertEquals(balanced, BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED, 0));
        assertEquals(balanced * 2, BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED, 1));
        assertEquals(balanced * 4, BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED, 2));
        long cap = balanced << BleScanner.SILENT_BACKOFF_MAX_SHIFT;
        assertEquals(cap, BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED, 50));
        assertEquals(balanced, BleScanner.silentRestartMs(ScanSettings.SCAN_MODE_BALANCED, -1));
    }

    // android 8.1 suspends unfiltered scans while the screen is off (seen on the x2i on android 11)
    @Test
    public void matchAllFilterFromAndroid81On() {
        assertFalse(BleScanner.needsMatchAllFilter(24));
        assertFalse(BleScanner.needsMatchAllFilter(26));
        assertTrue(BleScanner.needsMatchAllFilter(27));
        assertTrue(BleScanner.needsMatchAllFilter(30));
    }

    @Test
    public void trimsLegacyZeroPadding() {
        byte[] padded = new byte[62];
        byte[] ad = {0x02, 0x01, 0x06, 0x03, (byte) 0xff, 0x4c, 0x00};
        System.arraycopy(ad, 0, padded, 0, ad.length);
        assertArrayEquals(ad, BleScanner.trimAdData(padded));
    }

    // the advertiser padded its adv data and the scan response follows the zeros
    @Test
    public void keepsAScanResponseBehindPadding() {
        byte[] data = {0x02, 0x01, 0x06, 0, 0, 0, 0x05, 0x09, 'T', 'a', 'g', '1', 0, 0};
        byte[] trimmed = BleScanner.trimAdData(data);
        assertEquals(12, trimmed.length);
        assertEquals('1', trimmed[11]);
    }

    @Test
    public void trimKeepsCleanAndMalformedDataAsIs() {
        byte[] clean = {0x02, 0x01, 0x06};
        assertSame(clean, BleScanner.trimAdData(clean));
        byte[] overrun = {0x02, 0x01, 0x06, 0x09, 0x09, 'a', 0, 0};
        assertSame(overrun, BleScanner.trimAdData(overrun));
        assertEquals(0, BleScanner.trimAdData(new byte[62]).length);
        assertNull(BleScanner.trimAdData(null));
    }

    @Test
    public void startBudgetCountsOnlyTheWindow() {
        long[] ring = BleScanner.newStartRing();
        // right after boot elapsed realtime is small and the empty ring must not count
        assertEquals(0, BleScanner.recentStarts(ring, 5_000));
        ring[0] = 1_000;
        ring[1] = 20_000;
        assertEquals(2, BleScanner.recentStarts(ring, 25_000));
        assertEquals(1, BleScanner.recentStarts(ring, 40_000));
        assertEquals(0, BleScanner.recentStarts(ring, 60_000));
    }
}
