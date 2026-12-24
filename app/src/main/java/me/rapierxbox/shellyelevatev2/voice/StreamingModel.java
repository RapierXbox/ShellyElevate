package me.rapierxbox.shellyelevatev2.voice;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;
import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;

// one streaming microwakeword style tflite model fed a feature row at a time
// shared by the wake word detector and both vad paths
// input shape [1 n 40] or [1 n 40 1] as f32 or i8 and output [1 k] as f32 or i8
// not thread safe so callers serialize access
final class StreamingModel {
    private static final String TAG = "StreamingModel";
    private static final String MODEL_DIR = "wakewords";
    private static final int N_MELS = NativeMelExtractor.N_MELS;

    private final File file;
    private Interpreter interpreter;
    // set once a session ran the interpreter so its variable state is dirty
    private boolean interpreterUsed;

    final int nFrames;
    final int outputCols;
    private final boolean hasChannelDim;
    private final boolean inputIs8bit;
    private final boolean inputIsUnsigned;
    private final float inputScale;
    private final int inputZeroPoint;
    private final boolean outputIs8bit;
    private final boolean outputIsUnsigned;
    private final float outputScale;
    private final int outputZeroPoint;
    private final String description;

    // only the byte buffers or the float arrays are allocated depending on dtype
    private final ByteBuffer inputBytes;
    // model input byte for every feature byte
    private final byte[] inputLut;
    // mww models take the frontend bytes unchanged so rows are copied as they are
    private final boolean inputLutIsIdentity;
    // a window is built here and copied into the input in one put
    private final byte[] inputWindow;
    private final ByteBuffer outputBytes;
    private final float[][][] input3d;
    private final float[][][][] input4d;
    private final float[][] outputFloats;

    // about 300 ms of frames so windows whose inference was put off can run later
    // low power keeps them while the room is quiet and replays them on the next sound
    static final int PRE_ROLL_FRAMES = 30;
    private final int ringWindows;
    private final byte[][] frameRing;
    // long so ring index math never overflows on long uptimes
    private long frameRingPos;
    private long framesCollected;
    private int newFramesSinceInfer;
    // full windows that were not run yet
    private int pendingWindows;
    private int lastRawByte = -1;

    static File modelDir(Context context) {
        return new File(context.getFilesDir(), MODEL_DIR);
    }

    // builds the model or throws with the interpreter already closed
    static StreamingModel load(File file, boolean fallbackMissingInputQuant) throws IOException {
        return load(file, fallbackMissingInputQuant, PRE_ROLL_FRAMES);
    }

    // pre roll is how many frames the ring keeps for windows that were put off
    static StreamingModel load(File file, boolean fallbackMissingInputQuant, int preRollFrames) throws IOException {
        Interpreter interp = buildInterpreter(file);
        try {
            return new StreamingModel(file, interp, fallbackMissingInputQuant, preRollFrames);
        } catch (RuntimeException e) {
            interp.close();
            throw e;
        }
    }

    private StreamingModel(File file, Interpreter interp, boolean fallbackMissingInputQuant, int preRollFrames) {
        this.file = file;
        this.interpreter = interp;

        if (interp.getInputTensorCount() != 1 || interp.getOutputTensorCount() != 1)
            throw new IllegalArgumentException("expected one input and one output tensor");
        Tensor in = interp.getInputTensor(0);
        Tensor out = interp.getOutputTensor(0);

        int[] shape = in.shape();
        DataType inType = in.dataType();
        DataType outType = out.dataType();
        // a model that does not match the buffers below is refused here and never run
        String problem = checkTensors(shape, inType, out.shape(), outType);
        if (problem != null) throw new IllegalArgumentException(file.getName() + ": " + problem);
        nFrames = shape[1];
        hasChannelDim = shape.length == 4;
        inputIs8bit = is8bit(inType);
        outputIs8bit = is8bit(outType);
        inputIsUnsigned = inType == DataType.UINT8;
        outputIsUnsigned = outType == DataType.UINT8;

        float inScale = inputIs8bit ? in.quantizationParams().getScale() : 1f;
        int inZeroPoint = inputIs8bit ? in.quantizationParams().getZeroPoint() : 0;
        // some models ship without input quant params so val / scale would be inf
        // and every bin rounds to 127 so use the mww v2 mapping instead
        if (fallbackMissingInputQuant && inputIs8bit && inScale == 0f) {
            inScale = NativeMelExtractor.OUT_MAX / 255f;
            inZeroPoint = -128;
            Log.w(TAG, "input quant params missing for " + file.getName() + ", using fallback");
        }
        inputScale = inScale;
        inputZeroPoint = inZeroPoint;
        outputScale = outputIs8bit ? out.quantizationParams().getScale() : 1f;
        outputZeroPoint = outputIs8bit ? out.quantizationParams().getZeroPoint() : 0;

        int[] outShape = out.shape();
        outputCols = outShape[outShape.length - 1];

        if (inputIs8bit) {
            inputBytes = ByteBuffer.allocateDirect(nFrames * N_MELS).order(ByteOrder.nativeOrder());
            inputLut = inputLut(inputZeroPoint, inputIsUnsigned);
            inputLutIsIdentity = isIdentity(inputLut);
            inputWindow = new byte[nFrames * N_MELS];
            input3d = null;
            input4d = null;
        } else {
            inputBytes = null;
            inputLut = null;
            inputLutIsIdentity = false;
            inputWindow = null;
            input3d = hasChannelDim ? null : new float[1][nFrames][N_MELS];
            input4d = hasChannelDim ? new float[1][nFrames][N_MELS][1] : null;
        }
        if (outputIs8bit) {
            outputBytes = ByteBuffer.allocateDirect(outputCols).order(ByteOrder.nativeOrder());
            outputFloats = null;
        } else {
            outputBytes = null;
            outputFloats = new float[1][outputCols];
        }
        ringWindows = ringWindows(nFrames, preRollFrames);
        frameRing = new byte[nFrames * ringWindows][N_MELS];

        description = "input=" + Arrays.toString(shape)
                + " inType=" + inType + " outType=" + outType
                + " inScale=" + inputScale + " inZP=" + inputZeroPoint
                + " outScale=" + outputScale + " outZP=" + outputZeroPoint;
    }

    // why the tensors do not fit the mel frames this class feeds or null when they do
    // input [1 n 40] or [1 n 40 1] and output [1 k] as f32 int8 or uint8
    static String checkTensors(int[] in, DataType inType, int[] out, DataType outType) {
        if (in == null || (in.length != 3 && in.length != 4)) return "unsupported input rank";
        if (in[0] != 1) return "input batch must be 1";
        if (in[1] <= 0) return "invalid frame count " + in[1];
        if (in[2] != N_MELS) return "input needs " + N_MELS + " mel bins but has " + in[2];
        if (in.length == 4 && in[3] != 1) return "input channel dim must be 1";
        if (!isSupported(inType)) return "unsupported input type " + inType;
        if (out == null || out.length == 0) return "output has no shape";
        if (out[out.length - 1] <= 0) return "output has no classes";
        int elements = 1;
        for (int d : out) elements *= d;
        if (elements != out[out.length - 1]) return "output must be a single row";
        if (!isSupported(outType)) return "unsupported output type " + outType;
        return null;
    }

    private static boolean isSupported(DataType type) {
        return type == DataType.FLOAT32 || is8bit(type);
    }

    private static boolean is8bit(DataType type) {
        return type == DataType.INT8 || type == DataType.UINT8;
    }

    boolean hasInterpreter() { return interpreter != null; }

    String describe() { return description; }

    // resetting variable tensors is unreliable for converted v2 streaming graphs
    // so some models carry lstm state across sessions and drift upward on silence
    // until they false fire. a rebuild from the file guarantees fresh state while
    // an interpreter that never ran is reused as is
    void ensureFreshInterpreter() throws IOException {
        if (interpreter == null || interpreterUsed) {
            if (interpreter != null) {
                interpreter.close();
                interpreter = null;
            }
            interpreter = buildInterpreter(file);
        }
        interpreterUsed = true;
    }

    void resetStream() {
        frameRingPos = 0;
        framesCollected = 0;
        newFramesSinceInfer = 0;
        pendingWindows = 0;
    }

    // copies the frame since the frontend reuses its buffer and returns true once
    // a full fresh window is ready. esphome fills a whole stride before invoking
    // and overlapping windows would corrupt the lstm state for any n above one
    // a caller may put runs off and the next run catches up on the newest windows
    boolean pushFrame(byte[] row) {
        System.arraycopy(row, 0, frameRing[(int) (frameRingPos % frameRing.length)], 0, N_MELS);
        frameRingPos++;
        framesCollected++;
        newFramesSinceInfer++;
        if (framesCollected < nFrames || newFramesSinceInfer < nFrames) return false;
        newFramesSinceInfer = 0;
        pendingWindows = Math.min(pendingWindows + 1, ringWindows);
        return true;
    }

    byte[] latestFrame() {
        return frameRing[(int) ((frameRingPos - 1 + frameRing.length) % frameRing.length)];
    }

    static int ringWindows(int nFrames) {
        return ringWindows(nFrames, PRE_ROLL_FRAMES);
    }

    static int ringWindows(int nFrames, int preRollFrames) {
        return Math.max(2, (preRollFrames + nFrames - 1) / nFrames);
    }

    // runs every pending window oldest first so the streaming state sees each frame
    // the output then belongs to the newest window
    void run() {
        while (runNext()) {}
    }

    // runs the oldest pending window. false once none is left
    boolean runNext() {
        if (pendingWindows <= 0) return false;
        pendingWindows--;
        runWindow(frameRingPos - (long) pendingWindows * nFrames - nFrames);
        return true;
    }

    // windows that were put off and the window that just filled
    int pendingWindows() {
        return pendingWindows;
    }

    private void runWindow(long start) {
        // covers a model swapped in while a session is already running
        interpreterUsed = true;
        int base = (int) (start % frameRing.length);
        Object out = outputIs8bit ? rewound(outputBytes) : outputFloats;
        if (inputIs8bit) {
            int i = 0;
            for (int t = 0; t < nFrames; t++) {
                byte[] row = frameRing[(base + t) % frameRing.length];
                if (inputLutIsIdentity) {
                    System.arraycopy(row, 0, inputWindow, i, N_MELS);
                    i += N_MELS;
                } else {
                    for (int f = 0; f < N_MELS; f++) inputWindow[i++] = inputLut[row[f] + 128];
                }
            }
            inputBytes.rewind();
            inputBytes.put(inputWindow);
            inputBytes.rewind();
            interpreter.run(inputBytes, out);
        } else if (hasChannelDim) {
            for (int t = 0; t < nFrames; t++) {
                byte[] row = frameRing[(base + t) % frameRing.length];
                for (int f = 0; f < N_MELS; f++) input4d[0][t][f][0] = FeatureFrontend.mel(row[f]);
            }
            interpreter.run(input4d, out);
        } else {
            for (int t = 0; t < nFrames; t++) {
                byte[] row = frameRing[(base + t) % frameRing.length];
                for (int f = 0; f < N_MELS; f++) input3d[0][t][f] = FeatureFrontend.mel(row[f]);
            }
            interpreter.run(input3d, out);
        }
    }

    // score of the given output class from the last run clamped to zero
    float readScore(int positiveIdx) {
        float raw;
        if (outputIs8bit) {
            byte b = outputBytes.get(Math.min(positiveIdx, outputCols - 1));
            float scale = outputScale;
            int zeroPoint = outputZeroPoint;
            int rawByte;
            if (scale == 0f) {
                // no quant params so treat the byte as an unsigned probability
                scale = 1f / 255f;
                rawByte = b & 0xFF;
                zeroPoint = 0;
            } else {
                rawByte = outputIsUnsigned ? (b & 0xFF) : (int) b;
            }
            lastRawByte = rawByte;
            raw = (rawByte - zeroPoint) * scale;
        } else {
            lastRawByte = -1;
            raw = outputFloats[0][Math.min(positiveIdx, outputFloats[0].length - 1)];
        }
        return Math.max(0f, raw);
    }

    // quantized output byte behind the last score or -1 for float models
    int lastRawByte() { return lastRawByte; }

    void close() {
        if (interpreter != null) {
            try { interpreter.close(); } catch (Exception ignored) {}
            interpreter = null;
        }
    }

    private static ByteBuffer rewound(ByteBuffer b) {
        b.rewind();
        return b;
    }

    // maps the [0 out_max] mel float onto the full int8 range using only the zero
    // point and ignores the declared input scale. training pipelines disagree on it
    //   okay_nabu      uses float [0 26]   features (scale ~= 0.102)
    //   tatertotterson uses uint16 [0 666] features (scale ~= 2.61)
    // both are the same signal up to a 25.6x linear rescale so this yields
    // identical quantized values whichever scale the model expects
    static byte quantizeMel(float val, int zeroPoint, boolean unsigned) {
        float range = unsigned ? 255f : (127f - zeroPoint);
        int q = Math.round(val * range / NativeMelExtractor.OUT_MAX) + zeroPoint;
        return unsigned ? (byte) Math.max(0, Math.min(255, q))
                        : (byte) Math.max(-128, Math.min(127, q));
    }

    // quantizeMel for every feature byte so a window costs one lookup per bin
    static byte[] inputLut(int zeroPoint, boolean unsigned) {
        byte[] lut = new byte[256];
        for (int b = -128; b < 128; b++) lut[b + 128] = quantizeMel(FeatureFrontend.mel((byte) b), zeroPoint, unsigned);
        return lut;
    }

    static boolean isIdentity(byte[] lut) {
        for (int b = -128; b < 128; b++) if (lut[b + 128] != b) return false;
        return true;
    }

    static Interpreter buildInterpreter(File file) throws IOException {
        return buildInterpreter(mapFile(file));
    }

    static Interpreter buildInterpreter(ByteBuffer model) {
        Interpreter.Options opts = new Interpreter.Options().setNumThreads(1);
        // plain cpu kernels only (#105)
        // xnnpack aarch32 qs8 gemm segfaults on the 32 bit wall displays
        // (x2 pegasus and gen1 stargate) as soon as a model runs on live audio
        // nnapi leaked a thread per inference on these socs and litert 2 no longer has it
        opts.setUseXNNPACK(false);
        return new Interpreter(model, opts);
    }

    private static MappedByteBuffer mapFile(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file); FileChannel ch = fis.getChannel()) {
            return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
        }
    }

    // sliding mean over the last n scores as in the mww reference implementation
    static final class ScoreWindow {
        private final float[] window;
        private int pos;
        private float sum;

        ScoreWindow(int size) {
            window = new float[Math.max(1, size)];
        }

        float add(float score) {
            sum -= window[pos];
            window[pos] = score;
            sum += score;
            pos = (pos + 1) % window.length;
            return sum / window.length;
        }

        void reset() {
            Arrays.fill(window, 0f);
            pos = 0;
            sum = 0f;
        }
    }

    // tuning from the companion json with mww v2 defaults for missing keys
    static final class Config {
        int windowSize;
        float cutoff;
        boolean cutoffFromJson;
        int positiveIdx;
        // feature frames of 10 ms the model wants to move on by
        int stepFrames = 1;
        // empty when the json has none
        String wakeWord = "";

        private Config(int defaultWindow, float defaultCutoff) {
            windowSize = defaultWindow;
            cutoff = defaultCutoff;
        }

        // the first generation of esphome models was trained on a feature row every 20 ms
        // and says so only by its version. at 10 ms they miss words and fire twice as often
        static int stepFrames(int version, int stepMs) {
            if (stepMs <= 0) stepMs = version <= 1 ? 20 : 10;
            return Math.max(1, Math.round(stepMs / 10f));
        }

        // a parse error keeps whatever was read before it
        static Config read(File jsonFile, int outCols, int defaultWindow, float defaultCutoff) {
            Config cfg = new Config(defaultWindow, defaultCutoff);
            if (!jsonFile.exists()) {
                Log.d(TAG, "no " + jsonFile.getName() + " found, using defaults");
                return cfg;
            }
            try {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new FileReader(jsonFile))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject json = new JSONObject(sb.toString());
                // tatertotterson models nest the config under micro while esphome ones are flat
                JSONObject micro = json.has("micro") ? json.getJSONObject("micro") : json;

                if (micro.has("sliding_window_size"))
                    cfg.windowSize = Math.max(1, micro.getInt("sliding_window_size"));
                else if (micro.has("sliding_window_average_size"))
                    cfg.windowSize = Math.max(1, micro.getInt("sliding_window_average_size"));

                if (micro.has("probability_cutoff")) {
                    cfg.cutoff = (float) micro.getDouble("probability_cutoff");
                    cfg.cutoffFromJson = true;
                }

                cfg.stepFrames = stepFrames(json.optInt("version", 2), micro.optInt("feature_step_size", 0));
                cfg.wakeWord = json.optString("wake_word", "");

                // tatertotterson models lack the mapping and effectively use index 0
                if (json.has("class_mapping") && json.has("positive_output_class")) {
                    String posClass = json.getString("positive_output_class");
                    JSONObject mapping = json.getJSONObject("class_mapping");
                    for (int idx = 0; idx < outCols; idx++) {
                        String key = String.valueOf(idx);
                        if (mapping.has(key) && posClass.equals(mapping.getString(key))) {
                            cfg.positiveIdx = idx;
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "could not parse " + jsonFile.getName() + ": " + e.getMessage());
            }
            return cfg;
        }
    }
}
