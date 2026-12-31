package me.rapierxbox.shellyelevatev2.screensavers

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import androidx.core.view.isVisible
import me.rapierxbox.shellyelevatev2.databinding.DigitalClockAndDateScreenSaverBinding
import java.text.SimpleDateFormat
import java.util.Date

// the black clock screen. shown over the live dashboard by MainActivity and
// by DigitalClockAndDateScreenSaverActivity when something else is in front
// ticks from creation until release
@SuppressLint("ClickableViewAccessibility", "UnspecifiedRegisterReceiverFlag")
class ClockFace(
    private val context: Context,
    inflater: LayoutInflater,
    private val showDate: Boolean,
    onTouch: (MotionEvent) -> Unit,
) {
    private val binding = DigitalClockAndDateScreenSaverBinding.inflate(inflater)
    private val timeFormatter = SimpleDateFormat.getTimeInstance(SimpleDateFormat.SHORT)
    private val dateFormatter = SimpleDateFormat.getDateInstance(SimpleDateFormat.MEDIUM)

    val view: View get() = binding.root

    private val timeTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = updateTime()
    }

    init {
        binding.dateText.isVisible = showDate
        // takes every touch so nothing below the clock reacts to the wake tap
        binding.swipeDetectionOverlay.setOnTouchListener { _, event ->
            onTouch(event)
            true
        }
        updateTime()
        context.registerReceiver(timeTickReceiver, IntentFilter(Intent.ACTION_TIME_TICK))
    }

    fun release() = context.unregisterReceiver(timeTickReceiver)

    private fun updateTime() {
        val now = Date()
        binding.clockText.text = timeFormatter.format(now)
        if (showDate) binding.dateText.text = dateFormatter.format(now)
    }
}
