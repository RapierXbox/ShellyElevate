package me.rapierxbox.shellyelevatev2.voice;

import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_THINKING_SOUND_FILE;
import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_THINKING_SOUND_SOURCE;

import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import me.rapierxbox.shellyelevatev2.R;

// where the thinking sound comes from: a built in one or the uploaded file or the spoken clips
public final class ThinkingSounds {
    public static final String SOURCE_FILE = "file";
    public static final String SOURCE_SPEECH = "speech";
    public static final String DEFAULT = "bubbles";

    private static final int MAX_CLIPS = 40;
    private static final int MAX_CLIP_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 8 * 1024 * 1024;

    // rendered by tools/make-thinking-sounds.py
    private static final Map<String, Integer> BUILT_IN = new LinkedHashMap<>();
    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        add("bubbles", "Bubbles", R.raw.thinking_bubbles);
        add("marimba", "Marimba", R.raw.thinking_marimba);
        add("sonar", "Sonar", R.raw.thinking_sonar);
        add("typing", "Typing", R.raw.thinking_typing);
        LABELS.put(SOURCE_SPEECH, "Spoken fillers");
        LABELS.put(SOURCE_FILE, "Uploaded file");
    }

    private ThinkingSounds() {}

    private static void add(String id, String label, int res) {
        BUILT_IN.put(id, res);
        LABELS.put(id, label);
    }

    // every source with its label in the order of the pickers
    public static Map<String, String> labels() {
        return Collections.unmodifiableMap(LABELS);
    }

    // the raw resource of a built in sound or null
    public static Integer builtIn(String source) {
        return BUILT_IN.get(source);
    }

    // a sound that was removed becomes the default so old profiles still apply
    private static final List<String> REMOVED = Arrays.asList("arcade", "quest", "computer", "clock");

    public static Object replaceRemoved(Object source) {
        return REMOVED.contains(source) ? DEFAULT : source;
    }

    public static void clearRemoved(SharedPreferences prefs) {
        if (!REMOVED.contains(prefs.getString(SP_VOICE_THINKING_SOUND_SOURCE, DEFAULT))) return;
        prefs.edit().putString(SP_VOICE_THINKING_SOUND_SOURCE, DEFAULT).apply();
    }

    // before there was a choice the uploaded file was the only sound so it stays selected
    public static void keepUploadedFile(SharedPreferences prefs) {
        if (prefs.contains(SP_VOICE_THINKING_SOUND_SOURCE)) return;
        if (prefs.getString(SP_VOICE_THINKING_SOUND_FILE, "").isEmpty()) return;
        prefs.edit().putString(SP_VOICE_THINKING_SOUND_SOURCE, SOURCE_FILE).apply();
    }

    // the clips of an uploaded zip. unpacked once into its own folder below dir
    static List<File> unpack(File zip, File dir) throws IOException {
        File folder = new File(dir, zip.length() + "_" + zip.lastModified());
        if (!folder.isDirectory()) {
            deleteAll(dir);
            File part = new File(dir, "part");
            if (!part.mkdirs()) throw new IOException("no folder for the clips");
            extract(zip, part);
            if (!part.renameTo(folder)) throw new IOException("could not store the clips");
        }
        File[] clips = folder.listFiles();
        if (clips == null) return Collections.emptyList();
        Arrays.sort(clips);
        return new ArrayList<>(Arrays.asList(clips));
    }

    private static void extract(File zip, File folder) throws IOException {
        byte[] buffer = new byte[16384];
        int count = 0;
        int total = 0;
        // ISO-8859-1 so a Windows zip with umlauts in the names does not fail to open
        try (ZipInputStream in = new ZipInputStream(new FileInputStream(zip), StandardCharsets.ISO_8859_1)) {
            ZipEntry entry;
            while (count < MAX_CLIPS && (entry = in.getNextEntry()) != null) {
                // skip folders and the hidden ._ files a macOS zip carries
                if (entry.isDirectory() || new File(entry.getName()).getName().startsWith(".")) continue;
                // numbered names so a path inside the zip never matters
                try (OutputStream out = new FileOutputStream(new File(folder, String.format(java.util.Locale.ROOT, "%02d", count++)))) {
                    total += copy(in, out, buffer, Math.min(MAX_CLIP_BYTES, MAX_TOTAL_BYTES - total));
                }
            }
        }
    }

    private static int copy(InputStream in, OutputStream out, byte[] buffer, int limit) throws IOException {
        int size = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
            size += n;
            if (size > limit) throw new IOException("the clips are too large");
            out.write(buffer, 0, n);
        }
        return size;
    }

    private static void deleteAll(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteAll(child);
        file.delete();
    }
}
