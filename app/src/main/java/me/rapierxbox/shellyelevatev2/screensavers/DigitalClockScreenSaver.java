package me.rapierxbox.shellyelevatev2.screensavers;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

import java.lang.ref.WeakReference;

import me.rapierxbox.shellyelevatev2.MainActivity;
import me.rapierxbox.shellyelevatev2.helper.ForegroundActivities;
import me.rapierxbox.shellyelevatev2.screensavers.activities.DigitalClockAndDateScreenSaverActivity;

// one class serves both clock savers and hides the date row when not wanted
// over the dashboard the clock is a view of MainActivity. an activity on top would stop the
// webview, home assistant would lose its connection and the page would reload on wake
public class DigitalClockScreenSaver extends ScreenSaver {
    private final boolean showDate;

    // the host showing the clock right now. only touched on the main thread
    private WeakReference<MainActivity> clockHost;

    public DigitalClockScreenSaver(boolean showDate) {
        this.showDate = showDate;
    }

    // start and end are both posted so they run in the order the manager called them
    @Override
    public void onStart(Context context) {
        runOnMainThread(() -> {
            Activity front = ForegroundActivities.resumedActivity();
            if (front instanceof MainActivity && ((MainActivity) front).showClock(showDate)) {
                clockHost = new WeakReference<>((MainActivity) front);
                return;
            }
            Intent intent = new Intent(context, DigitalClockAndDateScreenSaverActivity.class);
            intent.putExtra("date", showDate);
            // NEW_TASK is required since appContext (not an Activity) starts this
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        });
    }

    // the activity finishes itself on INTENT_END_SCREENSAVER
    @Override
    public void onEnd(Context context) {
        runOnMainThread(() -> {
            MainActivity host = clockHost != null ? clockHost.get() : null;
            clockHost = null;
            if (host != null) host.hideClock();
        });
    }

    @Override
    public String getName() {
        return showDate ? "Clock and date" : "Clock";
    }
}
