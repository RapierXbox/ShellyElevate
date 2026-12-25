package me.rapierxbox.shellyelevatev2.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import me.rapierxbox.shellyelevatev2.Constants;
import me.rapierxbox.shellyelevatev2.settings.SettingsRegistry;

public class ThinkingSoundsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File zip(int clips, int size) throws IOException {
        File file = new File(tmp.getRoot(), "clips.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (int i = 0; i < clips; i++) {
                out.putNextEntry(new ZipEntry("../../evil" + i + ".mp3"));
                byte[] data = new byte[size];
                data[0] = (byte) i;
                out.write(data);
                out.closeEntry();
            }
        }
        return file;
    }

    @Test
    public void theDefaultIsBuiltIn() {
        assertNotNull(ThinkingSounds.builtIn(ThinkingSounds.DEFAULT));
        assertNull(ThinkingSounds.builtIn(ThinkingSounds.SOURCE_FILE));
        assertNull(ThinkingSounds.builtIn(ThinkingSounds.SOURCE_SPEECH));
        assertTrue(ThinkingSounds.labels().containsKey(ThinkingSounds.DEFAULT));
    }

    @Test
    public void aRemovedSoundBecomesTheDefault() {
        assertEquals(ThinkingSounds.DEFAULT, ThinkingSounds.replaceRemoved("arcade"));
        assertEquals("sonar", ThinkingSounds.replaceRemoved("sonar"));
        assertEquals(ThinkingSounds.DEFAULT, SettingsRegistry.coerce(
                SettingsRegistry.get(Constants.SP_VOICE_THINKING_SOUND_SOURCE), "quest"));
    }

    @Test
    public void aWakeSoundPlaysForAFewSecondsAtMost() {
        assertEquals(800, WakeSound.playTime(800));
        assertEquals(WakeSound.MAX_MS, WakeSound.playTime(60_000));
        assertEquals(WakeSound.MAX_MS, WakeSound.playTime(-1));
    }

    @Test
    public void unpacksEveryClipInsideTheFolder() throws IOException {
        File dir = new File(tmp.getRoot(), "out");
        List<File> clips = ThinkingSounds.unpack(zip(3, 10), dir);
        assertEquals(3, clips.size());
        for (int i = 0; i < 3; i++) {
            assertTrue(clips.get(i).getCanonicalPath().startsWith(dir.getCanonicalPath()));
            assertEquals(i, Files.readAllBytes(clips.get(i).toPath())[0]);
        }
    }

    @Test
    public void aNewZipReplacesTheOldClips() throws IOException {
        File dir = new File(tmp.getRoot(), "out");
        ThinkingSounds.unpack(zip(3, 10), dir);
        assertEquals(2, ThinkingSounds.unpack(zip(2, 10), dir).size());
        assertEquals(1, dir.listFiles().length);
    }

    @Test
    public void aHugeClipIsRefused() throws IOException {
        File dir = new File(tmp.getRoot(), "out");
        boolean refused = false;
        try {
            ThinkingSounds.unpack(zip(1, 3 * 1024 * 1024), dir);
        } catch (IOException e) {
            refused = true;
        }
        assertTrue(refused);
        // the next try starts clean
        assertFalse(ThinkingSounds.unpack(zip(1, 10), dir).isEmpty());
    }
}
