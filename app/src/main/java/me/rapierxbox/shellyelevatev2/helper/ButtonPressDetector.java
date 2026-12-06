package me.rapierxbox.shellyelevatev2.helper;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import me.rapierxbox.shellyelevatev2.Constants;

// detects short long double and triple presses
// the callback fires once per press sequence after MULTI_CLICK_TIMEOUT_MS has elapsed since the last release
//
// when hold repeat is enabled for the button a press held past the long threshold emits a stream of
// hold events every interval and one hold_release on let go instead of the single long press on release
// this is what lets home assistant dim a light while a button is held (#129)
public class ButtonPressDetector {
    private static final long LONG_PRESS_MIN_MS = 1000;
    private static final long MULTI_CLICK_TIMEOUT_MS = 400;
    // floor the interval so a tiny value cannot flood the callback and the main looper
    static final long MIN_HOLD_INTERVAL_MS = 100;
    // a lost release would keep the hold stream going forever so it ends on its own after this long
    // the long cap only applies while the input node confirms the key is still down
    static final long MAX_HOLD_MS = 60000;
    // without a key state to check a lost release would dim for the whole cap so the blind cap is shorter
    static final long MAX_UNVERIFIED_HOLD_MS = 20000;

    private long pressDownTimeMs = 0;
    private int clickCount = 0;
    private boolean holdActive = false;
    private long holdStartMs = 0;
    // the last sequence ended in a hold so an up with no down since is a late or duplicate release
    private boolean swallowUp = false;
    private final Scheduler scheduler;
    private Runnable multiClickTimeoutRunnable = null;
    private Runnable holdStartRunnable = null;
    private Runnable holdTickRunnable = null;
    private final Callback callback;
    private final HoldConfig holdConfig;
    private final KeyState keyState;
    private final int buttonId;

    public interface Callback {
        void onButtonPress(int buttonId, String pressType);
    }

    // read live on every press so toggling hold repeat or changing the interval needs no restart
    public interface HoldConfig {
        boolean enabled();
        long intervalMs();
    }

    // asks the input layer whether the key is down right now
    public interface KeyState {
        // true held false released null when it cannot tell
        Boolean isDown();
    }

    // the delay and clock seam so the press logic can run under a plain junit harness with no looper
    interface Scheduler {
        long now();
        void postDelayed(Runnable r, long delayMs);
        void removeCallbacks(Runnable r);
    }

    // production scheduler backed by the main looper. monotonic so a time sync mid press cannot bend the duration
    private static final class HandlerScheduler implements Scheduler {
        private final Handler handler = new Handler(Looper.getMainLooper());
        @Override public long now() { return SystemClock.elapsedRealtime(); }
        @Override public void postDelayed(Runnable r, long delayMs) { handler.postDelayed(r, delayMs); }
        @Override public void removeCallbacks(Runnable r) { handler.removeCallbacks(r); }
    }

    private static final HoldConfig DISABLED = new HoldConfig() {
        @Override public boolean enabled() { return false; }
        @Override public long intervalMs() { return 0; }
    };

    public ButtonPressDetector(int buttonId, Callback callback) {
        this(buttonId, callback, DISABLED);
    }

    public ButtonPressDetector(int buttonId, Callback callback, HoldConfig holdConfig) {
        this(buttonId, callback, holdConfig, (KeyState) null);
    }

    public ButtonPressDetector(int buttonId, Callback callback, HoldConfig holdConfig, KeyState keyState) {
        this(buttonId, callback, holdConfig, keyState, new HandlerScheduler());
    }

    // package private so tests can drive a fake scheduler with virtual time
    ButtonPressDetector(int buttonId, Callback callback, HoldConfig holdConfig, Scheduler scheduler) {
        this(buttonId, callback, holdConfig, null, scheduler);
    }

    ButtonPressDetector(int buttonId, Callback callback, HoldConfig holdConfig, KeyState keyState,
                        Scheduler scheduler) {
        this.buttonId = buttonId;
        this.callback = callback;
        this.holdConfig = holdConfig != null ? holdConfig : DISABLED;
        this.keyState = keyState;
        this.scheduler = scheduler;
    }

    public void onPressDown() {
        // suspend any pending multi click decision while a new press is held
        if (multiClickTimeoutRunnable != null) {
            scheduler.removeCallbacks(multiClickTimeoutRunnable);
        }
        // a real down ends the window for late releases of the last hold
        swallowUp = false;
        pressDownTimeMs = scheduler.now();
        clickCount++;

        // arm the hold stream only on the first press of a sequence so a held second click never starts it
        cancelHoldStart();
        if (clickCount == 1 && holdConfig.enabled()) {
            holdStartRunnable = this::startHold;
            scheduler.postDelayed(holdStartRunnable, LONG_PRESS_MIN_MS);
        }
    }

    // returns true when the release ended a hold stream so the caller can skip the usual release action
    public boolean onPressUp() {
        boolean holdArmed = holdStartRunnable != null;
        cancelHoldStart();

        if (holdActive) {
            endHold();
            return true;
        }
        // stays set until the next down so every stray up after a hold is swallowed
        if (swallowUp) return true;

        if (pressDownTimeMs == 0) return false;

        long pressDurationMs = scheduler.now() - pressDownTimeMs;
        pressDownTimeMs = 0;

        // long press fires immediately on release short presses defer to the
        // multi click timeout so they can still be upgraded to double/triple
        if (pressDurationMs >= LONG_PRESS_MIN_MS) {
            if (holdArmed) {
                // the release beat the hold start on the looper. still a hold so no long and no relay toggle
                fireHold();
                endHold();
                return true;
            }
            fireCallback(Constants.BUTTON_PRESS_TYPE_LONG);
        } else {
            scheduleMultiClickTimeout();
        }
        return false;
    }

    private void startHold() {
        holdStartRunnable = null;
        holdActive = true;
        holdStartMs = scheduler.now();
        // the first hold fires at the threshold then the ticks repeat at the interval until release
        fireHold();
        // the release edge may already be lost so check before arming any tick
        if (Boolean.FALSE.equals(queryKeyState())) {
            endHold();
            return;
        }
        scheduleHoldTick();
    }

    private void scheduleHoldTick() {
        long interval = Math.max(MIN_HOLD_INTERVAL_MS, holdConfig.intervalMs());
        holdTickRunnable = () -> {
            holdTickRunnable = null;
            Boolean down = queryKeyState();
            long cap = down == null ? MAX_UNVERIFIED_HOLD_MS : MAX_HOLD_MS;
            // a key the node reports as up lost its release edge. a pending one gets swallowed later
            if (Boolean.FALSE.equals(down) || scheduler.now() - holdStartMs >= cap) {
                endHold();
                return;
            }
            fireHold();
            scheduleHoldTick();
        };
        scheduler.postDelayed(holdTickRunnable, interval);
    }

    private Boolean queryKeyState() {
        if (keyState == null) return null;
        try {
            return keyState.isDown();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // stops the stream and sends the one hold_release
    private void endHold() {
        cancelHoldTick();
        holdActive = false;
        pressDownTimeMs = 0;
        clickCount = 0;
        swallowUp = true;
        if (callback != null) callback.onButtonPress(buttonId, Constants.BUTTON_PRESS_TYPE_HOLD_RELEASE);
    }

    private void fireHold() {
        if (callback != null) callback.onButtonPress(buttonId, Constants.BUTTON_PRESS_TYPE_HOLD);
    }

    private void cancelHoldStart() {
        if (holdStartRunnable != null) {
            scheduler.removeCallbacks(holdStartRunnable);
            holdStartRunnable = null;
        }
    }

    private void cancelHoldTick() {
        if (holdTickRunnable != null) {
            scheduler.removeCallbacks(holdTickRunnable);
            holdTickRunnable = null;
        }
    }

    private void scheduleMultiClickTimeout() {
        if (multiClickTimeoutRunnable != null) {
            scheduler.removeCallbacks(multiClickTimeoutRunnable);
        }

        multiClickTimeoutRunnable = () -> {
            String finalPressType;
            if (clickCount >= 3) {
                finalPressType = Constants.BUTTON_PRESS_TYPE_TRIPLE;
            } else if (clickCount >= 2) {
                finalPressType = Constants.BUTTON_PRESS_TYPE_DOUBLE;
            } else {
                finalPressType = Constants.BUTTON_PRESS_TYPE_SHORT;
            }
            fireCallback(finalPressType);
        };

        scheduler.postDelayed(multiClickTimeoutRunnable, MULTI_CLICK_TIMEOUT_MS);
    }

    private void fireCallback(String pressType) {
        clickCount = 0;
        if (multiClickTimeoutRunnable != null) {
            scheduler.removeCallbacks(multiClickTimeoutRunnable);
            multiClickTimeoutRunnable = null;
        }
        if (callback != null) {
            callback.onButtonPress(buttonId, pressType);
        }
    }
}
