package me.rapierxbox.shellyelevatev2;

// pref keys topics and intents are persisted or sent on the wire so never change their values
public final class Constants {
    private Constants() {}

    public static final String SHARED_PREFERENCES_NAME = "ShellyElevateV2";

    // generic prefs
    public static final String SP_LITE_MODE = "liteMode";
    public static final String SP_SETTINGS_EVER_SHOWN = "settingEverShown";

    // display module prefs
    public static final String SP_DISPLAY_MODULE = "displayModule";
    public static final String DISPLAY_MODULE_WEBVIEW = "webview";

    // app switcher prefs. the gesture is off or a SwipeClassifier gesture id
    public static final String SP_APP_SWITCHER_GESTURE = "appSwitcherGesture";
    public static final String APP_SWITCHER_GESTURE_OFF = "off";
    public static final String APP_SWITCHER_GESTURE_DEFAULT = "swipe_2_up";
    public static final String SP_APP_SWITCHER_PREVIEWS = "appSwitcherPreviews";

    // media prefs
    public static final String SP_MEDIA_ENABLED = "mediaEnabled";
    public static final String SP_AUDIO_OUTPUT = "audioOutput"; // auto builtin or split
    public static final String SP_AUDIO_BOOST = "audioBoost"; // decibels on the display speaker
    // 0..100 percent of the built-in speaker volume and only used by the split output
    public static final String SP_ANNOUNCE_VOLUME = "announceVolume";
    public static final String SP_VOICE_REPLY_VOLUME = "voiceReplyVolume";

    // io prefs
    public static final String SP_SWITCH_ON_SWIPE = "switchOnSwipe";
    public static final String SP_PUBLISH_SWIPE_EVENTS = "publishSwipeEvents";
    public static final String SP_POWER_BUTTON_AUTO_REBOOT = "powerButtonAutoReboot";
    public static final String SP_BUTTON_RELAY_ENABLED = "buttonRelayEnabled";
    public static final String SP_BUTTON_RELAY_MAP_FORMAT = "buttonRelayMap%d";
    public static final String SP_BUTTON_HOLD_REPEAT_ENABLED = "buttonHoldRepeat";
    public static final String SP_BUTTON_HOLD_REPEAT_INTERVAL = "buttonHoldRepeatInterval";
    // sw terminal input behavior mirroring the stock firmware input type setting
    public static final String SP_SW_INPUT_MODE_FORMAT = "swInputMode%d";
    public static final String SP_SW_INPUT_RELAY_MAP_FORMAT = "swInputRelayMap%d";
    public static final String SP_SW_INPUT_INVERT_FORMAT = "swInputInvert%d";
    public static final int SW_INPUT_MODE_DETACHED = 0;
    public static final int SW_INPUT_MODE_BUTTON = 1;
    public static final int SW_INPUT_MODE_SWITCH_EDGE = 2;
    public static final int SW_INPUT_MODE_SWITCH_FOLLOW = 3;

    // http server prefs. httpServer is the plain legacy api on 8080 and never gates the v1 api
    public static final String SP_HTTP_SERVER_ENABLED = "httpServer";
    // the v1 api on 8443 with pairing and mdns for the home assistant integration
    public static final String SP_INTEGRATION_API_ENABLED = "integrationApiEnabled";
    public static final String SP_EXTENDED_JAVASCRIPT_INTERFACE = "extendedJavascriptInterface";

    // adb prefs
    public static final String SP_ADB_WIFI_ENABLED = "adbWifiEnabled";

    // home assistant prefs
    public static final String SP_WEBVIEW_URL = "webviewUrl";
    public static final String SP_DEPRECATED_HA_IP = "homeAssistantIp";
    public static final String SP_IGNORE_SSL_ERRORS = "ignoreSslErrors";
    // asks home assistant for its modern frontend bundle instead of the es5 one
    public static final String SP_WEBVIEW_MODERN_FRONTEND = "webview.modernFrontend";
    // tells pages that reduced motion is preferred so home assistant skips most animations
    public static final String SP_WEBVIEW_REDUCE_MOTION = "webview.reduceMotion";
    public static final String SP_WEBVIEW_BATCH_UPDATES = "webview.batchUpdates";

    // webview ota prefs
    public static final String SP_WEBVIEW_UPDATE_PROMPTED = "webviewUpdatePrompted";
    // the in app updater also offers github pre releases
    public static final String SP_UPDATE_PRERELEASE = "updatePrerelease";
    // webview version before the reboot into recovery so a set value means an ota is in flight
    public static final String SP_WEBVIEW_UPDATE_PENDING_FROM = "webviewUpdatePendingFrom";

    // screen prefs
    public static final String SP_AUTOMATIC_BRIGHTNESS = "automaticBrightness";
    public static final String SP_MIN_BRIGHTNESS = "minBrightness";
    public static final String SP_BRIGHTNESS = "brightness";

    // night mode prefs
    public static final String SP_NIGHT_MODE_ENABLED = "nightModeEnabled";

    // screen saver prefs
    public static final String SP_SCREEN_SAVER_ENABLED = "screenSaver";
    public static final String SP_SCREEN_SAVER_DELAY = "screenSaverDelay";
    public static final String SP_SCREEN_SAVER_ID = "screenSaverId";
    public static final String SP_WAKE_ON_PROXIMITY = "wakeOnProximity";
    public static final String SP_PROXIMITY_KEEP_AWAKE_SECONDS = "proximityKeepAwakeSeconds";
    // how often the always-on display wakes the page to refresh it
    public static final String SP_AOD_REFRESH_SECONDS = "aodRefreshSeconds";
    public static final int AOD_REFRESH_DEFAULT_SECONDS = 1;
    public static final String SP_SCREEN_SAVER_MIN_BRIGHTNESS = "screenSaverMinBrightness";
    public static final String SP_TOUCH_TO_WAKE = "touchToWake";

    // sleep optimization prefs
    public static final String SP_SLEEP_OPTIMIZATION_LEVEL = "sleepOptimizationLevel";
    public static final int SLEEP_OPT_NONE = 0;
    public static final int SLEEP_OPT_STANDARD = 1;
    public static final int SLEEP_OPT_AGGRESSIVE = 2;

    // bluetooth proxy prefs
    // ble adverts to the paired controller over websocket channel 0x02
    public static final String SP_BLE_SCANNER_ENABLED = "bleScannerEnabled";

    // voice assistant prefs
    // voice through the paired controller over the v1 websocket
    public static final String SP_HA_VOICE_ENABLED = "haVoiceEnabled";
    public static final String SP_VOICE_ASSISTANT_MAX_RECORD_SECONDS = "voiceAssistantMaxRecordSeconds";
    // size of the voice bubble (listening, thinking, timers) in percent of its normal size
    public static final String SP_VOICE_BUBBLE_SCALE = "voiceBubbleScale";
    public static final String SP_VOICE_WAKE_ENABLED = "voiceWakeEnabled";
    public static final String SP_VOICE_WAKE_MODEL_NAME = "voiceWakeModelName";
    public static final String SP_VOICE_WAKE_SOUND_ENABLED = "voiceWakeSoundEnabled";
    public static final String SP_VOICE_WAKE_SOUND_FILE = "voiceWakeSoundFile"; // empty plays the built in tone
    public static final String SP_VOICE_WAKE_SOUND_SET = "voiceWakeSoundSet"; // zip of sounds, a random one plays each wake
    public static final String SP_VOICE_WAKE_SENSITIVITY    = "voiceWakeSensitivity"; // 0..100 where 50 is the published model cutoff
    public static final String SP_VOICE_SCORE_BAR_ENABLED   = "voiceScoreBarEnabled";
    public static final String SP_VOICE_WAKE_COOLDOWN_SEC   = "voiceWakeCooldownSec";
    public static final String SP_VOICE_WAKE_EXPERIMENTAL_MODELS = "voiceWakeExperimentalModels";
    public static final String SP_VOICE_ASSISTANT_MUTED = "voiceAssistantMuted";
    public static final String SP_VOICE_THINKING_SOUND = "voiceThinkingSound";
    public static final String SP_VOICE_THINKING_SOUND_SOURCE = "voiceThinkingSoundSource"; // a ThinkingSounds id
    public static final String SP_VOICE_THINKING_SOUND_FILE = "voiceThinkingSoundFile";
    public static final String SP_VOICE_THINKING_SPEECH_FILE = "voiceThinkingSpeechFile"; // zip of short clips
    public static final String SP_VOICE_THINKING_SOUND_LOOP = "voiceThinkingSoundLoop";
    public static final String SP_VOICE_THINKING_SOUND_PITCH = "voiceThinkingSoundPitch"; // 0..50 percent
    public static final String SP_VOICE_THINKING_SOUND_VOLUME = "voiceThinkingSoundVolume"; // 0..100 percent
    public static final String SP_VOICE_THINKING_SOUND_FADE_IN = "voiceThinkingSoundFadeIn"; // milliseconds
    public static final String SP_VOICE_THINKING_SOUND_FADE_OUT = "voiceThinkingSoundFadeOut"; // milliseconds
    public static final String SP_SPEAKER_ID_ENABLED = "speakerIdEnabled";
    public static final String SP_SPEAKER_ID_MODEL = "speakerIdModel";
    public static final String SP_SPEAKER_ID_STRICTNESS = "speakerIdStrictness"; // 0..100 where 50 is the model default
    public static final String SP_SPEAKER_ID_LEARN = "speakerIdLearn";

    // mqtt prefs
    public static final String SP_MQTT_ENABLED = "mqttEnabled";
    public static final String SP_MQTT_BROKER = "mqttBroker";
    public static final String SP_MQTT_PORT = "mqttPort";
    public static final String SP_MQTT_USERNAME = "mqttUsername";
    public static final String SP_MQTT_PASSWORD = "mqttPassword";
    public static final String SP_MQTT_CLIENTID = "mqttDeviceId";
    // the v1 api and mdns id. seeded once from the mqtt id and never changed so pairings survive an mqtt rename
    public static final String SP_API_DEVICE_ID = "apiDeviceId";
    // friendly name shown in home assistant and on the network. empty means an automatic name with the mac
    public static final String SP_DEVICE_NAME = "deviceName";
    // off for non ha brokers like iobroker that cannot parse the discovery json
    public static final String SP_MQTT_HA_DISCOVERY = "mqttHomeAssistantDiscovery";
    // retain state topics so a fresh subscriber sees current values immediately
    public static final String SP_MQTT_RETAIN_STATE = "mqttRetainState";

    // screen saver intents
    public static final String INTENT_SCREEN_SAVER_STARTED = "me.rapierxbox.shellyelevatev2.SCREEN_SAVER_STARTED";
    public static final String INTENT_SCREEN_SAVER_STOPPED = "me.rapierxbox.shellyelevatev2.SCREEN_SAVER_STOPPED";
    public static final String INTENT_END_SCREENSAVER = "me.rapierxbox.shellyelevatev2.END_SCREENSAVER";

    public static final String INTENT_AOD_STARTED = "me.rapierxbox.shellyelevatev2.AOD_STARTED";
    public static final String INTENT_AOD_STOPPED = "me.rapierxbox.shellyelevatev2.AOD_STOPPED";

    // saver id stamped on start/stop intents so receivers do not race getCurrentScreenSaver
    public static final String EXTRA_SCREEN_SAVER_ID = "screenSaverIdExtra";

    // screen saver ids are stored in prefs
    public static final int SCREEN_SAVER_ID_AOD = 3;

    // io intents
    public static final String INTENT_LIGHT_UPDATED = "me.rapierxbox.shellyelevatev2.LIGHT_UPDATED";
    public static final String INTENT_LIGHT_KEY = "lightValue";

    public static final String INTENT_PROXIMITY_UPDATED = "me.rapierxbox.shellyelevatev2.PROXIMITY_UPDATED";
    public static final String INTENT_PROXIMITY_KEY = "proximityValue";

    // screen intents
    public static final String INTENT_TURN_SCREEN_ON = "me.rapierxbox.shellyelevatev2.INTENT_TURN_SCREEN_ON";
    public static final String INTENT_TURN_SCREEN_OFF = "me.rapierxbox.shellyelevatev2.INTENT_TURN_SCREEN_OFF";

    // user action intents
    public static final String ACTION_USER_INTERACTION = "shellyelevate.ACTION_USER_INTERACTION";
    public static final String INTENT_SETTINGS_CHANGED = "me.rapierxbox.shellyelevatev2.SETTINGS_CHANGED";
    public static final String INTENT_WEBVIEW_INJECT_JAVASCRIPT = "me.rapierxbox.shellyelevatev2.WEBVIEW_INJECT_JAVASCRIPT";
    // reloads the dashboard without the full settings reapply that SETTINGS_CHANGED triggers
    public static final String INTENT_WEBVIEW_REFRESH = "me.rapierxbox.shellyelevatev2.WEBVIEW_REFRESH";
    // the dashboard login from home assistant was set or cleared
    public static final String INTENT_HA_LOGIN_CHANGED = "me.rapierxbox.shellyelevatev2.HA_LOGIN_CHANGED";

    // thermal prefs
    public static final String SP_PUBLISH_THERMAL_SENSORS      = "publishThermalSensors";
    public static final String SP_DYNAMIC_TEMP_OFFSET_ENABLED  = "dynamicTempOffsetEnabled";
    public static final String SP_DYNAMIC_TEMP_OFFSET_ZONE     = "dynamicTempOffsetZone";
    public static final String SP_DYNAMIC_TEMP_OFFSET_BASELINE = "dynamicTempOffsetBaseline";
    public static final String SP_DYNAMIC_TEMP_OFFSET_K        = "dynamicTempOffsetK";

    // mqtt topics
    public static final String MQTT_TOPIC_CONFIG_DEVICE = "homeassistant/device/%s/config";
    public static final String MQTT_TOPIC_STATUS = "shellyelevatev2/%s/status";
    public static final String MQTT_TOPIC_TEMP_SENSOR = "shellyelevatev2/%s/temp";
    public static final String MQTT_TOPIC_HUM_SENSOR = "shellyelevatev2/%s/hum";
    public static final String MQTT_TOPIC_LUX_SENSOR = "shellyelevatev2/%s/lux";
    public static final String MQTT_TOPIC_SCREEN_BRIGHTNESS = "shellyelevatev2/%s/bri";
    public static final String MQTT_TOPIC_SCREEN_BRIGHTNESS_COMMAND = "shellyelevatev2/%s/bri_set";
    public static final String MQTT_TOPIC_NIGHT_MODE_STATE   = "shellyelevatev2/%s/night_mode";
    public static final String MQTT_TOPIC_NIGHT_MODE_COMMAND = "shellyelevatev2/%s/night_mode_set";
    public static final String MQTT_TOPIC_PROXIMITY_SENSOR = "shellyelevatev2/%s/proximity";
    public static final String MQTT_TOPIC_RELAY_STATE = "shellyelevatev2/%s/relay_state";
    public static final String MQTT_TOPIC_RELAY_COMMAND = "shellyelevatev2/%s/relay_command";
    public static final String MQTT_TOPIC_SWITCH_STATE = "shellyelevatev2/%s/switch_state";
    public static final String MQTT_TOPIC_UPDATE = "shellyelevatev2/%s/update";
    public static final String MQTT_TOPIC_UPDATE_GENERIC = "shellyelevatev2/update";
    public static final String MQTT_TOPIC_HELLO = "shellyelevatev2/%s/hello";
    public static final String MQTT_TOPIC_BUTTON_STATE = "shellyelevatev2/%s/button";
    public static final String MQTT_TOPIC_SLEEP_BUTTON = "shellyelevatev2/%s/sleep";
    public static final String MQTT_TOPIC_WAKE_BUTTON = "shellyelevatev2/%s/wake";
    public static final String MQTT_TOPIC_REFRESH_WEBVIEW_BUTTON = "shellyelevatev2/%s/refresh_webview";
    public static final String MQTT_TOPIC_REBOOT_BUTTON = "shellyelevatev2/%s/reboot";
    public static final String MQTT_TOPIC_POWER_BUTTON = "shellyelevatev2/%s/power_button";
    public static final String MQTT_TOPIC_SWIPE_EVENT = "shellyelevatev2/%s/swipe_event";
    public static final String MQTT_TOPIC_SLEEPING_BINARY_SENSOR = "shellyelevatev2/%s/sleeping";
    public static final String MQTT_TOPIC_THERMAL_ZONE = "shellyelevatev2/%s/thermal/%s";
    public static final String MQTT_TOPIC_HOME_ASSISTANT_STATUS = "homeassistant/status";
    // cmd/<action> runs a protocol v1 command with the json payload as params and answers on cmd/<action>/result
    public static final String MQTT_TOPIC_COMMAND = "shellyelevatev2/%s/cmd";
    // the protocol v1 state as one json object
    public static final String MQTT_TOPIC_STATE = "shellyelevatev2/%s/state";
    public static final String MQTT_TOPIC_SPEAKER_EVENT = "shellyelevatev2/%s/speaker/event";

    // voice assistant intents
    public static final String INTENT_VOICE_STATE_CHANGED = "me.rapierxbox.shellyelevatev2.VOICE_STATE_CHANGED";
    public static final String INTENT_VOICE_STATE_KEY     = "voiceState";
    public static final String INTENT_VOICE_TEXT          = "me.rapierxbox.shellyelevatev2.VOICE_TEXT";
    public static final String INTENT_VOICE_TEXT_KEY      = "voiceText";
    public static final String INTENT_VOICE_SCORE         = "me.rapierxbox.shellyelevatev2.VOICE_SCORE";
    public static final String INTENT_VOICE_SCORE_KEY     = "wakeScore";
    public static final String INTENT_VOICE_THRESHOLD_KEY = "wakeThreshold";

    // voice mqtt topics
    public static final String MQTT_TOPIC_VOICE_STATUS       = "shellyelevatev2/%s/voice/status";
    public static final String MQTT_TOPIC_VOICE_TRIGGER      = "shellyelevatev2/%s/voice/trigger";
    public static final String MQTT_TOPIC_VOICE_MUTE_STATE   = "shellyelevatev2/%s/voice/mute";
    public static final String MQTT_TOPIC_VOICE_MUTE_COMMAND = "shellyelevatev2/%s/voice/mute_set";

    // voice status sensor values
    public static final String VOICE_STATUS_READY     = "ready";
    public static final String VOICE_STATUS_MUTED     = "muted";
    public static final String VOICE_STATUS_LISTENING = "listening";
    public static final String VOICE_STATUS_ANSWERING = "answering";

    // button press types
    public static final String BUTTON_PRESS_TYPE_SHORT = "short";
    public static final String BUTTON_PRESS_TYPE_LONG = "long";
    public static final String BUTTON_PRESS_TYPE_DOUBLE = "double";
    public static final String BUTTON_PRESS_TYPE_TRIPLE = "triple";
    // a hold fires repeatedly while a button is held and a hold_release once on let go
    public static final String BUTTON_PRESS_TYPE_HOLD = "hold";
    public static final String BUTTON_PRESS_TYPE_HOLD_RELEASE = "hold_release";

    // swipe event types
    public static final String SWIPE_EVENT_TYPE_SINGLE              = "swipe";
    public static final String SWIPE_EVENT_TYPE_TWO_FINGER_UP       = "two_finger_swipe_up";
    public static final String SWIPE_EVENT_TYPE_TWO_FINGER_DOWN     = "two_finger_swipe_down";
    public static final String SWIPE_EVENT_TYPE_TWO_FINGER_LEFT     = "two_finger_swipe_left";
    public static final String SWIPE_EVENT_TYPE_TWO_FINGER_RIGHT    = "two_finger_swipe_right";
    public static final String SWIPE_EVENT_TYPE_THREE_FINGER_UP     = "three_finger_swipe_up";
    public static final String SWIPE_EVENT_TYPE_THREE_FINGER_DOWN   = "three_finger_swipe_down";
    public static final String SWIPE_EVENT_TYPE_THREE_FINGER_LEFT   = "three_finger_swipe_left";
    public static final String SWIPE_EVENT_TYPE_THREE_FINGER_RIGHT  = "three_finger_swipe_right";
    public static final String SWIPE_EVENT_TYPE_FOUR_FINGER_UP      = "four_finger_swipe_up";
    public static final String SWIPE_EVENT_TYPE_FOUR_FINGER_DOWN    = "four_finger_swipe_down";
    public static final String SWIPE_EVENT_TYPE_FOUR_FINGER_LEFT    = "four_finger_swipe_left";
    public static final String SWIPE_EVENT_TYPE_FOUR_FINGER_RIGHT   = "four_finger_swipe_right";
    public static final String SWIPE_EVENT_TYPE_FIVE_FINGER_UP      = "five_finger_swipe_up";
    public static final String SWIPE_EVENT_TYPE_FIVE_FINGER_DOWN    = "five_finger_swipe_down";
    public static final String SWIPE_EVENT_TYPE_FIVE_FINGER_LEFT    = "five_finger_swipe_left";
    public static final String SWIPE_EVENT_TYPE_FIVE_FINGER_RIGHT   = "five_finger_swipe_right";

    // dimmer mqtt topics
    public static final String MQTT_TOPIC_DIMMER_STATE   = "shellyelevatev2/%s/dimmer";
    public static final String MQTT_TOPIC_DIMMER_COMMAND = "shellyelevatev2/%s/dimmer_set";
    public static final String MQTT_TOPIC_DIMMER_BRI     = "shellyelevatev2/%s/dimmer_bri";
    public static final String MQTT_TOPIC_DIMMER_POWER   = "shellyelevatev2/%s/dimmer_power";

    // dimmer prefs
    public static final String SP_DIMMER_LAST_BRIGHTNESS = "dimmerLastBrightness";
    public static final String SP_DIMMER_LAST_STATE      = "dimmerLastState";
}
