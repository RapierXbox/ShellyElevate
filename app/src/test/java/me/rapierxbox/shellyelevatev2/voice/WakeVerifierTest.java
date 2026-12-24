package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

public class WakeVerifierTest {
    private static final int MELS = NativeMelExtractor.N_MELS;

    private static byte[] frame(int value) {
        byte[] row = new byte[MELS];
        Arrays.fill(row, (byte) value);
        return row;
    }

    // first bin of every frame
    private static int[] read(WakeVerifier.History history, int length, int behind) {
        ByteBuffer out = ByteBuffer.allocate(length * MELS);
        history.copyTo(out, behind);
        assertEquals(0, out.remaining());
        int[] values = new int[length];
        for (int i = 0; i < length; i++) values[i] = out.get(i * MELS);
        return values;
    }

    @Test
    public void knowsTheTrainedWakeWords() {
        assertTrue(WakeVerifier.wordIndex("Alexa") >= 0);
        assertEquals(WakeVerifier.wordIndex("Hey Jarvis"), WakeVerifier.wordIndex("hey_jarvis"));
        assertEquals(WakeVerifier.wordIndex("Okay Nabu"), WakeVerifier.wordIndex("ok nabu"));
        assertEquals(WakeVerifier.wordIndex("Hey Jarvis"),
                WakeVerifier.wordIndex(VoiceEngine.phraseOf("hey_jarvis_models_v2")));
    }

    @Test
    public void leavesOtherWakeWordsAlone() {
        for (String word : new String[]{"", "jarvis", "hey nabu", "hello jarvis", "hey alexa", "Computer"}) {
            assertEquals(word, -1, WakeVerifier.wordIndex(word));
        }
    }

    @Test
    public void missingFramesAreSilence() {
        WakeVerifier.History history = new WakeVerifier.History(4, 2);
        history.push(frame(1));
        history.push(frame(2));
        assertArrayEquals(new int[]{-128, -128, 1, 2}, read(history, 4, 0));
        assertArrayEquals(new int[]{-128, -128, -128, 1}, read(history, 4, 1));
    }

    @Test
    public void readsBehindTheNewestFrame() {
        WakeVerifier.History history = new WakeVerifier.History(4, 2);
        for (int i = 1; i <= 20; i++) history.push(frame(i));
        assertArrayEquals(new int[]{17, 18, 19, 20}, read(history, 4, 0));
        assertArrayEquals(new int[]{15, 16, 17, 18}, read(history, 4, 2));
        // further back than the spare frames is as far as it goes
        assertArrayEquals(new int[]{15, 16, 17, 18}, read(history, 4, 9));
    }

    @Test
    public void resetForgets() {
        WakeVerifier.History history = new WakeVerifier.History(2, 1);
        for (int i = 1; i <= 5; i++) history.push(frame(i));
        history.reset();
        history.push(frame(7));
        assertArrayEquals(new int[]{-128, 7}, read(history, 2, 0));
    }
}
