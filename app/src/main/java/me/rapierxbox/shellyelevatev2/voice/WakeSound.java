package me.rapierxbox.shellyelevatev2.voice;

import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_WAKE_SOUND_FILE;
import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_WAKE_SOUND_SET;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mApplicationContext;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Random;

import me.rapierxbox.shellyelevatev2.helper.AudioOutput;
import me.rapierxbox.shellyelevatev2.settings.SettingsRegistry;

// the uploaded or generated sound that plays instead of the wake tone
final class WakeSound {
    private static final String TAG = "WakeSound";
    static final int MAX_MS = 5_000;
    // the last samples are still in the output buffer when the length is over
    static final int TAIL_MS = 250;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Random random = new Random();
    private MediaPlayer player;
    // the clip of the uploaded set that played last so a random pick does not repeat it
    private File lastSound;

    // loads the sound and returns how long it plays or 0 without a usable file
    // blocks for the short local load so never call it on the main thread
    synchronized int load() {
        release();
        File file = pickSound();
        if (file == null) return 0;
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

    // the file to play: a random clip of the uploaded set that is not the one before,
    // else the single uploaded sound, else null so the built in tone plays
    private File pickSound() {
        File zip = SettingsRegistry.uploadFile(mApplicationContext, SP_VOICE_WAKE_SOUND_SET);
        if (zip.isFile()) {
            try {
                List<File> clips = ThinkingSounds.unpack(zip, new File(mApplicationContext.getCacheDir(), "wake_sounds"));
                if (clips.size() > 1) clips.remove(lastSound);
                if (!clips.isEmpty()) {
                    lastSound = clips.get(random.nextInt(clips.size()));
                    return lastSound;
                }
            } catch (IOException | RuntimeException e) {
                // a broken set must not leave the wake word dead, so fall back to the tone
                Log.w(TAG, "could not unpack the wake sounds: " + e.getMessage());
            }
        }
        File file = SettingsRegistry.uploadFile(mApplicationContext, SP_VOICE_WAKE_SOUND_FILE);
        return file.isFile() ? file : null;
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
