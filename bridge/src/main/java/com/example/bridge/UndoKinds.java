package com.example.bridge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What an action changes that KeySnap can put back ("Undo when it ends", "Only while held"), and the
 * actions that put it back. The one mapping both sides use: the app's AutomationUndo and the bridge's
 * {@link HeldPresses} each only read the current values, in the encoding below.
 *
 * <p>Values: FLASHLIGHT, WIFI, BLUETOOTH, BATTERY_SAVER, ALWAYS_ON_DISPLAY, GRAYSCALE "true"/"false";
 * DND the interruption filter (1 all, 2 priority, 3 none, 4 alarms); RINGER the ringer mode (0 silent,
 * 1 vibrate, 2 normal); BRIGHTNESS "raw,mode"; VOLUME_* the stream's index; CHARGE_LIMIT "off" or
 * "on:level"; a learned switch its option's number; RECORDER and VOICE_MEMO "true" while one runs.
 */
public final class UndoKinds {

    private UndoKinds() {}

    /** One setting an action changes. Several actions touching the same one are restored once. */
    public enum Kind {
        FLASHLIGHT, DND, RINGER, BRIGHTNESS, VOLUME_RING, VOLUME_MEDIA, VOLUME_ALARM, VOLUME_NOTIFICATION,
        WIFI, BLUETOOTH, BATTERY_SAVER, ALWAYS_ON_DISPLAY, GRAYSCALE, CHARGE_LIMIT,
        /** A recording or voice memo the action started: only the bridge can tell, so only a release ends it. */
        RECORDER, VOICE_MEMO,
    }

    /** A kind only a held run puts back: the app cannot read it, so "Undo when it ends" does not offer it. */
    public static boolean heldOnly(String key) {
        return Kind.RECORDER.name().equals(key) || Kind.VOICE_MEMO.name().equals(key);
    }

    /** A taught switch is stored as this plus its writes, so it can be read and put back without the learned list. */
    public static final String LEARNED = "learned:";

    /** An action that puts a setting back, as a type and its params. */
    public static final class Step {
        public final String type;
        public final Map<String, String> params;

        Step(String type, Map<String, String> params) {
            this.type = type;
            this.params = Collections.unmodifiableMap(params);
        }

        Step(String type) {
            this(type, Collections.<String, String>emptyMap());
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Step && type.equals(((Step) o).type) && params.equals(((Step) o).params);
        }

        @Override
        public int hashCode() {
            return 31 * type.hashCode() + params.hashCode();
        }

        @Override
        public String toString() {
            return type + params;
        }
    }

    /** What an action of [type] with [params] changes, as a stored key: a {@link Kind}'s name or a learned key; null when it cannot be put back. */
    public static String keyOf(String type, Map<String, String> params) {
        Kind kind = kindOf(type, params);
        if (kind != null) return kind.name();
        String writes = params.get(LearnedSetting.PARAM_WRITES);
        if (LearnedSetting.TYPE.equals(type) && writes != null && LearnedSetting.parse(writes) != null) return LEARNED + writes;
        return null;
    }

    private static Kind kindOf(String type, Map<String, String> params) {
        switch (type) {
            case "toggle_flashlight": case "enable_flashlight": case "disable_flashlight": return Kind.FLASHLIGHT;
            case "toggle_dnd": case "enable_dnd": case "disable_dnd": return Kind.DND;
            case "change_ringer_mode": case "cycle_ringer_mode": return Kind.RINGER;
            case "change_brightness": case "increase_brightness": case "decrease_brightness": return Kind.BRIGHTNESS;
            case "change_volume_stream": return volumeKind(params.get("stream"));
            case "toggle_wifi": case "enable_wifi": case "disable_wifi": return Kind.WIFI;
            case "toggle_bluetooth": case "enable_bluetooth": case "disable_bluetooth": return Kind.BLUETOOTH;
            case "toggle_battery_saver": case "enable_battery_saver": case "disable_battery_saver": return Kind.BATTERY_SAVER;
            case "always_on_display": return Kind.ALWAYS_ON_DISPLAY;
            case "grayscale": return Kind.GRAYSCALE;
            case "charge_limit": return Kind.CHARGE_LIMIT;
            case "record_audio": return Kind.RECORDER;
            case "mind_space_voice_memo": return Kind.VOICE_MEMO;
            default: return null;
        }
    }

    private static Kind volumeKind(String stream) {
        if ("ring".equals(stream)) return Kind.VOLUME_RING;
        if ("media".equals(stream)) return Kind.VOLUME_MEDIA;
        if ("alarm".equals(stream)) return Kind.VOLUME_ALARM;
        if ("notification".equals(stream)) return Kind.VOLUME_NOTIFICATION;
        return null;
    }

    private static String streamOf(Kind kind) {
        switch (kind) {
            case VOLUME_RING: return "ring";
            case VOLUME_MEDIA: return "media";
            case VOLUME_ALARM: return "alarm";
            default: return "notification";
        }
    }

    /** A stored key this class knows: a {@link Kind}'s name or a learned key. */
    public static boolean known(String key) {
        if (key.startsWith(LEARNED)) return true;
        for (Kind kind : Kind.values()) {
            if (kind.name().equals(key)) return true;
        }
        return false;
    }

    /** How long Wi-Fi, Bluetooth and battery saver take to report their new state ({@link #settlesLate}). */
    public static final long SETTLE_MS = 1_500L;

    /** Wi-Fi, Bluetooth and battery saver report their new state a moment after the call. */
    public static boolean settlesLate(Collection<String> keys) {
        return keys.contains(Kind.WIFI.name()) || keys.contains(Kind.BLUETOOTH.name()) || keys.contains(Kind.BATTERY_SAVER.name());
    }

    /** DND as the bridge reads it ({@code zen_mode}: 0 off, 1 priority, 2 none, 3 alarms) in this class's encoding; null when unknown. */
    public static String dndFromZenMode(String zen) {
        switch (String.valueOf(zen).trim()) {
            case "0": return "1";
            case "1": return "2";
            case "2": return "3";
            case "3": return "4";
            default: return null;
        }
    }

    /** The actions that put [key] back to [before]; [scale] turns a raw brightness into change_brightness's 0..255. */
    public static List<Step> restore(String key, String before, BrightnessScale scale) {
        List<Step> steps = new ArrayList<>();
        if (key.startsWith(LEARNED)) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put(LearnedSetting.PARAM_WRITES, key.substring(LEARNED.length()));
            // Before 1.3.5 a learned switch was stored as "true"/"false", now as its option's number.
            params.put(LearnedSetting.PARAM_STATE, "true".equals(before) ? "on" : "false".equals(before) ? "off" : before);
            steps.add(new Step(LearnedSetting.TYPE, params));
            return steps;
        }
        boolean on = "true".equals(before);
        switch (Kind.valueOf(key)) {
            case FLASHLIGHT:
                steps.add(new Step(on ? "enable_flashlight" : "disable_flashlight"));
                break;
            case DND:
                if ("1".equals(before)) steps.add(new Step("disable_dnd"));
                else steps.add(new Step("enable_dnd", one("filter", "4".equals(before) ? "alarms" : "3".equals(before) ? "none" : "priority")));
                break;
            case RINGER:
                steps.add(new Step("change_ringer_mode", one("mode", "0".equals(before) ? "silent" : "1".equals(before) ? "vibrate" : "normal")));
                break;
            case BRIGHTNESS: {
                String[] parts = before.split(",");
                int raw = parseInt(parts[0]);
                int mode = parts.length > 1 ? parseInt(parts[1]) : 0;
                // change_brightness takes 0..255 and scales to this phone; find the value that lands on [raw].
                int legacy = 0;
                for (int i = 1; i <= 255; i++) {
                    if (Math.abs(scale.fromLegacy(i) - raw) < Math.abs(scale.fromLegacy(legacy) - raw)) legacy = i;
                }
                steps.add(new Step("change_brightness", one("value", Integer.toString(legacy))));
                // Setting a level switches auto-brightness off; put it back on if it was.
                if (mode == 1) steps.add(new Step("toggle_auto_brightness"));
                break;
            }
            case VOLUME_RING: case VOLUME_MEDIA: case VOLUME_ALARM: case VOLUME_NOTIFICATION: {
                Map<String, String> params = one("stream", streamOf(Kind.valueOf(key)));
                params.put("value", before);
                steps.add(new Step("change_volume_stream", params));
                break;
            }
            case WIFI:
                steps.add(new Step(on ? "enable_wifi" : "disable_wifi"));
                break;
            case BLUETOOTH:
                steps.add(new Step(on ? "enable_bluetooth" : "disable_bluetooth"));
                break;
            case BATTERY_SAVER:
                steps.add(new Step(on ? "enable_battery_saver" : "disable_battery_saver"));
                break;
            case ALWAYS_ON_DISPLAY:
                steps.add(new Step("always_on_display", one("state", on ? "on" : "off")));
                break;
            case GRAYSCALE:
                steps.add(new Step("grayscale", one("state", on ? "on" : "off")));
                break;
            case CHARGE_LIMIT: {
                if (!before.startsWith("on")) {
                    steps.add(new Step("charge_limit", one("state", "off")));
                    break;
                }
                Map<String, String> params = one("state", "on");
                int colon = before.indexOf(':');
                params.put("level", colon < 0 ? "80" : before.substring(colon + 1));
                steps.add(new Step("charge_limit", params));
                break;
            }
            // Only what the run started is ended; one it stopped is never started again.
            case RECORDER:
                if (!on) steps.add(new Step("record_audio", one("state", "off")));
                break;
            case VOICE_MEMO:
                if (!on) steps.add(new Step("mind_space_voice_memo", one("state", "off")));
                break;
        }
        return steps;
    }

    private static Map<String, String> one(String key, String value) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put(key, value);
        return params;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
