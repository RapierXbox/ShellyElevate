package me.rapierxbox.shellyelevatev2.screensavers.activities

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import me.rapierxbox.shellyelevatev2.BuildConfig
import me.rapierxbox.shellyelevatev2.Constants.INTENT_END_SCREENSAVER
import me.rapierxbox.shellyelevatev2.ShellyElevateApplication
import me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mScreenSaverManager
import me.rapierxbox.shellyelevatev2.screensavers.ClockFace

// the clock over settings or another app. over the dashboard MainActivity shows it itself
class DigitalClockAndDateScreenSaverActivity : Activity() {
    private var clock: ClockFace? = null

    private val endScreenSaverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val clock = ClockFace(this, layoutInflater, intent.getBooleanExtra("date", false)) { event ->
            if (BuildConfig.DEBUG) Log.d(TAG, "Received touch event: $event")
            ShellyElevateApplication.mSwipeHelper?.onTouchEvent(event)
            mScreenSaverManager.onTouchEvent(event)
        }
        this.clock = clock
        setContentView(clock.view)

        // local broadcast so other apps cannot spoof the end intent
        LocalBroadcastManager.getInstance(this)
            .registerReceiver(endScreenSaverReceiver, IntentFilter(INTENT_END_SCREENSAVER))
        // a proximity wake right after the start can send the end before the receiver existed
        if (!mScreenSaverManager.isScreenSaverRunning) finish()
    }

    override fun onDestroy() {
        super.onDestroy()

        clock?.release()
        clock = null
        LocalBroadcastManager.getInstance(this).unregisterReceiver(endScreenSaverReceiver)
    }

    // sw terminal edges must keep working while the screensaver holds focus
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (ShellyElevateApplication.mSwInputHandler?.onKeyEvent(event) == true)
                || (ShellyElevateApplication.mButtonHandler?.onKeyEvent(event) == true)
                || super.dispatchKeyEvent(event)

    companion object {
        private const val TAG = "DigitalClockAndDateScreenSaverActivity"
    }
}
