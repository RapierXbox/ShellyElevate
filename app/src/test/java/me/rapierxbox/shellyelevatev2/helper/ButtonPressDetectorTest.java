package me.rapierxbox.shellyelevatev2.helper;

import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_DOUBLE;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_HOLD;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_HOLD_RELEASE;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_LONG;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_SHORT;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_TRIPLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

// drives ButtonPressDetector with a fake scheduler so the press logic runs without a looper
public class ButtonPressDetectorTest {

    // virtual time scheduler. advance runs every runnable due up to the new now in order
    private static final class FakeScheduler implements ButtonPressDetector.Scheduler {
        private long now = 100000;
        private long seq = 0;
        private static final class Task {
            final long due;
            final long order;
            final Runnable r;
            Task(long due, long order, Runnable r) { this.due = due; this.order = order; this.r = r; }
        }
        private final PriorityQueue<Task> queue = new PriorityQueue<>((a, b) ->
                a.due != b.due ? Long.compare(a.due, b.due) : Long.compare(a.order, b.order));

        @Override public long now() { return now; }

        @Override public void postDelayed(Runnable r, long delayMs) {
            queue.add(new Task(now + delayMs, seq++, r));
        }

        @Override public void removeCallbacks(Runnable r) {
            queue.removeIf(t -> t.r == r);
        }

        // move time forward firing due runnables as their time is reached, reposts included
        void advance(long ms) {
            long target = now + ms;
            while (!queue.isEmpty() && queue.peek().due <= target) {
                Task t = queue.poll();
                now = t.due;
                t.r.run();
            }
            now = target;
        }
    }

    private static final class HoldOn implements ButtonPressDetector.HoldConfig {
        final long interval;
        HoldOn(long interval) { this.interval = interval; }
        @Override public boolean enabled() { return true; }
        @Override public long intervalMs() { return interval; }
    }

    private FakeScheduler clock;
    private List<String> events;

    @Before
    public void setUp() {
        clock = new FakeScheduler();
        events = new ArrayList<>();
    }

    private ButtonPressDetector detector(ButtonPressDetector.HoldConfig cfg) {
        return new ButtonPressDetector(0, (id, type) -> events.add(type), cfg, clock);
    }

    private ButtonPressDetector plain() {
        return new ButtonPressDetector(0, (id, type) -> events.add(type),
                new ButtonPressDetector.HoldConfig() {
                    @Override public boolean enabled() { return false; }
                    @Override public long intervalMs() { return 0; }
                }, clock);
    }

    @Test
    public void shortPressFiresSingleAfterMultiClickWindow() {
        ButtonPressDetector d = plain();
        d.onPressDown();
        clock.advance(120);
        assertFalse(d.onPressUp());
        // nothing until the multi click window elapses
        assertTrue(events.isEmpty());
        clock.advance(400);
        assertEquals(List.of(BUTTON_PRESS_TYPE_SHORT), events);
    }

    @Test
    public void longPressFiresOnReleaseWhenHoldDisabled() {
        ButtonPressDetector d = plain();
        d.onPressDown();
        clock.advance(1200);
        assertFalse(d.onPressUp());
        assertEquals(List.of(BUTTON_PRESS_TYPE_LONG), events);
    }

    @Test
    public void doubleClickFiresDouble() {
        ButtonPressDetector d = plain();
        d.onPressDown();
        clock.advance(100);
        d.onPressUp();
        clock.advance(80);
        d.onPressDown();
        clock.advance(100);
        d.onPressUp();
        clock.advance(400);
        assertEquals(List.of(BUTTON_PRESS_TYPE_DOUBLE), events);
    }

    @Test
    public void tripleClickFiresTriple() {
        ButtonPressDetector d = plain();
        for (int i = 0; i < 3; i++) {
            d.onPressDown();
            clock.advance(100);
            d.onPressUp();
            clock.advance(80);
        }
        clock.advance(400);
        assertEquals(List.of(BUTTON_PRESS_TYPE_TRIPLE), events);
    }

    @Test
    public void holdStreamRepeatsThenReleases() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        // first hold at the 1000ms threshold
        clock.advance(1000);
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD), events);
        // two more ticks at 500ms each
        clock.advance(1000);
        assertEquals(3, events.size());
        assertTrue(d.onPressUp());
        assertEquals(BUTTON_PRESS_TYPE_HOLD, events.get(0));
        assertEquals(BUTTON_PRESS_TYPE_HOLD, events.get(1));
        assertEquals(BUTTON_PRESS_TYPE_HOLD, events.get(2));
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(3));
    }

    @Test
    public void shortPressWithHoldEnabledStillSingle() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(120);
        assertFalse(d.onPressUp());
        clock.advance(400);
        assertEquals(List.of(BUTTON_PRESS_TYPE_SHORT), events);
    }

    @Test
    public void heldSecondClickNeverStartsHoldStream() {
        ButtonPressDetector d = detector(new HoldOn(500));
        // first a quick click
        d.onPressDown();
        clock.advance(100);
        d.onPressUp();
        clock.advance(80);
        // then press again and hold it well past the threshold
        d.onPressDown();
        clock.advance(2000);
        d.onPressUp();
        clock.advance(500);
        // no hold events the second click is part of a multi click sequence not a fresh hold
        // it ends as the plain long press it was before hold repeat existed
        assertEquals(List.of(BUTTON_PRESS_TYPE_LONG), events);
    }

    @Test
    public void releaseJustBeforeThresholdIsShortNotHold() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(999);
        assertFalse(d.onPressUp());
        clock.advance(2000);
        assertEquals(List.of(BUTTON_PRESS_TYPE_SHORT), events);
    }

    @Test
    public void noHoldTicksAfterRelease() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1600);
        assertTrue(d.onPressUp());
        int count = events.size();
        clock.advance(5000);
        assertEquals(count, events.size());
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(count - 1));
    }

    @Test
    public void shortPressAfterHoldStartsClean() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1200);
        assertTrue(d.onPressUp());
        events.clear();
        clock.advance(50);
        d.onPressDown();
        clock.advance(100);
        assertFalse(d.onPressUp());
        clock.advance(400);
        // the hold must not leak a click into the next sequence
        assertEquals(List.of(BUTTON_PRESS_TYPE_SHORT), events);
    }

    @Test
    public void tinyIntervalIsFloored() {
        ButtonPressDetector d = detector(new HoldOn(1));
        d.onPressDown();
        clock.advance(1000);
        assertEquals(1, events.size());
        // one second of ticks at the 100ms floor not at 1ms
        clock.advance(1000);
        assertEquals(11, events.size());
        d.onPressUp();
    }

    @Test
    public void nullHoldConfigKeepsLongPress() {
        // the power button passes no hold config so its long press still reaches the reboot
        ButtonPressDetector d = new ButtonPressDetector(140, (id, type) -> events.add(type), null, clock);
        d.onPressDown();
        clock.advance(3000);
        assertFalse(d.onPressUp());
        assertEquals(List.of(BUTTON_PRESS_TYPE_LONG), events);
    }

    @Test
    public void repeatedDownWhileHoldingKeepsOneStream() {
        // a lost up edge shows as a second down. the stream must go on and still end in one release
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1000);
        d.onPressDown();
        clock.advance(500);
        assertTrue(d.onPressUp());
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD_RELEASE), events);
    }
}
