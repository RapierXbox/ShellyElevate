package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WakeRuleTest {
    private static final float EPS = 1e-4f;

    private static WakeRule rule() {
        return new WakeRule(0.97f, 5, 50);
    }

    @Test
    public void fiftyIsThePublishedCutoff() {
        WakeRule rule = rule();
        assertEquals(0.97f, rule.cutoff, EPS);
        assertEquals(5, rule.windowSize);
    }

    @Test
    public void sliderMovesTheCutoffAsBefore() {
        for (int s = 0; s <= 100; s++) {
            float old = Math.max(0.01f, Math.min(0.99f, 0.9f + (50 - s) / 100f * 0.8f));
            assertEquals(old, new WakeRule(0.9f, 5, s).cutoff, EPS);
        }
    }

    @Test
    public void everyStepBelowTheClampStaysAtLeastAsStrict() {
        int last = 5;
        for (int s = 50; s >= 0; s--) {
            WakeRule rule = new WakeRule(0.97f, 5, s);
            assertTrue(rule.windowSize >= last);
            if (rule.cutoff < WakeRule.MAX_CUTOFF) assertEquals(5, rule.windowSize);
            last = rule.windowSize;
        }
        assertEquals(12, last);
        // the clamp is never reached by a model with a low cutoff
        assertEquals(10, new WakeRule(0.5f, 10, 0).windowSize);
    }

    @Test
    public void wakesFromTheCutoffOn() {
        assertTrue(rule().accept(0.98f));
        assertFalse(rule().accept(0.96f));
    }

    @Test
    public void strictAsksForHalfTheWayToAPerfectScore() {
        WakeRule rule = new WakeRule(0.9f, 5, 50);
        assertTrue(rule.accept(0.92f));
        assertFalse(rule.acceptStrict(0.92f));
        assertTrue(rule.acceptStrict(0.96f));
        assertTrue(new WakeRule(0.97f, 5, 0).acceptStrict(0.99f));
    }
}
