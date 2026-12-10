package me.rapierxbox.shellyelevatev2.bluetooth;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

// drops repeats of an unchanged advert from the same device inside a window
// two payloads are kept per device since android alternates adverts with and without the scan response
// and many beacons rotate between two frames
final class AdDeduper {
    // a device not heard for this long is forgotten on prune
    static final long FORGET_MS = 60_000;

    private static final class Entry {
        byte[] dataA;
        long sentA;
        byte[] dataB;
        long sentB;
        long seen;
    }

    private final long windowMs;
    private final int maxDevices;
    private final HashMap<Long, Entry> entries = new HashMap<>();

    AdDeduper(long windowMs, int maxDevices) {
        this.windowMs = windowMs;
        this.maxDevices = maxDevices;
    }

    // true when the advert should go out. null data is never held back
    synchronized boolean shouldForward(long address, byte[] data, long now) {
        if (data == null) return true;
        Entry e = entries.get(address);
        if (e == null) {
            if (entries.size() >= maxDevices) {
                pruneLocked(now);
                if (entries.size() >= maxDevices) entries.clear();
            }
            e = new Entry();
            entries.put(address, e);
        }
        e.seen = now;
        if (e.dataA != null && Arrays.equals(e.dataA, data)) {
            if (now - e.sentA < windowMs) return false;
            e.sentA = now;
            return true;
        }
        if (e.dataB != null && Arrays.equals(e.dataB, data)) {
            if (now - e.sentB < windowMs) return false;
            e.sentB = now;
            return true;
        }
        // a new payload replaces the slot forwarded longest ago
        if (e.dataA == null || (e.dataB != null && e.sentA <= e.sentB)) {
            e.dataA = data;
            e.sentA = now;
        } else {
            e.dataB = data;
            e.sentB = now;
        }
        return true;
    }

    synchronized void prune(long now) {
        pruneLocked(now);
    }

    synchronized void clear() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    private void pruneLocked(long now) {
        Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().seen > FORGET_MS) it.remove();
        }
    }
}
