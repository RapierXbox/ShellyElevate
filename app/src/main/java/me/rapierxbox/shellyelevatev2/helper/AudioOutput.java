package me.rapierxbox.shellyelevatev2.helper;

import static me.rapierxbox.shellyelevatev2.Constants.SP_ANNOUNCE_VOLUME;
import static me.rapierxbox.shellyelevatev2.Constants.SP_AUDIO_BOOST;
import static me.rapierxbox.shellyelevatev2.Constants.SP_AUDIO_OUTPUT;
import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_REPLY_VOLUME;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mApplicationContext;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mSharedPreferences;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import me.rapierxbox.shellyelevatev2.SettingsParser;

// where the app plays its sounds and read on every play so a change applies to the next sound
// auto follows the system so a connected bluetooth speaker gets everything
// builtin keeps everything on the display
// split sends only music to bluetooth and keeps announcements and voice on the display at their own level
public final class AudioOutput {
    public static final String OUTPUT_AUTO = "auto";
    public static final String OUTPUT_BUILTIN = "builtin";
    public static final String OUTPUT_SPLIT = "split";

    public static final int MAX_BOOST_DB = 15;

    private static final String TAG = "AudioOutput";
    // split can send music and voice to different outputs so each has its own session
    private static final Boost musicBoost = new Boost();
    private static final Boost voiceBoost = new Boost();

    private AudioOutput() {}

    // a new boost or output also changes what already plays
    public static void start() {
        SettingsParser.addChangeListener(changes -> {
            if (changes.has(SP_AUDIO_BOOST) || changes.has(SP_AUDIO_OUTPUT)) applyBoost();
        });
        AudioManager am = (AudioManager) mApplicationContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        am.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { applyBoost(); }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { applyBoost(); }
        }, new Handler(Looper.getMainLooper()));
    }

    public static MediaPlayer musicPlayer() {
        return newPlayer(musicBoost.session());
    }

    // for announcements and everything of the voice assistant
    public static MediaPlayer voicePlayer() {
        return newPlayer(voiceBoost.session());
    }

    public static int voiceSession() {
        return voiceBoost.session();
    }

    private static MediaPlayer newPlayer(int session) {
        MediaPlayer player = new MediaPlayer();
        if (session != AudioManager.AUDIO_SESSION_ID_GENERATE) player.setAudioSessionId(session);
        return player;
    }

    private static void applyBoost() {
        int db = Math.max(0, Math.min(MAX_BOOST_DB, mSharedPreferences.getInt(SP_AUDIO_BOOST, 0)));
        // a bluetooth speaker is loud enough on its own
        boolean bluetooth = db > 0 && bluetoothConnected();
        // before android 9 the output setting has no effect so everything follows the system
        String output = Build.VERSION.SDK_INT < Build.VERSION_CODES.P ? OUTPUT_AUTO : output();
        musicBoost.apply(bluetooth && !OUTPUT_BUILTIN.equals(output) ? 0 : db);
        voiceBoost.apply(bluetooth && OUTPUT_AUTO.equals(output) ? 0 : db);
    }

    public static void routeMusic(MediaPlayer player) {
        applyBoost();
        route(player, OUTPUT_BUILTIN.equals(output()));
    }

    public static void routeAnnounce(MediaPlayer player) {
        applyBoost();
        route(player, !OUTPUT_AUTO.equals(output()));
    }

    // voice replies tones and the thinking sound
    public static void applyVoice(MediaPlayer player) {
        applyBoost();
        route(player, !OUTPUT_AUTO.equals(output()));
        float gain = gain(SP_VOICE_REPLY_VOLUME);
        player.setVolume(gain, gain);
    }

    // tracks are never reused so auto leaves them alone
    public static void applyVoice(AudioTrack track) {
        applyBoost();
        if (OUTPUT_AUTO.equals(output())) return;
        track.setPreferredDevice(builtInSpeaker());
        track.setVolume(gain(SP_VOICE_REPLY_VOLUME));
    }

    // the voice reply level for a player that sets its own volume
    public static float replyGain() {
        return gain(SP_VOICE_REPLY_VOLUME);
    }

    public static float announceGain() {
        return gain(SP_ANNOUNCE_VOLUME);
    }

    // player gain on top of the speaker volume and only split has levels of its own
    private static float gain(String key) {
        return OUTPUT_SPLIT.equals(output()) ? mSharedPreferences.getInt(key, 100) / 100f : 1f;
    }

    // null hands a reused player back to the system
    // call after setDataSource. before it the native player does not exist yet and android drops the device
    private static void route(MediaPlayer player, boolean builtIn) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        player.setPreferredDevice(builtIn ? builtInSpeaker() : null);
    }

    private static String output() {
        return mSharedPreferences.getString(SP_AUDIO_OUTPUT, OUTPUT_AUTO);
    }

    // null without a built-in speaker which leaves the routing to the system
    private static AudioDeviceInfo builtInSpeaker() {
        return device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
    }

    private static boolean bluetoothConnected() {
        return device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) != null;
    }

    private static AudioDeviceInfo device(int type) {
        AudioManager am = (AudioManager) mApplicationContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        for (AudioDeviceInfo device : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getType() == type) return device;
        }
        return null;
    }

    // gain above full volume for every player of one audio session
    // the enhancer compresses the peaks so a moderate boost does not clip
    private static final class Boost {
        private int session = AudioManager.AUDIO_SESSION_ID_GENERATE;
        private LoudnessEnhancer effect;
        private int appliedDb;

        // the generate id when the system gives none and then the player picks its own without a boost
        synchronized int session() {
            if (session == AudioManager.AUDIO_SESSION_ID_GENERATE) {
                AudioManager am = (AudioManager) mApplicationContext.getSystemService(Context.AUDIO_SERVICE);
                int id = am == null ? AudioManager.ERROR : am.generateAudioSessionId();
                if (id > 0) session = id;
            }
            return session;
        }

        synchronized void apply(int db) {
            if (db == 0) {
                release();
                return;
            }
            // the effect dies with the audio server so a failed one gets a second try
            if (!tryApply(db) && !tryApply(db)) Log.w(TAG, "volume boost not available");
        }

        private boolean tryApply(int db) {
            int id = session();
            if (id == AudioManager.AUDIO_SESSION_ID_GENERATE) return false;
            try {
                if (effect == null) effect = new LoudnessEnhancer(id);
                effect.setTargetGain(db * 100);
                if (effect.setEnabled(true) != LoudnessEnhancer.SUCCESS) throw new IllegalStateException("not enabled");
                if (appliedDb != db) Log.i(TAG, "volume boost " + db + " dB on session " + id);
                appliedDb = db;
                return true;
            } catch (RuntimeException e) {
                Log.w(TAG, "volume boost failed: " + e.getMessage());
                release();
                return false;
            }
        }

        private void release() {
            if (effect != null) effect.release();
            effect = null;
            appliedDb = 0;
        }
    }
}
