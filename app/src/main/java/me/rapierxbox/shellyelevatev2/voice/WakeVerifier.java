package me.rapierxbox.shellyelevatev2.voice;

import android.content.Context;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;

// second look at a wake candidate by a small model that was trained on speech and tv sound which
// fooled the first model. it only runs once the first one fired so a quiet room pays nothing
// wake words it was not trained on are never checked
// not thread safe so callers serialize access
final class WakeVerifier {
    private static final String ASSET = "wake_verifier.tflite";
    private static final int N_MELS = NativeMelExtractor.N_MELS;
    // 1.6 s of 10 ms frames up to the window that fired
    static final int FRAMES = 160;
    // logit from which a candidate counts
    static final float CUTOFF = 0.5f;
    // for a sound that does not stand out from the room. see RoomLevel
    static final float STRICT_CUTOFF = 2.5f;
    // the outputs of the model in order
    private static final String[] WORDS = {"alexa", "hey jarvis", "okay nabu", "hey mycroft"};

    private final Interpreter interpreter;
    private final int word;
    private final float outputScale;
    private final int outputZeroPoint;
    private final ByteBuffer input = ByteBuffer.allocateDirect(FRAMES * N_MELS).order(ByteOrder.nativeOrder());
    private final ByteBuffer output = ByteBuffer.allocateDirect(WORDS.length).order(ByteOrder.nativeOrder());
    private final History history;

    // null for a wake word the model does not know
    // spare is how many frames a put off window can lie behind the newest one
    static WakeVerifier load(Context context, String wakeWord, int spare) throws IOException {
        int word = wordIndex(wakeWord);
        if (word < 0) return null;
        Interpreter interpreter = StreamingModel.buildInterpreter(readAsset(context));
        try {
            return new WakeVerifier(interpreter, word, spare);
        } catch (RuntimeException e) {
            interpreter.close();
            throw e;
        }
    }

    private WakeVerifier(Interpreter interpreter, int word, int spare) {
        this.interpreter = interpreter;
        this.word = word;
        Tensor in = interpreter.getInputTensor(0);
        Tensor out = interpreter.getOutputTensor(0);
        if (in.dataType() != DataType.INT8 || in.numBytes() != FRAMES * N_MELS
                || out.dataType() != DataType.INT8 || out.numBytes() != WORDS.length)
            throw new IllegalArgumentException(ASSET + " does not fit");
        outputScale = out.quantizationParams().getScale();
        outputZeroPoint = out.quantizationParams().getZeroPoint();
        history = new History(FRAMES, spare);
    }

    static int wordIndex(String wakeWord) {
        String name = wakeWord.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", " ").trim();
        if (name.startsWith("ok ")) name = "okay" + name.substring(2);
        return Arrays.asList(WORDS).indexOf(name);
    }

    void push(byte[] frame) { history.push(frame); }

    void reset() { history.reset(); }

    // logit of the wake word in the frames that end this many frames before the newest one
    float score(int framesBehind) {
        input.rewind();
        history.copyTo(input, framesBehind);
        input.rewind();
        output.rewind();
        interpreter.run(input, output);
        return (output.get(word) - outputZeroPoint) * outputScale;
    }

    void close() { interpreter.close(); }

    private static ByteBuffer readAsset(Context context) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = context.getAssets().open(ASSET)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bytes.write(buf, 0, n);
        }
        ByteBuffer model = ByteBuffer.allocateDirect(bytes.size()).order(ByteOrder.nativeOrder());
        model.put(bytes.toByteArray());
        model.rewind();
        return model;
    }

    // the last feature frames. missing ones are silence
    static final class History {
        private final int length;
        private final byte[][] ring;
        private long pushed;

        History(int length, int spare) {
            this.length = length;
            ring = new byte[length + spare][N_MELS];
            reset();
        }

        void push(byte[] frame) {
            System.arraycopy(frame, 0, ring[(int) (pushed % ring.length)], 0, N_MELS);
            pushed++;
        }

        void copyTo(ByteBuffer out, int framesBehind) {
            // plus the ring length keeps the index positive in the first frames
            long first = pushed + ring.length - length - Math.min(framesBehind, ring.length - length);
            for (int i = 0; i < length; i++) out.put(ring[(int) ((first + i) % ring.length)]);
        }

        void reset() {
            pushed = 0;
            for (byte[] row : ring) Arrays.fill(row, Byte.MIN_VALUE);
        }
    }
}
