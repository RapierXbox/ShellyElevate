package me.rapierxbox.shellyelevatev2.helper;

import android.os.Handler;
import android.os.Looper;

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

    private long pressDownTimeMs = 0;
    private int clickCount = 0;
    private boolean holdActive = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable multiClickTimeoutRunnable = null;
    private Runnable holdStartRunnable = null;
    private Runnable holdTickRunnable = null;
    private final Callback callback;
    private final HoldConfig holdConfig;
    private final int buttonId;

    public interface Callback {
        void onButtonPress(int buttonId, String pressType);
    }

    // read live on every press so toggling hold repeat or changing the interval needs no restart
    public interface HoldConfig {
        boolean enabled();
        long intervalMs();
    }

    private static final HoldConfig DISABLED = new HoldConfig() {
        @Override public boolean enabled() { return false; }
        @Override public long intervalMs() { return 0; }
    };

    public ButtonPressDetector(int buttonId, Callback callback) {
        this(buttonId, callback, DISABLED);
    }

    public ButtonPressDetector(int buttonId, Callback callback, HoldConfig holdConfig) {
        this.buttonId = buttonId;
        this.callback = callback;
        this.holdConfig = holdConfig != null ? holdConfig : DISABLED;
    }

    public void onPressDown() {
        // suspend any pending multi click decision while a new press is held
        if (multiClickTimeoutRunnable != null) {
            handler.removeCallbacks(multiClickTimeoutRunnable);
        }
        pressDownTimeMs = System.currentTimeMillis();
        clickCount++;

        // arm the hold stream only on the first press of a sequence so a held second click never starts it
        cancelHoldStart();
        if (clickCount == 1 && holdConfig.enabled()) {
            holdStartRunnable = this::startHold;
            handler.postDelayed(holdStartRunnable, LONG_PRESS_MIN_MS);
        }
    }

    // returns true when the release ended a hold stream so the caller can skip the usual release action
    public boolean onPressUp() {
        cancelHoldStart();

        if (holdActive) {
            cancelHoldTick();
            holdActive = false;
            pressDownTimeMs = 0;
            clickCount = 0;
            if (callback != null) callback.onButtonPress(buttonId, Constants.BUTTON_PRESS_TYPE_HOLD_RELEASE);
            return true;
        }

        if (pressDownTimeMs == 0) return false;

        long pressDurationMs = System.currentTimeMillis() - pressDownTimeMs;
        pressDownTimeMs = 0;

        // long press fires immediately on release short presses defer to the
        // multi click timeout so they can still be upgraded to double/triple
        if (pressDurationMs >= LONG_PRESS_MIN_MS) {
            fireCallback(Constants.BUTTON_PRESS_TYPE_LONG);
        } else {
            scheduleMultiClickTimeout();
        }
        return false;
    }

    private void startHold() {
        holdStartRunnable = null;
        holdActive = true;
        // the first hold fires at the threshold then the ticks repeat at the interval until release
        fireHold();
        scheduleHoldTick();
    }

    private void scheduleHoldTick() {
        long interval = Math.max(MIN_HOLD_INTERVAL_MS, holdConfig.intervalMs());
        holdTickRunnable = () -> {
            fireHold();
            scheduleHoldTick();
        };
        handler.postDelayed(holdTickRunnable, interval);
    }

    private void fireHold() {
        if (callback != null) callback.onButtonPress(buttonId, Constants.BUTTON_PRESS_TYPE_HOLD);
    }

    private void cancelHoldStart() {
        if (holdStartRunnable != null) {
            handler.removeCallbacks(holdStartRunnable);
            holdStartRunnable = null;
        }
    }

    private void cancelHoldTick() {
        if (holdTickRunnable != null) {
            handler.removeCallbacks(holdTickRunnable);
            holdTickRunnable = null;
        }
    }

    private void scheduleMultiClickTimeout() {
        if (multiClickTimeoutRunnable != null) {
            handler.removeCallbacks(multiClickTimeoutRunnable);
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

        handler.postDelayed(multiClickTimeoutRunnable, MULTI_CLICK_TIMEOUT_MS);
    }

    private void fireCallback(String pressType) {
        clickCount = 0;
        if (multiClickTimeoutRunnable != null) {
            handler.removeCallbacks(multiClickTimeoutRunnable);
            multiClickTimeoutRunnable = null;
        }
        if (callback != null) {
            callback.onButtonPress(buttonId, pressType);
        }
    }
}
