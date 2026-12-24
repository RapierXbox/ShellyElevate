package me.rapierxbox.shellyelevatev2.voice;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioRecord;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.RequiresPermission;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import me.rapierxbox.shellyelevatev2.BuildConfig;
import me.rapierxbox.shellyelevatev2.Constants;

// generic microwakeword runner for any model with the mww tensor layout
// though only okay nabu is exercised in ci
// models live in files/wakewords/<name>.tflite plus an optional <name>.json
// all model and stream state is guarded by this so a reload or destroy can never
// close an interpreter while the listen loop is inside an inference
public class WakeWordDetector {
    private static final String TAG = "WakeWordDetector";

    // 100 ms which is 10 mel hops
    private static final int CHUNK_BYTES = NativeMelExtractor.HOP_SAMPLES * 2 * 10;
    private static final long SHUTDOWN_TIMEOUT_MS = 1_000L;
    // waits between tries to get a lost mic back
    static final long RETRY_MIN_MS = 1_000L;
    static final long RETRY_MAX_MS = 30_000L;
    static final long RETRY_RESET_MS = 5_000L;
    private static final int PRE_ROLL_BYTES = 2 * NativeMelExtractor.SAMPLE_RATE * 2;
    private static final long SCORE_BROADCAST_INTERVAL_MS = 50L;
    private static final int MIN_SLICES_BEFORE_DETECTION = 100;

    // mww v2 defaults used when the companion json leaves them out
    private static final int DEFAULT_WAKE_WINDOW = 10;
    private static final int DEFAULT_VAD_WINDOW = 5;
    private static final float DEFAULT_CUTOFF = 0.5f;

    public static final String VAD_MODEL_NAME = "vad";
    // the vad only runs for a wake candidate and then replays its ring
    // it looks back about 24 windows and averages 5 so 40 windows give
    // the same verdict as a vad that ran on every window
    static final int VAD_PRE_ROLL_FRAMES = 120;

    public enum ModelStatus { NOT_LOADED, LOADED, FILE_NOT_FOUND, LOAD_ERROR }

    public interface Callback {
        void onWakeDetected();

        // the mic stays dead or works again. see isMicLost
        default void onMicStateChanged() {}
    }

    private final Context context;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<AudioRecord> activeRecorder = new AtomicReference<>();
    // bumped on every start so a stale loop cannot clobber the next session
    private final AtomicLong sessionId = new AtomicLong();
    private volatile CountDownLatch shutdownLatch;
    // the loop still runs and retries but nothing is heard
    private volatile boolean micLost = false;

    private volatile ModelStatus modelStatus = ModelStatus.NOT_LOADED;
    private volatile float scoreThreshold = DEFAULT_CUTOFF;
    private volatile float baseThreshold = DEFAULT_CUTOFF;
    private volatile long cooldownMs = 5_000L;
    private volatile boolean scoreBroadcastEnabled = false;
    private volatile boolean lowPowerMode = false;
    // raw pcm before a wake for whoever wants the wake phrase. null keeps none
    private volatile PcmRing preRoll;

    // kept over a restart since every voice session ends in one. a new front end has to learn the
    // noise of the room again and lets twice as many wrong wakes through in the first seconds
    private FeatureFrontend frontend;

    // wake model state
    private StreamingModel wakeModel;
    private WakeRule rule;
    private int baseWindow = DEFAULT_WAKE_WINDOW;
    private int sensitivity = 50;
    private int positiveOutputIdx = 0;
    private int wakeIgnoreWindows = -MIN_SLICES_BEFORE_DETECTION;
    private float lastRawScore = 0f;
    // the model gets every n th feature frame
    private int stepFrames = 1;
    private int framesToSkip = 0;

    // optional second look at a candidate. null for wake words it was not trained on
    private WakeVerifier verifier;
    // low power pauses the models while the room is quiet
    private final QuietGate quietGate = new QuietGate();
    private boolean chunkActive = true;
    // a sound that is no louder than the room usually is needs a clearer match
    private final RoomLevel roomLevel = new RoomLevel();
    // monotonic so a clock sync can not stretch the cooldown. negative before the first wake
    // kept over a restart since every wake stops the loop for the voice session
    private long lastTriggerAt = -1L;
    // set during a chunk so the callback runs after the lock is released
    private boolean wakePending = false;

    // optional vad model that gates wake detections on voice activity
    private StreamingModel vadModel;
    private StreamingModel.ScoreWindow vadScoreWindow;
    private int vadPositiveOutputIdx = 0;
    private float vadThreshold = DEFAULT_CUTOFF;
    private boolean vadDetected = false;

    private int debugInferCount = 0;
    private float debugMaxScore = 0f;
    private long lastScoreBroadcastMs = 0;
    private float lastBroadcastScore = -1f;
    private float lastBroadcastThreshold = -1f;

    public WakeWordDetector(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
    }

    public synchronized ModelStatus loadModel(String modelName) {
        closeModel();

        if (modelName == null || modelName.trim().isEmpty()) {
            modelStatus = ModelStatus.NOT_LOADED;
            return modelStatus;
        }
        String name = modelName.trim();

        File dir = StreamingModel.modelDir(context);
        File file = new File(dir, name + ".tflite");
        if (!file.exists()) {
            Log.w(TAG, "model file not found: " + file.getAbsolutePath());
            modelStatus = ModelStatus.FILE_NOT_FOUND;
            return modelStatus;
        }

        try {
            wakeModel = StreamingModel.load(file, true);
            StreamingModel.Config cfg = StreamingModel.Config.read(
                    new File(dir, name + ".json"), wakeModel.outputCols, DEFAULT_WAKE_WINDOW, DEFAULT_CUTOFF);
            baseThreshold = cfg.cutoff;
            baseWindow = cfg.windowSize;
            positiveOutputIdx = cfg.positiveIdx;
            applySensitivity();

            Log.i(TAG, "loaded " + modelName + " " + wakeModel.describe()
                    + " window=" + cfg.windowSize
                    + " cutoff=" + baseThreshold
                    + " posIdx=" + positiveOutputIdx);
            modelStatus = ModelStatus.LOADED;

            loadVadModel(dir);
            stepFrames = cfg.stepFrames;
            loadVerifier(cfg.wakeWord.isEmpty() ? VoiceEngine.phraseOf(name) : cfg.wakeWord);
        } catch (Exception e) {
            Log.e(TAG, "failed to load " + modelName, e);
            closeModel();
            modelStatus = ModelStatus.LOAD_ERROR;
        }
        return modelStatus;
    }

    // detection works without it so a failure only costs the second look
    private void loadVerifier(String wakeWord) {
        try {
            verifier = WakeVerifier.load(context, wakeWord, StreamingModel.PRE_ROLL_FRAMES * stepFrames);
            Log.i(TAG, "verifier " + (verifier != null ? "used" : "not trained") + " for " + wakeWord + " step=" + stepFrames);
        } catch (Exception e) {
            Log.e(TAG, "failed to load the wake verifier", e);
        }
    }

    private void loadVadModel(File dir) {
        closeVadModel();
        File file = new File(dir, VAD_MODEL_NAME + ".tflite");
        if (!file.exists()) {
            Log.w(TAG, "VAD model not present, wake detection will not be gated on voice activity");
            return;
        }
        try {
            vadModel = StreamingModel.load(file, false, VAD_PRE_ROLL_FRAMES);
            StreamingModel.Config cfg = StreamingModel.Config.read(
                    new File(dir, VAD_MODEL_NAME + ".json"), vadModel.outputCols, DEFAULT_VAD_WINDOW, DEFAULT_CUTOFF);
            vadThreshold = cfg.cutoff;
            vadPositiveOutputIdx = cfg.positiveIdx;
            vadScoreWindow = new StreamingModel.ScoreWindow(cfg.windowSize);

            Log.i(TAG, "VAD loaded " + vadModel.describe()
                    + " window=" + cfg.windowSize
                    + " cutoff=" + vadThreshold
                    + " posIdx=" + vadPositiveOutputIdx);
        } catch (Exception e) {
            Log.e(TAG, "failed to load VAD model", e);
            closeVadModel();
        }
    }

    // callers hold the lock
    private void closeModel() {
        if (wakeModel != null) {
            wakeModel.close();
            wakeModel = null;
        }
        rule = null;
        baseThreshold = DEFAULT_CUTOFF;
        positiveOutputIdx = 0;
        wakeIgnoreWindows = -MIN_SLICES_BEFORE_DETECTION;
        lastRawScore = 0f;
        stepFrames = 1;
        if (verifier != null) {
            verifier.close();
            verifier = null;
        }
        closeVadModel();
        modelStatus = ModelStatus.NOT_LOADED;
    }

    private void closeVadModel() {
        if (vadModel != null) {
            vadModel.close();
            vadModel = null;
        }
        vadScoreWindow = null;
        vadThreshold = DEFAULT_CUTOFF;
        vadPositiveOutputIdx = 0;
        vadDetected = false;
    }

    public ModelStatus getModelStatus() { return modelStatus; }

    public String getModelDirectory() { return StreamingModel.modelDir(context).getAbsolutePath(); }

    // maps the 0..100 slider around the published cutoff where 50 is the cutoff
    // itself and 100 or 0 move it 0.4 towards more or less sensitive
    public synchronized void setSensitivity(int value) {
        if (value == sensitivity) return;
        sensitivity = value;
        if (rule != null) applySensitivity();
    }

    // callers hold the lock
    private void applySensitivity() {
        rule = new WakeRule(baseThreshold, baseWindow, sensitivity);
        scoreThreshold = rule.cutoff;
    }

    public void setCooldown(int seconds) {
        cooldownMs = seconds * 1000L;
    }

    public void setScoreBroadcastEnabled(boolean enabled) {
        scoreBroadcastEnabled = enabled;
    }

    // pauses inference while the room is quiet and replays the buffered frames on the next sound
    public void setLowPowerMode(boolean low) {
        lowPowerMode = low;
    }

    // keeps the last 2 s of the mic for whoever wants the wake phrase itself
    public void setPreRoll(boolean keep) {
        if (!keep) preRoll = null;
        else if (preRoll == null) preRoll = new PcmRing(PRE_ROLL_BYTES);
    }

    // only valid inside onWakeDetected which runs on the listen thread
    public byte[] takePreRoll() {
        PcmRing ring = preRoll;
        if (ring == null) return null;
        return ring.snapshot();
    }

    public void start() {
        if (modelStatus != ModelStatus.LOADED) {
            Log.w(TAG, "can't start: model not loaded (" + modelStatus + ")");
            return;
        }
        if (running.getAndSet(true)) return;
        // the loop gets its own token and latch so a queued stale loop can
        // never adopt the state of a newer session
        final long session = sessionId.incrementAndGet();
        final CountDownLatch latch = new CountDownLatch(1);
        shutdownLatch = latch;
        try {
            executor.execute(() -> listenLoop(session, latch));
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "can't start: detector already destroyed");
            running.set(false);
            latch.countDown();
            return;
        }
        Log.i(TAG, "detector started");
    }

    // blocks until the mic is released or the shutdown timeout elapses
    public boolean stopAndWait() {
        if (!running.getAndSet(false)) {
            // a loop stopped via stop() may still be unwinding so wait for it
            return awaitShutdown();
        }
        Log.i(TAG, "detector stopping (waiting for mic release)");
        stopActiveRecorder();
        return awaitShutdown();
    }

    // non blocking variant where the loop unwinds on the executor thread
    public void stop() {
        if (!running.getAndSet(false)) return;
        Log.i(TAG, "detector stopping (non blocking)");
        stopActiveRecorder();
    }

    public boolean isRunning() { return running.get(); }

    // true while the mic failed several times in a row. always false once stopped
    public boolean isMicLost() { return micLost; }

    private void setMicLost(boolean lost) {
        if (micLost == lost) return;
        micLost = lost;
        callback.onMicStateChanged();
    }

    public void onDestroy() {
        stopAndWait();
        synchronized (this) {
            closeModel();
            if (frontend != null) {
                frontend.close();
                frontend = null;
            }
        }
        executor.shutdownNow();
    }

    // stopping the recorder is what unblocks a pending read on the loop
    private void stopActiveRecorder() {
        AudioRecord r = activeRecorder.get();
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) {}
        }
    }

    private boolean awaitShutdown() {
        CountDownLatch latch = shutdownLatch;
        if (latch == null) return true;
        try {
            boolean ok = latch.await(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!ok) {
                Log.w(TAG, "shutdown timeout, force releasing");
                forceReleaseRecorder();
            }
            return ok;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void forceReleaseRecorder() {
        AudioRecord r = activeRecorder.getAndSet(null);
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) {}
            try { r.release(); } catch (Exception ignored) {}
            Log.d(TAG, "force-released recorder");
        }
    }

    private boolean isCurrentSession(long session) {
        return running.get() && session == sessionId.get();
    }

    private void listenLoop(long session, CountDownLatch latch) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not raise the thread priority", e);
        }
        try {
            MicHealth mic = new MicHealth();
            long retryMs = 0L;
            // the mic can go away at any time when the audio server restarts or another app
            // takes it so it is opened again until the session is stopped
            while (isCurrentSession(session)) {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.e(TAG, "RECORD_AUDIO permission not granted");
                    return;
                }
                long openedAt = SystemClock.elapsedRealtime();
                if (!recordUntilError(session, mic)) return;
                if (!isCurrentSession(session)) return;
                if (mic.onFailure()) setMicLost(true);
                retryMs = nextRetryMs(retryMs, SystemClock.elapsedRealtime() - openedAt);
                Log.w(TAG, "microphone lost, trying again in " + retryMs + " ms");
                if (!pauseBeforeRetry(session, retryMs)) return;
            }
        } catch (Exception e) {
            Log.e(TAG, "listen loop error", e);
        } finally {
            // only clear the flag if no newer session took over
            if (session == sessionId.get()) running.compareAndSet(true, false);
            latch.countDown();
            setMicLost(false);
        }
    }

    // doubles up to the maximum and starts over once the mic worked for a while
    static long nextRetryMs(long lastRetryMs, long recordedMs) {
        if (lastRetryMs <= 0L || recordedMs >= RETRY_RESET_MS) return RETRY_MIN_MS;
        return Math.min(lastRetryMs * 2, RETRY_MAX_MS);
    }

    // short naps so a stop is noticed well within the shutdown timeout
    private boolean pauseBeforeRetry(long session, long ms) {
        long until = SystemClock.elapsedRealtime() + ms;
        while (SystemClock.elapsedRealtime() < until) {
            if (!isCurrentSession(session)) return false;
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isCurrentSession(session);
    }

    // runs the models on the mic until the session ends or the mic fails
    // false when the model itself is unusable and another try makes no sense
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private boolean recordUntilError(long session, MicHealth mic) {
        AudioRecord recorder = null;
        try {
            recorder = Mic.open(CHUNK_BYTES);
            if (recorder == null) {
                Log.e(TAG, "AudioRecord init failed");
                return true;
            }

            activeRecorder.set(recorder);
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "AudioRecord did not start");
                return true;
            }
            if (!prepareSession()) return false;
            PcmRing stale = preRoll;
            if (stale != null) stale.clear();

            byte[] buf = new byte[CHUNK_BYTES];
            while (isCurrentSession(session)) {
                int read = recorder.read(buf, 0, CHUNK_BYTES);
                // a blocking read only comes back empty once the recorder stopped
                if (read <= 0) {
                    if (isCurrentSession(session)) Log.e(TAG, "read error: " + read);
                    break;
                }
                if (mic.onChunk()) setMicLost(false);
                PcmRing ring = preRoll;
                if (ring != null) ring.write(buf, read);

                boolean wake;
                synchronized (this) {
                    // recheck under the lock since a destroy may have closed the model
                    if (!isCurrentSession(session)) break;
                    wakePending = false;
                    float rms = calculateRms(buf, read);
                    roomLevel.update(rms);
                    chunkActive = !lowPowerMode || quietGate.update(rms);
                    frontend.feed(buf, read, this::processFrame);
                    wake = wakePending;
                }
                if (wake) callback.onWakeDetected();
            }
            return true;
        } catch (IllegalStateException e) {
            // also thrown by a missing native frontend which never gets better
            Log.e(TAG, "recording failed", e);
            return NativeMelExtractor.isAvailable();
        } finally {
            activeRecorder.compareAndSet(recorder, null);
            if (recorder != null) {
                try { recorder.stop(); } catch (Exception ignored) {}
                try { recorder.release(); } catch (Exception ignored) {}
            }
        }
    }

    // resets all stream state and hands out fresh interpreters for a new session
    private synchronized boolean prepareSession() {
        if (wakeModel == null) {
            Log.w(TAG, "model closed before the session started");
            return false;
        }
        try {
            wakeModel.ensureFreshInterpreter();
        } catch (Exception e) {
            Log.e(TAG, "failed to rebuild interpreter on start", e);
            return false;
        }
        if (vadModel != null) {
            try {
                vadModel.ensureFreshInterpreter();
            } catch (Exception e) {
                Log.e(TAG, "failed to rebuild VAD interpreter on start", e);
                closeVadModel();
            }
        }

        if (frontend == null) frontend = new NativeFeatureFrontend();
        framesToSkip = 0;
        if (verifier != null) verifier.reset();
        wakeModel.resetStream();
        rule.reset();
        if (vadModel != null) {
            vadModel.resetStream();
            vadScoreWindow.reset();
        }
        vadDetected = false;
        quietGate.reset();
        roomLevel.restart();
        chunkActive = true;
        debugMaxScore = 0f;
        debugInferCount = 0;
        wakeIgnoreWindows = -MIN_SLICES_BEFORE_DETECTION;
        lastRawScore = 0f;
        return true;
    }

    // runs on the loop thread with the lock held
    private void processFrame(byte[] melFrame) {
        if (wakeModel == null || !wakeModel.hasInterpreter()) return;

        processVadFrame(melFrame);
        if (verifier != null) verifier.push(melFrame);

        if (lastRawScore < scoreThreshold) {
            wakeIgnoreWindows = Math.min(wakeIgnoreWindows + 1, 0);
        }

        if (framesToSkip > 0) {
            framesToSkip--;
            return;
        }
        framesToSkip = stepFrames - 1;

        if (!wakeModel.pushFrame(melFrame)) return;

        // a quiet chunk leaves its windows in the model ring. the next sound runs them
        // oldest first so the start of a wake word is never lost
        if (!chunkActive) return;

        while (true) {
            try {
                if (!wakeModel.runNext()) return;
            } catch (Exception e) {
                Log.e(TAG, "inference error", e);
                return;
            }
            if (onWakeScore(wakeModel.readScore(positiveOutputIdx))) return;
        }
    }

    // true once the score triggered a wake
    private boolean onWakeScore(float rawScore) {
        lastRawScore = rawScore;
        float avgScore = rule.add(rawScore);

        if (BuildConfig.DEBUG) logScore(avgScore, rawScore);
        maybeBroadcastScore(avgScore);

        if (!rule.accept(avgScore) || wakeIgnoreWindows < 0) return false;
        if (vadModel != null && vadModel.hasInterpreter() && !catchUpVad()) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "wake candidate blocked by VAD (score=" + String.format("%.3f", avgScore) + ")");
            }
            return false;
        }

        long now = SystemClock.elapsedRealtime();
        if (lastTriggerAt >= 0L && now - lastTriggerAt < cooldownMs) return false;
        boolean strict = !roomLevel.standsOut();
        if (verifier != null ? !verified(avgScore, strict) : strict && !rule.acceptStrict(avgScore)) {
            return false;
        }
        lastTriggerAt = now;
        Log.i(TAG, "wake word detected (score=" + String.format("%.3f", avgScore) + ")");

        resetProbabilities();
        wakePending = true;
        return true;
    }

    // the window that fired can lie behind the newest frame while put off windows are replayed
    private boolean verified(float avgScore, boolean strict) {
        float score;
        try {
            score = verifier.score(wakeModel.pendingWindows() * wakeModel.nFrames * stepFrames);
        } catch (RuntimeException e) {
            Log.e(TAG, "wake verifier error", e);
            return true;
        }
        if (score >= (strict ? WakeVerifier.STRICT_CUTOFF : WakeVerifier.CUTOFF)) return true;
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "wake candidate blocked by the verifier (score=" + String.format("%.3f", avgScore)
                    + " verifier=" + String.format("%.2f", score) + " strict=" + strict + ")");
        }
        return false;
    }

    private void logScore(float avgScore, float rawScore) {
        debugInferCount++;
        if (avgScore > debugMaxScore) debugMaxScore = avgScore;
        boolean firstFew = debugInferCount <= 5;
        boolean periodic = debugInferCount % 100 == 0;
        boolean notable = avgScore > 0.05f;
        if (!firstFew && !periodic && !notable) return;

        float melMin = Float.MAX_VALUE;
        float melMax = -Float.MAX_VALUE;
        for (byte bin : wakeModel.latestFrame()) {
            float v = FeatureFrontend.mel(bin);
            if (v < melMin) melMin = v;
            if (v > melMax) melMax = v;
        }
        String msg = (notable ? "!!! " : "    ")
                + "avg=" + String.format("%.4f", avgScore)
                + " raw=" + String.format("%.4f", rawScore)
                + " rawByte=" + wakeModel.lastRawByte()
                + " thr=" + String.format("%.2f", scoreThreshold)
                + " maxEver=" + String.format("%.4f", debugMaxScore)
                + " mel=[" + String.format("%.1f", melMin) + ".." + String.format("%.1f", melMax) + "]";
        if (firstFew) Log.i(TAG, "infer#" + debugInferCount + " " + msg);
        else Log.d(TAG, msg);
    }

    private void maybeBroadcastScore(float avgScore) {
        if (!scoreBroadcastEnabled) return;
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastScoreBroadcastMs < SCORE_BROADCAST_INTERVAL_MS) return;
        final float score = avgScore;
        final float threshold = scoreThreshold;
        // a quiet room repeats the same score so the main thread gets nothing new to draw
        if (Math.abs(score - lastBroadcastScore) < 0.005f && threshold == lastBroadcastThreshold) return;
        lastScoreBroadcastMs = nowMs;
        lastBroadcastScore = score;
        lastBroadcastThreshold = threshold;
        mainHandler.post(() -> LocalBroadcastManager.getInstance(context).sendBroadcast(
                new Intent(Constants.INTENT_VOICE_SCORE)
                        .putExtra(Constants.INTENT_VOICE_SCORE_KEY, score)
                        .putExtra(Constants.INTENT_VOICE_THRESHOLD_KEY, threshold)));
    }

    private void resetProbabilities() {
        rule.reset();
        wakeIgnoreWindows = -MIN_SLICES_BEFORE_DETECTION;
        lastRawScore = 0f;
    }

    // only buffers the frame since the vad runs on demand in catchUpVad
    private void processVadFrame(byte[] melFrame) {
        if (vadModel == null || !vadModel.hasInterpreter()) return;
        vadModel.pushFrame(melFrame);
    }

    // runs every window the vad buffered and returns whether it hears a voice
    private boolean catchUpVad() {
        try {
            while (vadModel.runNext()) {
                vadDetected = vadScoreWindow.add(vadModel.readScore(vadPositiveOutputIdx)) >= vadThreshold;
            }
        } catch (Exception e) {
            Log.e(TAG, "VAD inference error", e);
        }
        return vadDetected;
    }

    // the dc offset is taken out since a biased mic would lift the noise floor
    // until speech no longer stands out
    public static float calculateRms(byte[] buf, int length) {
        int samples = length / 2;
        if (samples == 0) return 0f;
        long sum = 0;
        long squares = 0;
        for (int i = 0; i < length - 1; i += 2) {
            short s = (short) (((buf[i + 1] & 0xFF) << 8) | (buf[i] & 0xFF));
            sum += s;
            squares += (long) s * s;
        }
        double mean = (double) sum / samples;
        return (float) (Math.sqrt(Math.max(0.0, (double) squares / samples - mean * mean)) / 32768.0);
    }
}
