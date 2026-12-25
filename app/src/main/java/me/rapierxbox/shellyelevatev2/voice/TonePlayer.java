package me.rapierxbox.shellyelevatev2.voice;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.Executor;

import me.rapierxbox.shellyelevatev2.helper.AudioOutput;

public class TonePlayer {
    private static final String TAG = "TonePlayer";
    private static final int SAMPLE_RATE = 44100;

    private static final double WAKE_FREQ = 660.0;
    private static final double WAKE_DURATION_SEC = 0.8;
    private static final double WAKE_DECAY = 5.0;
    private static final double END_FREQ = 440.0;
    private static final double END_DURATION_SEC = 0.5;
    private static final double END_DECAY = 9.0;
    // timer alarm: beep beep, higher and flatter than the wake ding so the two are not mixed up
    private static final double ALARM_FREQ = 1000.0;
    private static final double ALARM_BEEP_SEC = 0.12;
    private static final double ALARM_GAP_SEC = 0.10;
    private static final int ALARM_BEEPS = 2;
    private static final double ALARM_DURATION_SEC = ALARM_BEEPS * (ALARM_BEEP_SEC + ALARM_GAP_SEC);

    private final Executor executor;
    private final short[] wakeBuffer;
    private final short[] endBuffer;
    private final short[] alarmBuffer;

    public TonePlayer(Executor executor) {
        this.executor = executor;
        this.wakeBuffer = render(WAKE_FREQ, WAKE_DURATION_SEC, WAKE_DECAY);
        this.endBuffer = render(END_FREQ, END_DURATION_SEC, END_DECAY);
        this.alarmBuffer = renderBeeps();
    }

    public void playWake() { play(wakeBuffer, WAKE_DURATION_SEC); }
    public void playEnd() { play(endBuffer, END_DURATION_SEC); }
    public void playAlarm() { play(alarmBuffer, ALARM_DURATION_SEC); }

    private void play(short[] buf, double durationSec) {
        executor.execute(() -> {
            AudioTrack track = null;
            try {
                track = new AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        buf.length * 2, AudioTrack.MODE_STATIC, AudioOutput.voiceSession());
                AudioOutput.applyVoice(track);
                track.write(buf, 0, buf.length);
                track.play();
                Thread.sleep((long) (durationSec * 1000) + 200);
                track.stop();
            } catch (InterruptedException e) {
                // restore interrupt status so the executor thread notices a pending shutdown
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                Log.w(TAG, "could not play tone", e);
            } finally {
                if (track != null) { try { track.release(); } catch (Exception ignored) {} }
            }
        });
    }

    private static short[] renderBeeps() {
        short[] beep = render(ALARM_FREQ, ALARM_BEEP_SEC, 1.5);
        int step = beep.length + (int) (SAMPLE_RATE * ALARM_GAP_SEC);
        short[] buf = new short[step * ALARM_BEEPS];
        for (int i = 0; i < ALARM_BEEPS; i++) System.arraycopy(beep, 0, buf, i * step, beep.length);
        return buf;
    }

    // renders a sine tone with a 5 ms linear attack and exponential decay
    // the attack ramp avoids the audible click an instant-on tone produces
    // the decay shapes the tail so wake and end cues feel distinct
    private static short[] render(double freq, double durationSec, double decayConstant) {
        int numSamples = (int) (SAMPLE_RATE * durationSec);
        int attackSamples = SAMPLE_RATE / 200;
        short[] buf = new short[numSamples];
        for (int i = 0; i < numSamples; i++) {
            double attack = i < attackSamples ? (double) i / attackSamples : 1.0;
            double envelope = attack * Math.exp(-decayConstant * i / numSamples);
            // 0.75 headroom keeps the peak below clipping after the envelope
            buf[i] = (short) (Short.MAX_VALUE * 0.75 * envelope
                    * Math.sin(2.0 * Math.PI * freq * i / SAMPLE_RATE));
        }
        return buf;
    }
}
