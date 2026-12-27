package me.rapierxbox.shellyelevatev2.api;

import static me.rapierxbox.shellyelevatev2.Constants.DISPLAY_MODULE_WEBVIEW;
import static me.rapierxbox.shellyelevatev2.Constants.INTENT_SETTINGS_CHANGED;
import static me.rapierxbox.shellyelevatev2.Constants.INTENT_WEBVIEW_INJECT_JAVASCRIPT;
import static me.rapierxbox.shellyelevatev2.Constants.INTENT_WEBVIEW_REFRESH;
import static me.rapierxbox.shellyelevatev2.Constants.SP_AUTOMATIC_BRIGHTNESS;
import static me.rapierxbox.shellyelevatev2.Constants.SP_BRIGHTNESS;
import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_WAKE_SOUND_FILE;
import static me.rapierxbox.shellyelevatev2.Constants.SP_VOICE_WAKE_SOUND_SET;
import static me.rapierxbox.shellyelevatev2.Constants.SP_WEBVIEW_URL;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mApplicationContext;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mDeviceHelper;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mNightModeManager;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mScreenManager;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mScreenSaverManager;
import static me.rapierxbox.shellyelevatev2.ShellyElevateApplication.mSharedPreferences;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;

import me.rapierxbox.shellyelevatev2.DeviceModel;
import me.rapierxbox.shellyelevatev2.MainActivity;
import me.rapierxbox.shellyelevatev2.SettingsParser;
import me.rapierxbox.shellyelevatev2.display.DisplayModuleRegistry;
import me.rapierxbox.shellyelevatev2.helper.AppUpdater;
import me.rapierxbox.shellyelevatev2.helper.RebootHelper;
import me.rapierxbox.shellyelevatev2.settings.SettingDef;
import me.rapierxbox.shellyelevatev2.settings.SettingsRegistry;
import me.rapierxbox.shellyelevatev2.voice.ThinkingSounds;

// the commands of protocol-v1 section 6 that map onto existing managers
// voice and media register their own commands
public final class CoreCommands {
    private static final String TAG = "ApiCommands";
    // ScreenManager animates on the main looper
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final int MAX_UPLOAD_BYTES = 512 * 1024;

    private CoreCommands() {}

    public static void register() {
        ApiHub.registerCommand("relay.set", CoreCommands::relaySet);
        ApiHub.registerCommand("dimmer.set", CoreCommands::dimmerSet);
        ApiHub.registerCommand("screen.wake", p -> {
            if (mScreenSaverManager != null) mScreenSaverManager.stopScreenSaver();
            ApiHub.stateChanged();
            return null;
        });
        ApiHub.registerCommand("screen.sleep", p -> {
            // the controller asked for it so it sleeps even with the screensaver setting off
            if (mScreenSaverManager != null) mScreenSaverManager.startScreenSaver(true);
            ApiHub.stateChanged();
            return null;
        });
        ApiHub.registerCommand("screen.set", CoreCommands::screenSet);
        ApiHub.registerCommand("night_mode.set", p -> {
            boolean on = requireBoolean(p, "on");
            if (mNightModeManager == null) throw ApiHub.CommandException.unsupported("night mode unavailable");
            mNightModeManager.setEnabled(on);
            ApiHub.stateChanged();
            return null;
        });
        ApiHub.registerCommand("webview.reload", p -> {
            requireWebview();
            LocalBroadcastManager.getInstance(mApplicationContext).sendBroadcast(new Intent(INTENT_WEBVIEW_REFRESH));
            return null;
        });
        ApiHub.registerCommand("webview.navigate", CoreCommands::webviewNavigate);
        ApiHub.registerCommand("ui.notify", CoreCommands::notify);
        ApiHub.registerCommand("device.reboot", p -> {
            if (RebootHelper.justStarted(mApplicationContext)) {
                throw new ApiHub.CommandException("busy", "the display just started");
            }
            if (!RebootHelper.rebootAndConfirm()) {
                throw new ApiHub.CommandException("internal", "the reboot could not be started");
            }
            return null;
        });
        ApiHub.registerCommand("app.restart", p -> {
            restartApp();
            return null;
        });
        ApiHub.registerCommand("app.update", CoreCommands::appUpdate);
        ApiHub.registerCommand("settings.file", CoreCommands::settingsFile);
        ApiHub.registerCommand("settings.file_read", CoreCommands::settingsFileRead);
        ApiHub.registerCommand("sound.read", CoreCommands::soundRead);
    }

    private static JSONObject relaySet(JSONObject p) throws ApiHub.CommandException {
        int index = requireInt(p, "index");
        boolean on = requireBoolean(p, "on");
        if (index < 0 || index >= DeviceModel.apiRelayCount()) {
            throw ApiHub.CommandException.invalid("no relay " + index);
        }
        mDeviceHelper.setRelay(index, on);
        ApiHub.stateChanged();
        return null;
    }

    private static JSONObject dimmerSet(JSONObject p) throws ApiHub.CommandException {
        if (mDeviceHelper == null || !mDeviceHelper.isDimmerAttached()) {
            throw ApiHub.CommandException.unsupported("no dimmer attached");
        }
        if (p.has("brightness")) {
            int brightness = requireInt(p, "brightness");
            mDeviceHelper.setDimmerBrightness(Math.max(0, Math.min(100, brightness)), ApiHub::stateChanged);
        }
        if (p.has("on")) {
            boolean on = requireBoolean(p, "on");
            // a brightness above zero already switches it on
            if (!on || !p.has("brightness")) mDeviceHelper.setDimmerOn(on);
        }
        if (!p.has("brightness") && !p.has("on")) throw ApiHub.CommandException.invalid("on or brightness required");
        ApiHub.stateChanged();
        return null;
    }

    private static JSONObject screenSet(JSONObject p) throws ApiHub.CommandException {
        if (!p.has("brightness") && !p.has("auto")) throw ApiHub.CommandException.invalid("brightness or auto required");
        android.content.SharedPreferences.Editor editor = mSharedPreferences.edit();
        if (p.has("brightness")) {
            int brightness = Math.max(0, Math.min(255, requireInt(p, "brightness")));
            editor.putInt(SP_BRIGHTNESS, brightness);
            // a brightness from the controller is a manual value unless auto is asked for as well
            if (!p.has("auto")) editor.putBoolean(SP_AUTOMATIC_BRIGHTNESS, false);
        }
        if (p.has("auto")) editor.putBoolean(SP_AUTOMATIC_BRIGHTNESS, requireBoolean(p, "auto"));
        editor.apply();
        mainHandler.post(() -> {
            if (mScreenManager != null) mScreenManager.reapplyBrightness();
            ApiHub.stateChanged();
        });
        return null;
    }

    private static JSONObject webviewNavigate(JSONObject p) throws ApiHub.CommandException {
        requireWebview();
        String url = p.optString("url", "");
        String path = p.optString("path", "");
        String target;
        if (!url.isEmpty()) {
            target = url;
        } else if (!path.isEmpty()) {
            target = resolve(mSharedPreferences.getString(SP_WEBVIEW_URL, ""), path);
        } else {
            throw ApiHub.CommandException.invalid("url or path required");
        }
        String scheme = URI.create(target.replace(" ", "%20")).getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw ApiHub.CommandException.invalid("only http and https urls");
        }
        // the page navigates itself so the next reload returns to the configured dashboard
        Intent intent = new Intent(INTENT_WEBVIEW_INJECT_JAVASCRIPT);
        intent.putExtra("javascript", "window.location.href = " + JSONObject.quote(target) + ";");
        LocalBroadcastManager.getInstance(mApplicationContext).sendBroadcast(intent);
        return null;
    }

    static String resolve(String base, String path) throws ApiHub.CommandException {
        if (base == null || base.isEmpty()) throw ApiHub.CommandException.invalid("no dashboard url to resolve the path against");
        try {
            return new URI(base).resolve(path.startsWith("/") ? path : "/" + path).toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw ApiHub.CommandException.invalid("bad path " + path);
        }
    }

    private static JSONObject notify(JSONObject p) throws ApiHub.CommandException {
        String message = p.optString("message", "");
        if (message.isEmpty()) throw ApiHub.CommandException.invalid("message required");
        String title = p.optString("title", "");
        double duration = p.optDouble("duration", 5);
        String level = p.optString("level", "info");
        String text = title.isEmpty() ? message : title + "\n" + message;
        new Handler(Looper.getMainLooper()).post(() -> {
            // alerts wake the screen so they are seen
            if ("alert".equals(level) && mScreenSaverManager != null) mScreenSaverManager.stopScreenSaver();
            Toast.makeText(mApplicationContext, text, duration > 3 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
        });
        return null;
    }

    private static void restartApp() {
        Context context = mApplicationContext;
        Intent launch = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pending = PendingIntent.getActivity(context, 4711, launch,
                PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) {
            alarms.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500, pending);
        }
        // exit after the reply went out
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "ApiRestart").start();
    }

    // uploads or with data_b64 null removes the file of a file setting such as the thinking sound
    private static JSONObject settingsFile(JSONObject p) throws ApiHub.CommandException, JSONException {
        String key = p.optString("key");
        SettingDef def = SettingsRegistry.get(key);
        if (def == null || def.accept == null) throw ApiHub.CommandException.invalid("no file setting " + key);
        File file = SettingsRegistry.uploadFile(mApplicationContext, key);
        String name = "";
        if (p.isNull("data_b64")) {
            file.delete();
        } else {
            byte[] data;
            try {
                data = Base64.decode(p.optString("data_b64"), Base64.NO_WRAP);
            } catch (IllegalArgumentException e) {
                throw ApiHub.CommandException.invalid("data_b64 is not base64");
            }
            if (data.length == 0 || data.length > MAX_UPLOAD_BYTES) throw ApiHub.CommandException.invalid("the file must be 1 byte to 512 KB");
            File part = new File(file.getPath() + ".part");
            try {
                File dir = file.getParentFile();
                if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no upload folder");
                try (FileOutputStream out = new FileOutputStream(part)) {
                    out.write(data);
                }
                if (!part.renameTo(file)) throw new IOException("could not store the file");
            } catch (IOException e) {
                part.delete();
                throw new ApiHub.CommandException("internal", e.getMessage());
            }
            String given = p.optString("name").trim();
            name = given.isEmpty() ? "file" : given.substring(0, Math.min(64, given.length()));
        }
        // the single wake sound and the wake sound set are exclusive, so the last upload wins
        String other = key.equals(SP_VOICE_WAKE_SOUND_SET) ? SP_VOICE_WAKE_SOUND_FILE
                : key.equals(SP_VOICE_WAKE_SOUND_FILE) ? SP_VOICE_WAKE_SOUND_SET : null;
        boolean clearOther = other != null && !name.isEmpty();
        android.content.SharedPreferences.Editor editor = mSharedPreferences.edit().putString(key, name);
        if (clearOther) editor.putString(other, "");
        editor.apply();
        if (clearOther) SettingsRegistry.uploadFile(mApplicationContext, other).delete();
        // a profile from before there was a choice brings only the file
        ThinkingSounds.keepUploadedFile(mSharedPreferences);
        JSONObject changes = new JSONObject().put(key, name);
        // tell the controller the sibling was cleared so its cached settings do not keep the stale one
        if (clearOther) changes.put(other, "");
        SettingsParser.dispatchChanges(changes);
        LocalBroadcastManager.getInstance(mApplicationContext).sendBroadcast(new Intent(INTENT_SETTINGS_CHANGED));
        return new JSONObject().put("name", name);
    }

    // the uploaded file of a file setting so a profile can take it along, data_b64 null when there is none
    private static JSONObject settingsFileRead(JSONObject p) throws ApiHub.CommandException, JSONException {
        String key = p.optString("key");
        SettingDef def = SettingsRegistry.get(key);
        if (def == null || def.accept == null) throw ApiHub.CommandException.invalid("no file setting " + key);
        File file = SettingsRegistry.uploadFile(mApplicationContext, key);
        JSONObject out = new JSONObject().put("name", mSharedPreferences.getString(key, ""));
        if (!file.isFile() || file.length() > MAX_UPLOAD_BYTES) return out.put("data_b64", JSONObject.NULL);
        try (InputStream in = new FileInputStream(file)) {
            return out.put("data_b64", base64(in));
        } catch (IOException e) {
            throw new ApiHub.CommandException("internal", e.getMessage());
        }
    }

    // a built in thinking sound so the controller can play a preview
    private static JSONObject soundRead(JSONObject p) throws ApiHub.CommandException, JSONException {
        String id = p.optString("id");
        Integer res = ThinkingSounds.builtIn(id);
        if (res == null) throw ApiHub.CommandException.invalid("no built in sound " + id);
        try (InputStream in = mApplicationContext.getResources().openRawResource(res)) {
            return new JSONObject().put("id", id).put("data_b64", base64(in));
        } catch (IOException e) {
            throw new ApiHub.CommandException("internal", e.getMessage());
        }
    }

    private static String base64(InputStream in) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) > 0) data.write(buffer, 0, n);
        return Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
    }

    private static JSONObject appUpdate(JSONObject p) throws ApiHub.CommandException, JSONException {
        String url = p.optString("url", "");
        String version = p.optString("version", "");
        if (url.isEmpty() || version.isEmpty()) throw ApiHub.CommandException.invalid("url and version required");
        if (!ApiInfo.canSelfUpdate(mApplicationContext)) {
            throw ApiHub.CommandException.unsupported("self update needs the privileged install");
        }
        if (AppUpdater.isInProgress()) throw new ApiHub.CommandException("busy", "an update is already running");
        // optString turns a json null into the text null
        String sha256 = p.isNull("sha256") ? "" : p.optString("sha256", "");
        AppUpdater.installFromUrl(mApplicationContext, url, version, sha256.isEmpty() ? null : sha256,
                new AppUpdater.InstallListener() {
                    @Override public void onProgress(int percent) {}
                    @Override public void onInstalling() {
                        Log.i(TAG, "Installing " + version);
                    }
                    @Override public void onFailed(String reason) {
                        Log.w(TAG, "Update failed: " + reason);
                        ApiEvents.appUpdateFailed(version, reason);
                    }
                    @Override public void onCancelled() {}
                });
        return new JSONObject().put("started", true);
    }

    private static void requireWebview() throws ApiHub.CommandException {
        if (!DISPLAY_MODULE_WEBVIEW.equals(DisplayModuleRegistry.activeId(mSharedPreferences))) {
            throw ApiHub.CommandException.unsupported("the webview module is not active");
        }
    }

    static int requireInt(JSONObject p, String key) throws ApiHub.CommandException {
        Object value = p.opt(key);
        if (value instanceof Number) return ((Number) value).intValue();
        throw ApiHub.CommandException.invalid(key + " must be a number");
    }

    static boolean requireBoolean(JSONObject p, String key) throws ApiHub.CommandException {
        Object value = p.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        throw ApiHub.CommandException.invalid(key + " must be true or false");
    }
}
