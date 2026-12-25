package com.example.bridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bridge's view of the user's mapping configuration.
 *
 * <p>The app owns this file and rewrites it on every change; the bridge only reads it. Press
 * timings are carried in the file rather than duplicated as constants so the 300 ms / 500 ms
 * behaviour cannot drift between the in-app matcher and the detached process.
 */
public final class BridgeConfig {

    public static final String PRESS_SINGLE = "SINGLE_PRESS";
    public static final String PRESS_DOUBLE = "DOUBLE_PRESS";
    public static final String PRESS_LONG = "LONG_PRESS";
    /** "Your own pattern": the trigger carries a {@link PressPattern}; matched by {@link PatternTracker}. */
    public static final String PRESS_PATTERN = "PATTERN";
    /** "Multi press": 3 to 5 quick presses, rhythm ignored; the trigger carries the count. One key only. */
    public static final String PRESS_MULTI = "MULTI_PRESS";

    public static final String ACTION_TOGGLE_FLASHLIGHT = "toggle_flashlight";
    public static final String ACTION_ENABLE_FLASHLIGHT = "enable_flashlight";
    public static final String ACTION_DISABLE_FLASHLIGHT = "disable_flashlight";
    public static final String ACTION_MEDIA_PLAY_PAUSE = "media_play_pause";
    public static final String ACTION_MEDIA_NEXT = "media_next";
    public static final String ACTION_MEDIA_PREVIOUS = "media_previous";
    public static final String ACTION_MEDIA_PLAY = "media_play";
    public static final String ACTION_MEDIA_PAUSE = "media_pause";
    public static final String ACTION_MEDIA_STOP = "media_stop";
    public static final String ACTION_MEDIA_FAST_FORWARD = "media_fast_forward";
    public static final String ACTION_MEDIA_REWIND = "media_rewind";
    public static final String ACTION_MEDIA_SHUFFLE = "media_shuffle";
    public static final String ACTION_MEDIA_REPEAT = "media_repeat";
    public static final String ACTION_VOLUME_TOGGLE_MUTE = "volume_toggle_mute";
    public static final String ACTION_VOLUME_UP = "volume_up";
    public static final String ACTION_VOLUME_DOWN = "volume_down";
    public static final String ACTION_DELAY = "delay";
    public static final String ACTION_TOGGLE_WIFI = "toggle_wifi";
    public static final String ACTION_ENABLE_WIFI = "enable_wifi";
    public static final String ACTION_DISABLE_WIFI = "disable_wifi";
    public static final String ACTION_TOGGLE_MOBILE_DATA = "toggle_mobile_data";
    public static final String ACTION_ENABLE_MOBILE_DATA = "enable_mobile_data";
    public static final String ACTION_DISABLE_MOBILE_DATA = "disable_mobile_data";
    public static final String ACTION_TOGGLE_AIRPLANE_MODE = "toggle_airplane_mode";
    public static final String ACTION_ENABLE_AIRPLANE_MODE = "enable_airplane_mode";
    public static final String ACTION_DISABLE_AIRPLANE_MODE = "disable_airplane_mode";
    public static final String ACTION_TOGGLE_LOCATION = "toggle_location";
    public static final String ACTION_ENABLE_LOCATION = "enable_location";
    public static final String ACTION_DISABLE_LOCATION = "disable_location";
    public static final String ACTION_TOGGLE_BLUETOOTH = "toggle_bluetooth";
    public static final String ACTION_ENABLE_BLUETOOTH = "enable_bluetooth";
    public static final String ACTION_DISABLE_BLUETOOTH = "disable_bluetooth";
    public static final String ACTION_LOCK_DEVICE = "lock_device";
    public static final String ACTION_SECURE_LOCK_DEVICE = "secure_lock_device";
    public static final String ACTION_POWER_DIALOG = "power_dialog";
    public static final String ACTION_TOGGLE_DND = "toggle_dnd";
    public static final String ACTION_ENABLE_DND = "enable_dnd";
    public static final String ACTION_DISABLE_DND = "disable_dnd";
    public static final String ACTION_TOGGLE_BATTERY_SAVER = "toggle_battery_saver";
    public static final String ACTION_ENABLE_BATTERY_SAVER = "enable_battery_saver";
    public static final String ACTION_DISABLE_BATTERY_SAVER = "disable_battery_saver";
    public static final String ACTION_ALWAYS_ON_DISPLAY = "always_on_display";
    public static final String ACTION_GRAYSCALE = "grayscale";
    public static final String ACTION_CHARGE_LIMIT = "charge_limit";
    public static final String ACTION_LEARNED_SETTING = LearnedSetting.TYPE;
    public static final String ACTION_BEDTIME = "bedtime";
    public static final String ACTION_DARK_MODE = "dark_mode";
    public static final String ACTION_NIGHT_LIGHT = "night_light";
    public static final String ACTION_EXTRA_DIM = "extra_dim";
    public static final String ACTION_SCREEN_TIMEOUT = "screen_timeout";
    public static final String ACTION_TOGGLE_NFC = "toggle_nfc";
    public static final String ACTION_ENABLE_NFC = "enable_nfc";
    public static final String ACTION_DISABLE_NFC = "disable_nfc";
    public static final String ACTION_TOGGLE_NOTIFICATION_DRAWER = "toggle_notification_drawer";
    public static final String ACTION_TOGGLE_QUICK_SETTINGS = "toggle_quick_settings";
    public static final String ACTION_DISMISS_ALL_NOTIFICATIONS = "dismiss_all_notifications";
    public static final String ACTION_SET_PAYMENT_APP = "set_payment_app";
    public static final String ACTION_TEXT_CUT = "text_cut";
    public static final String ACTION_TEXT_COPY = "text_copy";
    public static final String ACTION_TEXT_PASTE = "text_paste";
    public static final String ACTION_SWITCH_KEYBOARD = "switch_keyboard";
    public static final String ACTION_SHOW_KEYBOARD_PICKER = "show_keyboard_picker";
    public static final String ACTION_LAUNCH_APP = "launch_app";
    public static final String ACTION_OPEN_URL = "open_url";
    public static final String ACTION_LAUNCH_VOICE_ASSISTANT = "launch_voice_assistant";
    public static final String ACTION_LAUNCH_DEVICE_ASSISTANT = "launch_device_assistant";
    public static final String ACTION_CIRCLE_TO_SEARCH = "circle_to_search";
    public static final String ACTION_MIND_SPACE_CAPTURE = "mind_space_capture";
    public static final String ACTION_OPEN_MIND_SPACE = "open_mind_space";
    public static final String ACTION_BUILT_IN_ASSISTANT = "built_in_assistant";
    public static final String ACTION_TRANSLATE_SCREEN = "translate_screen";
    public static final String ACTION_RECORD_AUDIO = "record_audio";
    public static final String ACTION_MIND_SPACE_VOICE_MEMO = "mind_space_voice_memo";
    public static final String ACTION_OPEN_OSEE = "open_osee";
    public static final String ACTION_OPEN_CAMERA = "open_camera";
    public static final String ACTION_OPEN_SETTINGS = "open_settings";
    public static final String ACTION_OPEN_HOTSPOT_SETTINGS = "open_hotspot_settings";
    public static final String ACTION_TOGGLE_HOTSPOT = "toggle_hotspot";
    public static final String ACTION_SET_CALLING_SIM = "set_calling_sim";
    public static final String ACTION_TOGGLE_SIM = "toggle_sim";
    public static final String ACTION_GO_LAST_APP = "go_last_app";
    public static final String ACTION_HIDE_KEYBOARD = "hide_keyboard";
    public static final String ACTION_CHANGE_FLASHLIGHT_BRIGHTNESS = "change_flashlight_brightness";
    public static final String ACTION_SET_TIMER = "set_timer";
    public static final String ACTION_SET_ALARM = "set_alarm";
    public static final String ACTION_COPY_TO_CLIPBOARD = "copy_to_clipboard";
    public static final String ACTION_KEEP_SCREEN_AWAKE = "keep_screen_awake";
    public static final String ACTION_CLOSE_AND_CLEAR_APP = "close_and_clear_app";
    public static final String ACTION_FORCE_STOP_APP = "force_stop_app";
    public static final String ACTION_LAUNCH_APP_SHORTCUT = "launch_app_shortcut";
    public static final String ACTION_ANSWER_CALL = "answer_call";
    public static final String ACTION_END_CALL = "end_call";
    public static final String ACTION_MODIFY_SETTING = "modify_setting";
    public static final String ACTION_SEND_INTENT = "send_intent";
    public static final String ACTION_HTTP_REQUEST = "http_request";
    public static final String ACTION_SHELL_COMMAND = "shell_command";
    public static final String ACTION_SCREEN_ON = "screen_on";
    public static final String ACTION_SCREEN_OFF = "screen_off";
    public static final String ACTION_TOGGLE_SCREEN = "toggle_screen";
    public static final String ACTION_TOGGLE_AUTO_ROTATE = "toggle_auto_rotate";
    public static final String ACTION_PORTRAIT_MODE = "portrait_mode";
    public static final String ACTION_LANDSCAPE_MODE = "landscape_mode";
    public static final String ACTION_CYCLE_ROTATIONS = "cycle_rotations";
    public static final String ACTION_CHANGE_BRIGHTNESS = "change_brightness";
    public static final String ACTION_TOGGLE_AUTO_BRIGHTNESS = "toggle_auto_brightness";
    public static final String ACTION_INCREASE_BRIGHTNESS = "increase_brightness";
    public static final String ACTION_DECREASE_BRIGHTNESS = "decrease_brightness";
    public static final String ACTION_VIBRATE = "vibrate";
    public static final String ACTION_TEXT_TO_SPEECH = "text_to_speech";
    public static final String ACTION_STOP_TEXT_TO_SPEECH = "stop_text_to_speech";
    public static final String ACTION_PLAY_SOUND = "play_sound";
    public static final String ACTION_SHOW_NOTIFICATION = "show_notification";
    public static final String ACTION_SET_WALLPAPER = "set_wallpaper";
    public static final String ACTION_REPEAT_PREVIOUS = "repeat_previous";
    public static final String ACTION_CYCLE_MODE = "cycle_mode";
    public static final String ACTION_TOGGLE_MAPPING = "toggle_mapping";
    public static final String ACTION_PAUSE_MAPPING = "pause_mapping";
    public static final String ACTION_RESUME_MAPPING = "resume_mapping";
    public static final String ACTION_GO_BACK = "go_back";
    public static final String ACTION_GO_HOME = "go_home";
    public static final String ACTION_OPEN_RECENTS = "open_recents";
    public static final String ACTION_OPEN_MENU = "open_menu";
    public static final String ACTION_EXPAND_NOTIFICATION_DRAWER = "expand_notification_drawer";
    public static final String ACTION_EXPAND_QUICK_SETTINGS = "expand_quick_settings";
    public static final String ACTION_COLLAPSE_STATUS_BAR = "collapse_status_bar";
    public static final String ACTION_TAKE_SCREENSHOT = "take_screenshot";
    public static final String ACTION_TOGGLE_SPLIT_SCREEN = "toggle_split_screen";
    public static final String ACTION_MOVE_CURSOR_TO_END = "move_cursor_to_end";
    public static final String ACTION_SELECT_WORD_AT_CURSOR = "select_word_at_cursor";
    public static final String ACTION_VOLUME_MUTE = "volume_mute";
    public static final String ACTION_VOLUME_UNMUTE = "volume_unmute";
    public static final String ACTION_SHOW_VOLUME_DIALOG = "show_volume_dialog";
    public static final String ACTION_CHANGE_VOLUME_STREAM = "change_volume_stream";
    public static final String ACTION_CYCLE_RINGER_MODE = "cycle_ringer_mode";
    public static final String ACTION_CHANGE_RINGER_MODE = "change_ringer_mode";
    public static final String ACTION_INPUT_KEY_CODE = "input_key_code";
    public static final String ACTION_INPUT_KEY_EVENT = "input_key_event";
    public static final String ACTION_INPUT_TEXT = "input_text";
    public static final String ACTION_TAP_SCREEN = "tap_screen";
    public static final String ACTION_SWIPE_SCREEN = "swipe_screen";
    public static final String ACTION_PINCH_SCREEN = "pinch_screen";
    public static final String ACTION_REPLY_TO_NOTIFICATION = "reply_to_notification";
    public static final String ACTION_SEND_MESSAGE = "send_message";

    /** Mirrors ScriptActionExecutor's MAX_TAP_COUNT and DEFAULT_TAP_INTERVAL_MS exactly. */
    public static final int MAX_TAP_COUNT = 20;
    public static final long DEFAULT_TAP_INTERVAL_MS = 100L;
    public static final long MAX_TAP_INTERVAL_MS = 5000L;

    public static int tapCount(Map<String, String> params) {
        Long parsed = parseLongOrNull(params.get("count"));
        if (parsed == null) {
            return 1;
        }
        return (int) Math.max(1L, Math.min(MAX_TAP_COUNT, parsed));
    }

    public static long tapIntervalMs(Map<String, String> params) {
        Long parsed = parseLongOrNull(params.get("interval"));
        if (parsed == null) {
            return DEFAULT_TAP_INTERVAL_MS;
        }
        return Math.max(0L, Math.min(MAX_TAP_INTERVAL_MS, parsed));
    }

    /** Mirrors ScriptActionExecutor.swipeScreen's clamp and default exactly: 1..5000 ms, 300 ms
     *  when the "duration" param is absent or unparsable. */
    public static final long DEFAULT_SWIPE_DURATION_MS = 300L;
    public static final long MAX_SWIPE_DURATION_MS = 5000L;

    public static long swipeDurationMs(Map<String, String> params) {
        Long parsed = parseLongOrNull(params.get("duration"));
        if (parsed == null) {
            return DEFAULT_SWIPE_DURATION_MS;
        }
        return Math.max(1L, Math.min(MAX_SWIPE_DURATION_MS, parsed));
    }

    private static Long parseLongOrNull(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static final String CONSTRAINT_SCREEN_ON = "screen_on";
    public static final String CONSTRAINT_SCREEN_OFF = "screen_off";
    public static final String CONSTRAINT_WIFI_ON = "wifi_on";
    public static final String CONSTRAINT_WIFI_OFF = "wifi_off";
    public static final String CONSTRAINT_BLUETOOTH_ON = "bluetooth_on";
    public static final String CONSTRAINT_BLUETOOTH_OFF = "bluetooth_off";
    public static final String CONSTRAINT_CHARGING = "charging";
    public static final String CONSTRAINT_DISCHARGING = "discharging";
    public static final String CONSTRAINT_IN_PHONE_CALL = "in_phone_call";
    public static final String CONSTRAINT_NOT_IN_PHONE_CALL = "not_in_phone_call";
    public static final String CONSTRAINT_FLASHLIGHT_ON = "flashlight_on";
    public static final String CONSTRAINT_FLASHLIGHT_OFF = "flashlight_off";
    public static final String CONSTRAINT_APP_IN_FOREGROUND = "app_in_foreground";
    public static final String CONSTRAINT_APP_NOT_IN_FOREGROUND = "app_not_in_foreground";
    public static final String CONSTRAINT_MEDIA_IS_PLAYING = "media_is_playing";
    public static final String CONSTRAINT_NO_MEDIA_PLAYING = "no_media_playing";
    public static final String CONSTRAINT_BLUETOOTH_DEVICE_CONNECTED = "bluetooth_device_connected";
    public static final String CONSTRAINT_BLUETOOTH_DEVICE_DISCONNECTED = "bluetooth_device_disconnected";
    public static final String CONSTRAINT_SCREEN_ORIENTATION = "screen_orientation";
    public static final String CONSTRAINT_DARK_MODE_ON = "dark_mode_on";
    public static final String CONSTRAINT_DARK_MODE_OFF = "dark_mode_off";
    public static final String CONSTRAINT_CONNECTED_TO_WIFI_NETWORK = "connected_to_wifi_network";
    public static final String CONSTRAINT_DISCONNECTED_FROM_WIFI_NETWORK = "disconnected_from_wifi_network";
    public static final String CONSTRAINT_KEYBOARD_SHOWING = "keyboard_showing";
    public static final String CONSTRAINT_KEYBOARD_NOT_SHOWING = "keyboard_not_showing";
    public static final String CONSTRAINT_DEVICE_LOCKED = "device_locked";
    public static final String CONSTRAINT_DEVICE_UNLOCKED = "device_unlocked";
    public static final String CONSTRAINT_LOCK_SCREEN_SHOWING = "lock_screen_showing";
    public static final String CONSTRAINT_NO_APP_OPEN = "no_app_open";
    public static final String CONSTRAINT_LOCK_SCREEN_NOT_SHOWING = "lock_screen_not_showing";
    public static final String CONSTRAINT_PHONE_RINGING = "phone_ringing";
    public static final String CONSTRAINT_BATTERY_SAVER_ON = "battery_saver_on";
    public static final String CONSTRAINT_BATTERY_SAVER_OFF = "battery_saver_off";
    public static final String CONSTRAINT_CHARGING_WIRED = "charging_wired";
    public static final String CONSTRAINT_CHARGING_WIRELESS = "charging_wireless";
    public static final String CONSTRAINT_BATTERY_ABOVE = "battery_above";
    public static final String CONSTRAINT_BATTERY_BELOW = "battery_below";
    public static final String CONSTRAINT_LOCATION_ON = "location_on";
    public static final String CONSTRAINT_LOCATION_OFF = "location_off";
    public static final String CONSTRAINT_TIME = "time";
    public static final String CONSTRAINT_DAY_OF_WEEK = "day_of_week";
    public static final String CONSTRAINT_MOBILE_DATA_ON = "mobile_data_on";
    public static final String CONSTRAINT_MOBILE_DATA_OFF = "mobile_data_off";
    public static final String CONSTRAINT_AIRPLANE_MODE_ON = "airplane_mode_on";
    public static final String CONSTRAINT_AIRPLANE_MODE_OFF = "airplane_mode_off";
    public static final String CONSTRAINT_RINGER_NORMAL = "ringer_normal";
    public static final String CONSTRAINT_RINGER_VIBRATE = "ringer_vibrate";
    public static final String CONSTRAINT_RINGER_SILENT = "ringer_silent";
    public static final String CONSTRAINT_DND_ON = "dnd_on";
    public static final String CONSTRAINT_DND_OFF = "dnd_off";
    public static final String CONSTRAINT_HEADPHONES_CONNECTED = "headphones_connected";
    public static final String CONSTRAINT_HEADPHONES_DISCONNECTED = "headphones_disconnected";
    public static final String CONSTRAINT_NOTIFICATION_RECEIVED = "notification_received";
    public static final String CONSTRAINT_NOTIFICATION_WAITING = "notification_waiting";
    public static final String CONSTRAINT_RSS_NEW_ITEM = "rss_new_item";
    public static final String CONSTRAINT_CALENDAR_EVENT_ACTIVE = "calendar_event_active";
    public static final String CONSTRAINT_AT_TIME = "at_time";
    public static final String CONSTRAINT_INTERVAL = "interval";
    public static final String CONSTRAINT_APP_PLAYING_MEDIA = "app_playing_media";
    public static final String CONSTRAINT_APP_NOT_PLAYING_MEDIA = "app_not_playing_media";
    public static final String CONSTRAINT_INPUT_METHOD_CHOSEN = "input_method_chosen";
    public static final String CONSTRAINT_INPUT_METHOD_NOT_CHOSEN = "input_method_not_chosen";
    public static final String CONSTRAINT_PHYSICAL_ORIENTATION = "physical_orientation";
    /** Per-script "at most once every N minutes"; BridgeMain gates it, the evaluator never blocks on it. */
    public static final String CONSTRAINT_COOLDOWN = "cooldown";
    public static final String CONSTRAINT_MODE_IS = "mode_is";
    /** The app decides in/out and writes only that, as {@link #PARAM_INSIDE}; absent = not known. */
    public static final String CONSTRAINT_AT_PLACE = "at_place";
    public static final String PARAM_INSIDE = "inside";

    public final int port;
    /** The app's package, used for the battery-optimisation whitelist. */
    public final String packageName;
    public final boolean globallyEnabled;
    /** Whether the app can read UsageEvents; shell privileges must not bypass this limitation. */
    public final boolean foregroundReadable;
    public final boolean capsuleFeedbackEnabled;
    public final long doublePressWindowMs;
    public final long longPressThresholdMs;
    public final List<Script> scripts;
    /** Global haptic defaults; an old config without them gets the app's own (on, 60 ms). */
    public final boolean vibrateOnTrigger;
    public final long hapticDurationMs;
    /**
     * Settings → Sensitive apps, active ones only: package → {@link SensitiveApps#DEV} |
     * {@link SensitiveApps#A11Y} | {@link SensitiveApps#WIFI}.
     */
    public final Map<String, Integer> sensitiveApps;
    /** The app changes it on "Restore now"; a change, never the value, asks for the switches back. */
    public final long sensitiveRestoreNonce;

    public static final class Trigger {
        public final List<Integer> keyCodes;
        public final String pressType;
        /** Null defers to the config-wide default; see {@link #doublePressWindowFor}. */
        public final Long doublePressWindowMs;
        public final Long longPressThresholdMs;
        /** Only on a {@link #PRESS_PATTERN} trigger, which is always one key. */
        public final PressPattern pattern;
        /** "Only while held": only on a {@link #PRESS_LONG} trigger; see {@link #heldOn}. */
        public final boolean whileHeld;
        /** Only on a {@link #PRESS_MULTI} trigger (one key): how many presses; 0 otherwise. */
        public final int presses;

        Trigger(List<Integer> keyCodes, String pressType, Long doublePressWindowMs, Long longPressThresholdMs,
                PressPattern pattern) {
            this(keyCodes, pressType, doublePressWindowMs, longPressThresholdMs, pattern, false, 0);
        }

        Trigger(List<Integer> keyCodes, String pressType, Long doublePressWindowMs, Long longPressThresholdMs,
                PressPattern pattern, boolean whileHeld, int presses) {
            this.keyCodes = keyCodes;
            this.pressType = pressType;
            this.doublePressWindowMs = doublePressWindowMs;
            this.longPressThresholdMs = longPressThresholdMs;
            this.pattern = pattern;
            this.whileHeld = whileHeld && PRESS_LONG.equals(pressType);
            this.presses = PRESS_MULTI.equals(pressType) ? presses : 0;
        }

        /** The key this trigger listens to: the code itself, or the chord id for several keys. */
        int keyId() {
            return ChordTracker.triggerKeyId(keyCodes);
        }
    }

    public static final class Action {
        public final String type;
        public final Map<String, String> params;
        /** Optional per-action "Only if" conditions evaluated live right before this step runs. */
        public final List<Constraint> constraints;
        /** "Any" instead of "All" over {@link #constraints}; see {@link ConstraintMatch}. */
        public final boolean matchAny;

        Action(String type, Map<String, String> params) {
            this(type, params, Collections.<Constraint>emptyList(), false);
        }

        Action(String type, Map<String, String> params, List<Constraint> constraints, boolean matchAny) {
            this.type = type;
            this.params = params;
            this.constraints = constraints;
            this.matchAny = matchAny && !constraints.isEmpty();
        }
    }

    /** The Wait action's ceiling, shared by the app's executor and editor and the bridge: one hour. */
    public static final long MAX_WAIT_MS = 60L * 60_000L;
    /** The old ceiling. A longer Wait would hold every other key press behind it on the shared queue. */
    static final long QUEUE_WAIT_MS = 5_000L;

    /** A Wait's duration clamped to 0..[MAX_WAIT_MS]; null when it does not parse. */
    public static Long waitMs(String duration) {
        if (duration == null) return null;
        try {
            return Math.max(0L, Math.min(MAX_WAIT_MS, Long.parseLong(duration.trim())));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** True when [actions] holds a Wait longer than [QUEUE_WAIT_MS]: that chain runs on a thread of its own. */
    static boolean waitsLong(List<Action> actions) {
        // A Wait inside a Repeat waits once per repetition.
        int[] runs = ActionBlocks.maxRuns(actions, a -> a.type, a -> a.params.get("count"));
        for (int i = 0; i < actions.size(); i++) {
            Action action = actions.get(i);
            if (!ACTION_DELAY.equals(action.type)) continue;
            Long wait = waitMs(action.params.get("duration"));
            if (wait != null && wait * runs[i] > QUEUE_WAIT_MS) return true;
        }
        return false;
    }

    public static final class Constraint {
        public final String type;
        public final Map<String, String> params;

        Constraint(String type, Map<String, String> params) {
            this.type = type;
            this.params = params;
        }
    }

    public static final class Script {
        public final String id;
        public final String name;
        public final boolean enabled;
        public final List<Trigger> triggers;
        public final List<Action> actions;
        public final List<Constraint> constraints;
        /** Null defers to the config-wide default; see {@link BridgeConfig#shouldVibrate}. */
        public final Boolean vibrateOnTrigger;
        public final Long hapticDurationMs;
        /** A {@link BuzzPattern}; null or blank falls back to one buzz of {@link #hapticDurationMs}. */
        public final String hapticPattern;
        /** "Any" instead of "All" over {@link #constraints}; see {@link ConstraintMatch}. */
        public final boolean matchAny;
        /** "When you let go" of an "Only while held" press; see {@link HeldPresses}. Empty otherwise. */
        public final List<Action> endActions;

        Script(String id, String name, boolean enabled, List<Trigger> triggers, List<Action> actions,
               List<Constraint> constraints, Boolean vibrateOnTrigger, Long hapticDurationMs, String hapticPattern,
               boolean matchAny, List<Action> endActions) {
            this.matchAny = matchAny;
            this.endActions = endActions;
            this.vibrateOnTrigger = vibrateOnTrigger;
            this.hapticDurationMs = hapticDurationMs;
            this.hapticPattern = hapticPattern;
            this.id = id;
            this.name = name;
            this.enabled = enabled;
            this.triggers = triggers;
            this.actions = actions;
            this.constraints = constraints;
        }
    }

    private BridgeConfig(int port, String packageName, boolean globallyEnabled,
                         long doublePressWindowMs, long longPressThresholdMs, List<Script> scripts,
                         boolean vibrateOnTrigger, long hapticDurationMs, boolean capsuleFeedbackEnabled,
                         boolean foregroundReadable, Map<String, Integer> sensitiveApps, long sensitiveRestoreNonce) {
        this.sensitiveApps = sensitiveApps;
        this.sensitiveRestoreNonce = sensitiveRestoreNonce;
        this.foregroundReadable = foregroundReadable;
        this.capsuleFeedbackEnabled = capsuleFeedbackEnabled;
        this.vibrateOnTrigger = vibrateOnTrigger;
        this.hapticDurationMs = hapticDurationMs;
        this.port = port;
        this.packageName = packageName;
        this.globallyEnabled = globallyEnabled;
        this.doublePressWindowMs = doublePressWindowMs;
        this.longPressThresholdMs = longPressThresholdMs;
        this.scripts = scripts;
    }

    /**
     * "Resume mapping" and "Toggle mapping" are the only way back from a global pause, so a shortcut
     * carrying one still runs while paused; every other shortcut stays off. The app's
     * {@code ShortcutScript.isLive} calls this too, so both sides pick the same shortcuts.
     */
    public static boolean resumesMapping(String actionType) {
        return ACTION_RESUME_MAPPING.equals(actionType) || ACTION_TOGGLE_MAPPING.equals(actionType);
    }

    /** [scriptId]'s "When you let go" actions on [keyId], or none when it is gone, paused, or no longer held there. */
    List<Action> letGo(String scriptId, int keyId) {
        for (Script script : scripts) {
            if (script.id.equals(scriptId)) {
                return isLive(script) && heldOn(script, keyId) ? script.endActions : Collections.<Action>emptyList();
            }
        }
        return Collections.emptyList();
    }

    /** Enabled, and mapping is on or the script can turn it back on ({@link #resumesMapping}). */
    private boolean isLive(Script script) {
        if (!script.enabled) return false;
        if (globallyEnabled) return true;
        for (Action action : script.actions) {
            if (resumesMapping(action.type)) return true;
        }
        return false;
    }

    /** Live scripts ({@link #isLive}) with a trigger for this key id (a key code, or a chord id) and press type. */
    public List<Script> scriptsFor(int keyId, String pressType) {
        return scriptsFor(keyId, pressType, null);
    }

    /**
     * As above; a {@link #PRESS_PATTERN} gesture matches only triggers carrying that [pattern], a
     * {@link #PRESS_MULTI} one only triggers of its count (the [pattern]'s presses).
     */
    public List<Script> scriptsFor(int keyId, String pressType, PressPattern pattern) {
        List<Script> matched = new ArrayList<>();
        for (Script script : scripts) {
            if (!isLive(script)) {
                continue;
            }
            for (Trigger trigger : script.triggers) {
                if (trigger.keyId() == keyId && trigger.pressType.equals(pressType)
                        && (!PRESS_PATTERN.equals(pressType) || trigger.pattern.equals(pattern))
                        && (!PRESS_MULTI.equals(pressType) || (pattern != null && trigger.presses == pattern.presses()))) {
                    matched.add(script);
                    break;
                }
            }
        }
        return matched;
    }

    /**
     * "Only while held": [script]'s long press on [keyId] runs only until the key is let go. The bridge
     * runs and undoes its share itself ({@link HeldPresses}); its TRIGGER (held) and RELEASE lines let
     * the app do the same for the app-only share. Mirrors ShortcutScript.heldOn in the app.
     */
    public static boolean heldOn(Script script, int keyId) {
        for (Trigger trigger : script.triggers) {
            if (trigger.whileHeld && trigger.keyId() == keyId) return true;
        }
        return false;
    }

    /**
     * What {@link PatternTracker} resolves [keyId] against, or null when no live script has a pattern
     * or a multi press on it, so the key stays on {@link PressTimingMachine}. Live, as chords are: a
     * paused pattern shortcut must not change how the key's other presses time. A multi press is a
     * {@link PressPattern#multi} of the key's own timing. Mirrors the app's patternSetupFor, in the
     * same trigger order.
     */
    public PatternTracker.Setup patternSetup(int keyId) {
        List<PressPattern> patterns = new ArrayList<>();
        long doubleWindow = doublePressWindowFor(keyId);
        long longThreshold = longPressThresholdFor(keyId);
        for (Script script : scripts) {
            if (!isLive(script)) continue;
            for (Trigger trigger : script.triggers) {
                if (trigger.keyId() != keyId) continue;
                PressPattern pattern = trigger.presses > 0
                        ? PressPattern.multi(trigger.presses, doubleWindow, longThreshold) : trigger.pattern;
                if (pattern != null && !patterns.contains(pattern)) patterns.add(pattern);
            }
        }
        if (patterns.isEmpty()) return null;
        return new PatternTracker.Setup(pressTypesFor(keyId).contains(PRESS_DOUBLE),
                doubleWindow, longThreshold, Collections.unmodifiableList(patterns));
    }

    /**
     * True when at least one live script ({@link #isLive}) listens to this key, alone or as a chord
     * member, regardless of press type.
     */
    public boolean isMappedKey(int keyCode) {
        for (Script script : scripts) {
            if (!isLive(script)) {
                continue;
            }
            for (Trigger trigger : script.triggers) {
                if (trigger.keyCodes.contains(keyCode)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Distinct key sets of every enabled multi-key trigger, canonical (sorted). */
    public List<List<Integer>> chords() {
        return ChordTracker.chordsOf(triggerKeyLists());
    }

    /** Keys that are a one-key shortcut of an enabled script, see {@link ChordTracker#soloKeysOf}. */
    public java.util.Set<Integer> soloKeys() {
        return ChordTracker.soloKeysOf(triggerKeyLists());
    }

    private List<List<Integer>> triggerKeyLists() {
        List<List<Integer>> lists = new ArrayList<>();
        for (Script script : scripts) {
            if (!isLive(script)) {
                continue;
            }
            for (Trigger trigger : script.triggers) {
                lists.add(trigger.keyCodes);
            }
        }
        return lists;
    }

    /**
     * Mirrors the Kotlin {@code resolveTimingForKey} in {@code app/src/main/java/com/example/data/
     * ScriptTiming.kt} exactly: the first explicit override on a trigger of the matching press
     * type wins, then the first explicit override on any trigger for that key, then the config
     * default. The two must never diverge, since a script authored in the app is later matched by
     * this process. {@code keyId} is a key code or a chord id ({@link ChordTracker#chordId}).
     */
    // Mirrors app/src/main/java/com/example/data/KeyModels.kt's TriggerTimingSpecs exactly.
    private static final long DOUBLE_WINDOW_MIN = 150L, DOUBLE_WINDOW_MAX = 750L, DOUBLE_WINDOW_STEP = 50L;
    private static final long LONG_THRESHOLD_MIN = 300L, LONG_THRESHOLD_MAX = 1500L, LONG_THRESHOLD_STEP = 100L;

    public long doublePressWindowFor(int keyId) {
        List<Trigger> triggersForKey = triggersForKeyLocked(keyId);
        Long fromMatchingType = firstOverride(triggersForKey, PRESS_DOUBLE, true);
        Long resolved = fromMatchingType != null ? fromMatchingType : firstOverride(triggersForKey, null, true);
        long value = resolved != null ? resolved : doublePressWindowMs;
        return normalize(value, DOUBLE_WINDOW_MIN, DOUBLE_WINDOW_MAX, DOUBLE_WINDOW_STEP);
    }

    public long longPressThresholdFor(int keyId) {
        List<Trigger> triggersForKey = triggersForKeyLocked(keyId);
        Long fromMatchingType = firstOverride(triggersForKey, PRESS_LONG, false);
        Long resolved = fromMatchingType != null ? fromMatchingType : firstOverride(triggersForKey, null, false);
        long value = resolved != null ? resolved : longPressThresholdMs;
        return normalize(value, LONG_THRESHOLD_MIN, LONG_THRESHOLD_MAX, LONG_THRESHOLD_STEP);
    }

    /** Mirrors normalizeTimingValue in app/src/main/java/com/example/data/KeyModels.kt exactly. */
    private static long normalize(long value, long min, long max, long step) {
        long clamped = Math.max(min, Math.min(max, value));
        long snapped = min + ((clamped - min + step / 2) / step) * step;
        return Math.max(min, Math.min(max, snapped));
    }

    /** Mirrors resolveVibrateForScript in app/.../data/ScriptTiming.kt exactly. */
    public boolean shouldVibrate(Script script) {
        return script.vibrateOnTrigger != null ? script.vibrateOnTrigger : vibrateOnTrigger;
    }

    /** Mirrors resolveHapticDurationForScript in app/.../data/ScriptTiming.kt exactly. */
    public long hapticDurationFor(Script script) {
        long value = script.hapticDurationMs != null ? script.hapticDurationMs : hapticDurationMs;
        return normalize(value, 20L, 200L, 10L); // TriggerTimingSpecs.hapticDuration
    }

    /** Mirrors resolveHapticPatternForScript in app/.../data/ScriptTiming.kt exactly. */
    public List<Long> hapticPatternFor(Script script) {
        List<Long> pattern = BuzzPattern.parse(script.hapticPattern);
        return pattern.isEmpty() ? Collections.singletonList(hapticDurationFor(script)) : pattern;
    }

    /** Press types of the enabled triggers on {@code keyId}, for {@link PressTimingMachine#singlePressAt}. Mirrors KeyGestureFeed. */
    public java.util.Set<String> pressTypesFor(int keyId) {
        java.util.Set<String> types = new java.util.HashSet<>();
        for (Trigger trigger : triggersForKeyLocked(keyId)) {
            types.add(trigger.pressType);
        }
        return types;
    }

    /** Enabled triggers whose key id (a key code, or a chord id) equals {@code keyId}. */
    private List<Trigger> triggersForKeyLocked(int keyId) {
        List<Trigger> result = new ArrayList<>();
        for (Script script : scripts) {
            if (!script.enabled) {
                continue;
            }
            for (Trigger trigger : script.triggers) {
                if (trigger.keyId() == keyId) {
                    result.add(trigger);
                }
            }
        }
        return result;
    }

    private static Long firstOverride(List<Trigger> triggers, String pressType, boolean wantDoubleWindow) {
        for (Trigger trigger : triggers) {
            if (pressType != null && !pressType.equals(trigger.pressType)) {
                continue;
            }
            Long value = wantDoubleWindow ? trigger.doublePressWindowMs : trigger.longPressThresholdMs;
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    public static BridgeConfig read(File file) throws Exception {
        return parse(readFully(file));
    }

    /**
     * The bridge's read: [file] taken only when the {@link BridgeProtocol#CONFIG_MAC_NAME} beside it
     * is its {@link BridgeAuth#configMac} under [token]. One read of the document is both checked and
     * parsed, so a rewrite in between cannot slip through.
     */
    public static BridgeConfig readSigned(File file, String token) throws Exception {
        String json = readFully(file);
        String mac = readFully(new File(file.getParentFile(), BridgeProtocol.CONFIG_MAC_NAME)).trim();
        if (!BridgeAuth.matches(BridgeAuth.configMac(token, json), mac)) {
            throw new java.io.IOException("Config signature does not match");
        }
        return parse(json);
    }

    private static BridgeConfig parse(String json) throws Exception {
        JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (org.json.JSONException e) {
            // Its message quotes the whole document: the user's commands.
            throw new java.io.IOException("Config is not valid JSON");
        }

        int port = root.optInt("port", 0);
        String packageName = root.optString("packageName", "");
        boolean globallyEnabled = root.optBoolean("globallyEnabled", true);
        long doubleWindow = root.optLong("doublePressWindowMs", 300L);
        long longThreshold = root.optLong("longPressThresholdMs", 500L);

        List<Script> scripts = new ArrayList<>();
        JSONArray scriptArray = root.optJSONArray("scripts");
        if (scriptArray != null) {
            for (int i = 0; i < scriptArray.length(); i++) {
                Script script = parseScript(scriptArray.optJSONObject(i));
                if (script != null) {
                    scripts.add(script);
                }
            }
        }
        BridgeConfig config = new BridgeConfig(port, packageName, globallyEnabled, doubleWindow, longThreshold,
                Collections.unmodifiableList(scripts),
                root.optBoolean("vibrateOnTrigger", true), root.optLong("hapticDurationMs", 60L),
                root.optBoolean("capsuleFeedbackEnabled", false),
                root.optBoolean("foregroundReadable", false),
                parseSensitiveApps(root.optJSONArray("sensitiveApps"), packageName),
                root.optLong("sensitiveRestoreNonce", 0L));
        config.document = json;
        return config;
    }

    /** The document this config was read from. */
    private String document;

    /**
     * [other] was read from the very same document. KeySnap asks for a reload every time it comes to
     * the front, changed or not: such a reload must not forget the press in progress or let go of an
     * "Only while held" run.
     */
    public boolean sameDocument(BridgeConfig other) {
        return other != null && document != null && document.equals(other.document);
    }

    /**
     * Mirrors BridgePayload's "sensitiveApps": an entry with nothing to hide is dropped. KeySnap's own
     * package [own] never carries {@link SensitiveApps#WIFI}: opening KeySnap must never end the bridge.
     */
    private static Map<String, Integer> parseSensitiveApps(JSONArray array, String own) {
        Map<String, Integer> apps = new LinkedHashMap<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject app = array.optJSONObject(i);
            if (app == null) continue;
            String pkg = app.optString("packageName", "");
            int bits = (app.optBoolean("hideDeveloperOptions", false) ? SensitiveApps.DEV : 0)
                    | (app.optBoolean("hideAccessibility", false) ? SensitiveApps.A11Y : 0)
                    | (app.optBoolean("hideWirelessDebugging", false) && !pkg.equals(own) ? SensitiveApps.WIFI : 0);
            if (!pkg.isEmpty() && bits != 0) apps.put(pkg, bits);
        }
        return Collections.unmodifiableMap(apps);
    }

    /** Actions out of a bare {"actions":[...]} object, as the control port's RUN command sends. */
    public static List<Action> parseActions(String json) throws Exception {
        return parseActions(new JSONObject(json).optJSONArray("actions"));
    }

    private static List<Action> parseActions(JSONArray actionArray) {
        List<Action> actions = new ArrayList<>();
        if (actionArray == null) {
            return actions;
        }
        for (int i = 0; i < actionArray.length(); i++) {
            JSONObject a = actionArray.optJSONObject(i);
            if (a == null) {
                continue;
            }
            String type = a.optString("type", "");
            if (type.isEmpty()) {
                continue;
            }
            Map<String, String> params = new LinkedHashMap<>();
            JSONObject paramsObj = a.optJSONObject("params");
            if (paramsObj != null) {
                java.util.Iterator<String> keys = paramsObj.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    params.put(key, paramsObj.optString(key, ""));
                }
            }
            List<Constraint> actionConstraints = parseConstraints(a.optJSONArray("constraints"));
            boolean actionMatchAny = a.optBoolean("matchAny", false);
            actions.add(new Action(type, params, actionConstraints, actionMatchAny));
        }
        return actions;
    }

    private static List<Constraint> parseConstraints(JSONArray constraintArray) {
        List<Constraint> constraints = new ArrayList<>();
        if (constraintArray != null) {
            for (int i = 0; i < constraintArray.length(); i++) {
                JSONObject c = constraintArray.optJSONObject(i);
                if (c == null) {
                    continue;
                }
                String type = c.optString("type", "");
                if (type.isEmpty()) {
                    continue;
                }
                Map<String, String> params = new LinkedHashMap<>();
                JSONObject paramsObj = c.optJSONObject("params");
                if (paramsObj != null) {
                    java.util.Iterator<String> keys = paramsObj.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        params.put(key, paramsObj.optString(key, ""));
                    }
                }
                constraints.add(new Constraint(type, params));
            }
        }
        return Collections.unmodifiableList(constraints);
    }

    private static Script parseScript(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        String id = obj.optString("id", "");
        if (id.isEmpty()) {
            return null;
        }
        List<Trigger> triggers = new ArrayList<>();
        JSONArray triggerArray = obj.optJSONArray("triggers");
        if (triggerArray != null) {
            for (int i = 0; i < triggerArray.length(); i++) {
                JSONObject t = triggerArray.optJSONObject(i);
                if (t == null) {
                    continue;
                }
                String pressType = t.optString("pressType", "");
                if (!PRESS_SINGLE.equals(pressType) && !PRESS_DOUBLE.equals(pressType)
                        && !PRESS_LONG.equals(pressType) && !PRESS_PATTERN.equals(pressType) && !PRESS_MULTI.equals(pressType)) {
                    continue;
                }
                PressPattern pattern = PRESS_PATTERN.equals(pressType) ? PressPattern.parse(t.optString("pattern", null)) : null;
                List<Integer> keyCodes = new ArrayList<>();
                JSONArray codes = t.optJSONArray("keyCodes");
                if (codes != null) {
                    for (int k = 0; k < codes.length(); k++) {
                        int code = codes.optInt(k, Integer.MIN_VALUE);
                        if (code != Integer.MIN_VALUE && !keyCodes.contains(code)) {
                            keyCodes.add(code);
                        }
                    }
                }
                if (PRESS_PATTERN.equals(pressType) && (pattern == null || keyCodes.size() != 1)) {
                    continue;
                }
                int presses = PRESS_MULTI.equals(pressType) ? t.optInt("presses", 0) : 0;
                if (PRESS_MULTI.equals(pressType)
                        && (presses < PressPattern.MULTI_MIN || presses > PressPattern.MULTI_MAX || keyCodes.size() != 1)) {
                    continue;
                }
                if (!keyCodes.isEmpty()) {
                    Long doubleOverride = t.has("doublePressWindowMs") && !t.isNull("doublePressWindowMs")
                            ? t.optLong("doublePressWindowMs") : null;
                    Long longOverride = t.has("longPressThresholdMs") && !t.isNull("longPressThresholdMs")
                            ? t.optLong("longPressThresholdMs") : null;
                    triggers.add(new Trigger(keyCodes, pressType, doubleOverride, longOverride, pattern,
                            t.optBoolean("whileHeld", false), presses));
                }
            }
        }
        List<Action> actions = parseActions(obj.optJSONArray("actions"));
        List<Constraint> constraints = parseConstraints(obj.optJSONArray("constraints"));
        if (triggers.isEmpty() || actions.isEmpty()) {
            return null;
        }
        return new Script(id, obj.optString("name", "Unnamed script"), obj.optBoolean("enabled", true),
                triggers, actions, constraints,
                obj.has("vibrateOnTrigger") && !obj.isNull("vibrateOnTrigger") ? obj.optBoolean("vibrateOnTrigger") : null,
                obj.has("hapticDurationMs") && !obj.isNull("hapticDurationMs") ? obj.optLong("hapticDurationMs") : null,
                obj.isNull("hapticPattern") ? null : obj.optString("hapticPattern", null),
                obj.optBoolean("matchAny", false),
                // "When you let go" holds no blocks; the app drops them the same way (ActionBlocks.outsideBlocks).
                ActionBlocks.outsideBlocks(parseActions(obj.optJSONArray("endActions")), a -> a.type));
    }

    private static String readFully(File file) throws Exception {
        InputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), Charset.forName("UTF-8"));
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
                // Nothing useful to do while closing a read-only config stream.
            }
        }
    }
}
