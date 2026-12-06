package me.rapierxbox.shellyelevatev2.helper;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import me.rapierxbox.shellyelevatev2.Constants;

// lets a backed up queue drop hold events that a newer hold or hold_release of the same button replaced
// so a slow consumer never makes hold_release wait behind a pile of stale holds
// call queued when the event is queued and shouldSend when it is about to go out
public final class HoldEventGate {
    private final Map<Integer, Long> latest = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    // ticket for one queued event. 0 for press types that are never dropped
    public long queued(int buttonId, String pressType) {
        if (!isHoldType(pressType)) return 0;
        long ticket = seq.incrementAndGet();
        latest.put(buttonId, ticket);
        return ticket;
    }

    // false only for a hold that something newer of the same button replaced. hold_release always goes out
    public boolean shouldSend(int buttonId, String pressType, long ticket) {
        if (!Constants.BUTTON_PRESS_TYPE_HOLD.equals(pressType)) return true;
        Long newest = latest.get(buttonId);
        return newest == null || newest == ticket;
    }

    private static boolean isHoldType(String pressType) {
        return Constants.BUTTON_PRESS_TYPE_HOLD.equals(pressType)
                || Constants.BUTTON_PRESS_TYPE_HOLD_RELEASE.equals(pressType);
    }
}
