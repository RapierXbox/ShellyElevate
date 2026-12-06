package me.rapierxbox.shellyelevatev2.helper;

import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_HOLD;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_HOLD_RELEASE;
import static me.rapierxbox.shellyelevatev2.Constants.BUTTON_PRESS_TYPE_SHORT;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HoldEventGateTest {

    @Test
    public void newerHoldDropsTheQueuedOne() {
        HoldEventGate gate = new HoldEventGate();
        long first = gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        long second = gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        assertFalse(gate.shouldSend(0, BUTTON_PRESS_TYPE_HOLD, first));
        assertTrue(gate.shouldSend(0, BUTTON_PRESS_TYPE_HOLD, second));
    }

    @Test
    public void holdReleaseDropsQueuedHoldsAndIsNeverDropped() {
        HoldEventGate gate = new HoldEventGate();
        long hold = gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        long release = gate.queued(0, BUTTON_PRESS_TYPE_HOLD_RELEASE);
        gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        assertFalse(gate.shouldSend(0, BUTTON_PRESS_TYPE_HOLD, hold));
        assertTrue(gate.shouldSend(0, BUTTON_PRESS_TYPE_HOLD_RELEASE, release));
    }

    @Test
    public void buttonsAreIndependent() {
        HoldEventGate gate = new HoldEventGate();
        long a = gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        gate.queued(1, BUTTON_PRESS_TYPE_HOLD);
        assertTrue(gate.shouldSend(0, BUTTON_PRESS_TYPE_HOLD, a));
    }

    @Test
    public void otherPressTypesAlwaysGoOut() {
        HoldEventGate gate = new HoldEventGate();
        long shortTicket = gate.queued(0, BUTTON_PRESS_TYPE_SHORT);
        gate.queued(0, BUTTON_PRESS_TYPE_HOLD);
        assertTrue(gate.shouldSend(0, BUTTON_PRESS_TYPE_SHORT, shortTicket));
    }
}
