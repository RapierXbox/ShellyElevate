package me.rapierxbox.shellyelevatev2.voice;

import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_WAKE_SOUND_FILE;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mApplicationContext;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;

import me.rapierxbox.shellyelevatev2.helper.AudioOutput;
import me.rapierxbox.shellyelevatev2.settings.SettingsRegistry;

// the uploaded or generated sound that plays instead of the wake tone
final class WakeSound {
    private static final String TAG = "WakeSound";
    static final int MAX_MS = 5_000;
    // the last samples are still in the output buffer when the length is over
    static final int TAIL_MS = 250;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;

    // loads the sound and returns how long it plays or 0 without a usable file
    // blocks for the short local load so never call it on the main thread
    synchronized int load() {
        release();
        File file = SettingsRegistry.uploadFile(mApplicationContext, SP_VOICE_WAKE_SOUND_FILE);
        if (!file.isFile()) return 0;
        MediaPlayer p = AudioOutput.voicePlayer();
        try {
            p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            p.setDataSource(file.getPath());
            AudioOutput.applyVoice(p);
            p.prepare();
            int ms = playTime(p.getDuration());
            if (ms > 0) {
                player = p;
                return ms;
            }
        } catch (Exception e) {
            Log.w(TAG, "could not load the wake sound: " + e.getMessage());
        }
        p.release();
        return 0;
    }

    // some formats have no length and then the sound gets the whole time
    static int playTime(int durationMs) {
        return durationMs <= 0 ? MAX_MS : Math.min(MAX_MS, durationMs);
    }

    synchronized boolean start(int ms) {
        MediaPlayer p = player;
        if (p == null) return false;
        try {
            p.start();
        } catch (RuntimeException e) {
            Log.w(TAG, "wake sound failed: " + e.getMessage());
            release();
            return false;
        }
        main.postDelayed(() -> release(p), ms + TAIL_MS);
        return true;
    }

    private synchronized void release(MediaPlayer p) {
        if (player == p) release();
    }

    synchronized void release() {
        if (player != null) player.release();
        player = null;
    }
}
