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

        // moves time without running anything due like a looper busy with other work
        void advanceWithoutRunning(long ms) {
            now += ms;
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

    private ButtonPressDetector detector(ButtonPressDetector.HoldConfig cfg, ButtonPressDetector.KeyState keyState) {
        return new ButtonPressDetector(0, (id, type) -> events.add(type), cfg, keyState, clock);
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

    @Test
    public void lostReleaseEndsTheHoldStreamAtTheBlindCap() {
        // no key state to check so the shorter cap applies
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1000 + ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS + 5000);
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(events.size() - 1));
        int count = events.size();
        // no more ticks once the cap ended the stream
        clock.advance(10000);
        assertEquals(count, events.size());
        // every event before the release is a hold and the stream lasted about the cap
        for (int i = 0; i < count - 1; i++) assertEquals(BUTTON_PRESS_TYPE_HOLD, events.get(i));
        assertEquals(ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS / 500, count - 1);
    }

    @Test
    public void verifiedHoldRunsToTheLongCap() {
        // the node keeps reporting the key down so the stream outlives the blind cap
        ButtonPressDetector d = detector(new HoldOn(500), () -> Boolean.TRUE);
        d.onPressDown();
        clock.advance(1000 + ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS + 5000);
        assertEquals(BUTTON_PRESS_TYPE_HOLD, events.get(events.size() - 1));
        clock.advance(ButtonPressDetector.MAX_HOLD_MS);
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(events.size() - 1));
        assertEquals(ButtonPressDetector.MAX_HOLD_MS / 500, events.size() - 1);
        assertTrue(d.onPressUp());
    }

    @Test
    public void lostReleaseEndsTheHoldOnTheNextTick() {
        // the node says the key went up but the up edge never arrived
        Boolean[] down = {Boolean.TRUE};
        ButtonPressDetector d = detector(new HoldOn(500), () -> down[0]);
        d.onPressDown();
        clock.advance(1500);
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD), events);
        down[0] = Boolean.FALSE;
        clock.advance(500);
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD_RELEASE), events);
        clock.advance(30000);
        assertEquals(3, events.size());
        // the late real up is still swallowed so the relay stays put
        assertTrue(d.onPressUp());
        assertEquals(3, events.size());
    }

    @Test
    public void keyAlreadyUpAtHoldStartSendsOneHoldAndRelease() {
        ButtonPressDetector d = detector(new HoldOn(500), () -> Boolean.FALSE);
        d.onPressDown();
        clock.advance(5000);
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD_RELEASE), events);
        assertTrue(d.onPressUp());
    }

    @Test
    public void unknownKeyStateFallsBackToTheBlindCap() {
        ButtonPressDetector d = detector(new HoldOn(500), () -> null);
        d.onPressDown();
        clock.advance(1000 + ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS + 5000);
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(events.size() - 1));
        assertEquals(ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS / 500, events.size() - 1);
    }

    @Test
    public void releaseThatBeatsTheHoldStartIsStillAHold() {
        // the up lands on the looper before the hold start runnable at the same instant
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advanceWithoutRunning(1003);
        assertTrue(d.onPressUp());
        assertEquals(List.of(BUTTON_PRESS_TYPE_HOLD, BUTTON_PRESS_TYPE_HOLD_RELEASE), events);
        clock.advance(5000);
        // no long press and nothing more after the release
        assertEquals(2, events.size());
    }

    @Test
    public void lateDuplicateUpAfterAHoldIsSwallowed() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1600);
        assertTrue(d.onPressUp());
        int count = events.size();
        // a second delivery of the same up well after the 300ms dedupe window
        clock.advance(800);
        assertTrue(d.onPressUp());
        clock.advance(800);
        assertTrue(d.onPressUp());
        assertEquals(count, events.size());
        // a real press after that is normal again
        d.onPressDown();
        clock.advance(100);
        assertFalse(d.onPressUp());
        clock.advance(400);
        assertEquals(BUTTON_PRESS_TYPE_SHORT, events.get(events.size() - 1));
    }

    @Test
    public void intervalChangeMidHoldAppliesToTheNextTick() {
        long[] interval = {500};
        ButtonPressDetector d = detector(new ButtonPressDetector.HoldConfig() {
            @Override public boolean enabled() { return true; }
            @Override public long intervalMs() { return interval[0]; }
        });
        d.onPressDown();
        clock.advance(1000);
        assertEquals(1, events.size());
        // the tick already queued at 500ms still fires then the new interval takes over
        interval[0] = 200;
        clock.advance(500);
        assertEquals(2, events.size());
        clock.advance(1000);
        assertEquals(7, events.size());
        assertTrue(d.onPressUp());
        assertEquals(BUTTON_PRESS_TYPE_HOLD_RELEASE, events.get(events.size() - 1));
    }

    @Test
    public void holdReleaseSkipsTheRelayToggle() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1600);
        assertFalse(ButtonHandler.releaseTogglesRelay(d, 0));
        // a late duplicate up after the hold must not toggle either
        clock.advance(800);
        assertFalse(ButtonHandler.releaseTogglesRelay(d, 0));
    }

    @Test
    public void shortPressStillTogglesTheRelay() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(100);
        assertTrue(ButtonHandler.releaseTogglesRelay(d, 0));
    }

    @Test
    public void powerButtonNeverTogglesARelay() {
        ButtonPressDetector d = new ButtonPressDetector(ButtonHandler.POWER_BUTTON_ID, (id, type) -> events.add(type), null, clock);
        d.onPressDown();
        clock.advance(100);
        assertFalse(ButtonHandler.releaseTogglesRelay(d, ButtonHandler.POWER_BUTTON_ID));
    }

    @Test
    public void lateReleaseAfterTheCapIsSwallowed() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1000 + ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS + 500);
        int count = events.size();
        // the real release arrives late. it must not fire anything and must still suppress the relay
        assertTrue(d.onPressUp());
        clock.advance(2000);
        assertEquals(count, events.size());
    }

    @Test
    public void pressAfterACappedHoldWorksNormally() {
        ButtonPressDetector d = detector(new HoldOn(500));
        d.onPressDown();
        clock.advance(1000 + ButtonPressDetector.MAX_UNVERIFIED_HOLD_MS + 500);
        events.clear();
        // the release was lost for good. the next press is a plain short press
        d.onPressDown();
        clock.advance(100);
        assertFalse(d.onPressUp());
        clock.advance(1000);
        assertEquals(List.of(BUTTON_PRESS_TYPE_SHORT), events);
    }
}
