package com.example.bridge;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers whether a single {@link BridgeConfig.Constraint} currently holds, so a script only
 * fires while every constraint on it is satisfied.
 *
 * <p>The bridge has no {@link android.content.Context}, so state is read via the same shell
 * commands the process is already authorized to run (it already shells out for input injection
 * in {@link ShellKeyInjector}). Semantics here must match {@code com.example.service
 * .AndroidConstraintEvaluator} in the app module — both answer the same predicates about real
 * device state, just through different mechanisms.
 *
 * <p>Negated predicates preserve unknown and fail closed. mode_is negation is unsupported.
 * <p>Mode predicates fail closed on unreadable state. Other predicates that cannot read or parse
 * their state answer {@code true}: a constraint the
 * bridge cannot evaluate never blocks a script. {@code no_app_open} is an exception: it needs
 * positive evidence of home or keyguard. The {@code parseX} helpers are package-private so
 * the tests can feed them canned command output.
 */
final class ConstraintEvaluator {

    private final TorchController torch;
    private String homePackage;
    private long homeResolvedAtNanos;
    private boolean homeResolved;
    private static final long HOME_CACHE_NANOS = 30_000_000_000L;
    /** A failed resolve must not stick for the success interval. */
    private static final long HOME_FAILURE_CACHE_NANOS = 1_000_000_000L;
    /** One gesture checks several scripts; reuse the two dumps instead of running them per script. */
    private static final long DUMP_CACHE_NANOS = 300_000_000L;
    private String activitiesCache;
    private long activitiesCacheAtNanos;
    private String policyCache;
    private long policyCacheAtNanos;
    private String audioCache;
    private long audioCacheAtNanos;
    private final BridgeModes modes;
    interface CommandReader { String read(String... command); }
    private final CommandReader knownReader;
    private final java.util.function.Supplier<Boolean> knownTorchState;

    ConstraintEvaluator(TorchController torch) {
        this(torch, null);
    }

    ConstraintEvaluator(TorchController torch, BridgeModes modes) {
        this(torch, modes, ConstraintEvaluator::knownShell);
    }

    ConstraintEvaluator(TorchController torch, BridgeModes modes, CommandReader knownReader) {
        this(torch, modes, knownReader, () -> torch == null ? null : torch.knownState());
    }

    ConstraintEvaluator(TorchController torch, BridgeModes modes, CommandReader knownReader,
                        java.util.function.Supplier<Boolean> knownTorchState) {
        this.knownTorchState = knownTorchState;
        this.torch = torch;
        this.modes = modes;
        this.knownReader = knownReader;
    }

    /** Clears short-lived dumpsys caches so post-delay/post-step action conditions read live state. */
    synchronized void clearCache() {
        activitiesCacheAtNanos = 0L;
        policyCacheAtNanos = 0L;
        audioCacheAtNanos = 0L;
    }

    boolean isSatisfied(BridgeConfig.Constraint constraint) {
        return isSatisfied(constraint, false);
    }

    /**
     * For "Any": true only when the state is read and holds; unknown is false, not "never blocks".
     * Mirrors the app's AndroidConstraintEvaluator.isKnownTrue.
     */
    boolean isKnownTrue(BridgeConfig.Constraint constraint, boolean foregroundReadable) {
        if (ConstraintNegation.requested(constraint.params) || BridgeConfig.CONSTRAINT_MODE_IS.equals(constraint.type)
                || LearnedSetting.CONDITION.equals(constraint.type)) {
            return isSatisfied(constraint, foregroundReadable);
        }
        Boolean state;
        try {
            state = knownState(ConstraintNegation.positiveType(constraint.type), constraint.params, foregroundReadable);
        } catch (RuntimeException e) {
            state = null;
        }
        return Boolean.TRUE.equals(ConstraintNegation.predicate(constraint.type, state));
    }

    boolean isSatisfied(BridgeConfig.Constraint constraint, boolean foregroundReadable) {
        Map<String, String> p = constraint.params;
        if (ConstraintNegation.requested(p)) {
            if (!ConstraintNegation.supported(constraint.type)) return false;
            if (BridgeConfig.CONSTRAINT_COOLDOWN.equals(constraint.type)) return true;
            Boolean state;
            try {
                state = knownState(ConstraintNegation.positiveType(constraint.type), p, foregroundReadable);
            } catch (RuntimeException e) {
                state = null;
            }
            return ConstraintNegation.apply(ConstraintNegation.predicate(constraint.type, state));
        }
        switch (constraint.type) {
            case BridgeConfig.CONSTRAINT_MODE_IS:
                // Never fall through to unknown=true: that would select every mode's shortcut.
                return modes != null && modes.matches(p);
            case BridgeConfig.CONSTRAINT_SCREEN_ON:
                return isScreenOn();
            case BridgeConfig.CONSTRAINT_SCREEN_OFF:
                return !isScreenOn();
            case BridgeConfig.CONSTRAINT_WIFI_ON:
                return isWifiOn();
            case BridgeConfig.CONSTRAINT_WIFI_OFF:
                return !isWifiOn();
            case BridgeConfig.CONSTRAINT_BLUETOOTH_ON:
                return isBluetoothOn();
            case BridgeConfig.CONSTRAINT_BLUETOOTH_OFF:
                return !isBluetoothOn();
            case BridgeConfig.CONSTRAINT_CHARGING:
                return isCharging();
            case BridgeConfig.CONSTRAINT_DISCHARGING:
                return !isCharging();
            case BridgeConfig.CONSTRAINT_IN_PHONE_CALL:
                return isInPhoneCall();
            case BridgeConfig.CONSTRAINT_NOT_IN_PHONE_CALL:
                return !isInPhoneCall();
            case BridgeConfig.CONSTRAINT_FLASHLIGHT_ON:
                return torch.isOn();
            case BridgeConfig.CONSTRAINT_FLASHLIGHT_OFF:
                return !torch.isOn();
            case BridgeConfig.CONSTRAINT_APP_IN_FOREGROUND:
                return !foregroundReadable || parseAppInForeground(activitiesDump(), p.get("packageName"));
            case BridgeConfig.CONSTRAINT_APP_NOT_IN_FOREGROUND:
                return !foregroundReadable || !parseAppInForeground(activitiesDump(), p.get("packageName"));
            case BridgeConfig.CONSTRAINT_MEDIA_IS_PLAYING:
                return isMediaPlaying();
            case BridgeConfig.CONSTRAINT_NO_MEDIA_PLAYING:
                return !isMediaPlaying();
            case BridgeConfig.CONSTRAINT_BLUETOOTH_DEVICE_CONNECTED:
                return isBluetoothDeviceConnected(p.get("address"), p.get("name"));
            case BridgeConfig.CONSTRAINT_BLUETOOTH_DEVICE_DISCONNECTED:
                return !isBluetoothDeviceConnected(p.get("address"), p.get("name"));
            case BridgeConfig.CONSTRAINT_SCREEN_ORIENTATION:
                return isOrientation(p.get("orientation"));
            case BridgeConfig.CONSTRAINT_DARK_MODE_ON:
                return isDarkMode();
            case BridgeConfig.CONSTRAINT_DARK_MODE_OFF:
                return !isDarkMode();
            case BridgeConfig.CONSTRAINT_CONNECTED_TO_WIFI_NETWORK:
                return isConnectedToWifi(p.get("ssid"));
            case BridgeConfig.CONSTRAINT_DISCONNECTED_FROM_WIFI_NETWORK:
                return !isConnectedToWifi(p.get("ssid"));
            case BridgeConfig.CONSTRAINT_KEYBOARD_SHOWING:
                return isKeyboardShowing();
            case BridgeConfig.CONSTRAINT_KEYBOARD_NOT_SHOWING:
                return !isKeyboardShowing();
            case BridgeConfig.CONSTRAINT_DEVICE_LOCKED:
                return isDeviceLocked();
            case BridgeConfig.CONSTRAINT_DEVICE_UNLOCKED:
                return !isDeviceLocked();
            case BridgeConfig.CONSTRAINT_LOCK_SCREEN_SHOWING:
                return parseLockScreenShowing(policyDump());
            case BridgeConfig.CONSTRAINT_NO_APP_OPEN: {
                if (!foregroundReadable) return false;
                String audio = cachedAudio(System.nanoTime(), true, "");
                if (parseAudioMode(audio) == null || parsePhoneRinging(audio) || parseInPhoneCall(audio)) return false;
                String activities = activitiesDump();
                String policy = policyDump();
                if (Boolean.TRUE.equals(keyguardLockedForNoAppOpen(policy, activities))) {
                    return Boolean.FALSE.equals(parseKeyguardOccluded(policy, activities));
                }
                return isHomeInForeground(parseResumedPackage(activities), defaultHomePackage());
            }
            case BridgeConfig.CONSTRAINT_LOCK_SCREEN_NOT_SHOWING:
                return !parseLockScreenShowing(policyDump());
            case BridgeConfig.CONSTRAINT_PHONE_RINGING:
                return parsePhoneRinging(cachedAudio(System.nanoTime(), true, ""));
            case BridgeConfig.CONSTRAINT_BATTERY_SAVER_ON:
                return parseSettingOn(shell("settings", "get", "global", "low_power"));
            case BridgeConfig.CONSTRAINT_BATTERY_SAVER_OFF:
                return !parseSettingOn(shell("settings", "get", "global", "low_power"));
            case BridgeConfig.CONSTRAINT_CHARGING_WIRED:
                return parseChargingWired(shell("dumpsys", "battery"));
            case BridgeConfig.CONSTRAINT_CHARGING_WIRELESS:
                return parseChargingWireless(shell("dumpsys", "battery"));
            case BridgeConfig.CONSTRAINT_BATTERY_ABOVE:
                return isBatteryAbove(p.get("percent"), true);
            case BridgeConfig.CONSTRAINT_BATTERY_BELOW:
                return isBatteryAbove(p.get("percent"), false);
            case BridgeConfig.CONSTRAINT_LOCATION_ON:
                return isLocationOn();
            case BridgeConfig.CONSTRAINT_LOCATION_OFF:
                return !isLocationOn();
            case BridgeConfig.CONSTRAINT_TIME:
                return isWithinTime(p.get("start"), p.get("end"), LocalTime.now());
            case BridgeConfig.CONSTRAINT_DAY_OF_WEEK:
                return isDayOfWeek(p.get("days"), LocalDate.now().getDayOfWeek());
            case BridgeConfig.CONSTRAINT_MOBILE_DATA_ON:
                return isMobileDataOn();
            case BridgeConfig.CONSTRAINT_MOBILE_DATA_OFF:
                return !isMobileDataOn();
            case BridgeConfig.CONSTRAINT_AIRPLANE_MODE_ON:
                return isAirplaneModeOn();
            case BridgeConfig.CONSTRAINT_AIRPLANE_MODE_OFF:
                return !isAirplaneModeOn();
            case BridgeConfig.CONSTRAINT_RINGER_NORMAL:
                return isRingerMode("2");
            case BridgeConfig.CONSTRAINT_RINGER_VIBRATE:
                return isRingerMode("1");
            case BridgeConfig.CONSTRAINT_RINGER_SILENT:
                return isRingerMode("0");
            case BridgeConfig.CONSTRAINT_DND_ON:
                return isDndOn();
            case BridgeConfig.CONSTRAINT_DND_OFF:
                return !isDndOn();
            case BridgeConfig.CONSTRAINT_HEADPHONES_CONNECTED:
                return parseHeadphonesConnected(shell("dumpsys", "audio"));
            case BridgeConfig.CONSTRAINT_HEADPHONES_DISCONNECTED:
                return !parseHeadphonesConnected(shell("dumpsys", "audio"));
            case BridgeConfig.CONSTRAINT_APP_PLAYING_MEDIA:
            case BridgeConfig.CONSTRAINT_INPUT_METHOD_CHOSEN:
            case BridgeConfig.CONSTRAINT_PHYSICAL_ORIENTATION:
                // One reader for both paths; unknown never blocks.
                return !Boolean.FALSE.equals(knownState(constraint.type, p, foregroundReadable));
            case BridgeConfig.CONSTRAINT_APP_NOT_PLAYING_MEDIA:
            case BridgeConfig.CONSTRAINT_INPUT_METHOD_NOT_CHOSEN:
                return !Boolean.TRUE.equals(knownState(ConstraintNegation.positiveType(constraint.type), p, foregroundReadable));
            case BridgeConfig.CONSTRAINT_NOTIFICATION_RECEIVED:
            case BridgeConfig.CONSTRAINT_NOTIFICATION_WAITING:
            case BridgeConfig.CONSTRAINT_RSS_NEW_ITEM:
            case BridgeConfig.CONSTRAINT_CALENDAR_EVENT_ACTIVE:
            case BridgeConfig.CONSTRAINT_AT_TIME:
            case BridgeConfig.CONSTRAINT_INTERVAL:
                // App-only (ScriptConstraintCatalog.AUTOMATION_ONLY): this process has no
                // notification listener, feed reader, calendar provider, or alarm pulse. Answering
                // false instead of "unknown never blocks" ensures neither a script nor a per-action
                // step gated on one can ever run unconditionally on the bridge.
                return false;
            case BridgeConfig.CONSTRAINT_AT_PLACE:
                // Unknown is not "here", as in the app: a place shortcut never fires on a guess.
                return Boolean.TRUE.equals(knownPlaceSide(p));
            case BridgeConfig.CONSTRAINT_COOLDOWN:
                // Needs the script's run history; BridgeMain.cooldownAllows gates it per script.
                return true;
            case LearnedSetting.CONDITION:
                // Fails closed like mode_is: "Refresh rate is High" and "… is Standard" pick between shortcuts.
                return Boolean.TRUE.equals(learnedHolds(p));
            default:
                // A constraint type that isn't AVAILABLE never blocks a script.
                return true;
        }
    }

    /** Reads the taught key through [knownReader], which logs nothing: learned keys stay out of bridge.log. */
    Boolean learnedHolds(Map<String, String> p) {
        return LearnedSetting.holds(p, new PresetSettings.Store() {
            public String get(String namespace, String key) {
                String out = knownReader.read("settings", "get", namespace, key);
                return out == null ? "null" : out.trim();
            }

            public boolean put(String namespace, String key, String value) {
                return false;
            }
        });
    }

    static Boolean knownPlaceSide(Map<String, String> p) {
        String inside = p.get(BridgeConfig.PARAM_INSIDE);
        return "true".equals(inside) ? Boolean.TRUE : "false".equals(inside) ? Boolean.FALSE : null;
    }

    /** Strict reads for negation only. A recognized field, not an empty/error dump, proves false. */
    private Boolean knownState(String type, Map<String, String> p, boolean foregroundReadable) {
        String out;
        switch (type) {
            case "screen_on":
                out = knownReader.read("dumpsys", "power");
                if (!has(out, "mWakefulness=(Awake|Asleep|Dozing|Dreaming)\\b")) return null;
                return parseScreenOn(out);
            case "wifi_on": return knownSetting("wifi_on", 1);
            case "bluetooth_on": return knownSetting("bluetooth_on", 1);
            case "mobile_data_on": return knownSetting("mobile_data", 1);
            case "airplane_mode_on": return knownSetting("airplane_mode_on", 1);
            case "battery_saver_on": return knownSetting("low_power", 1);
            case "charging":
                out = knownReader.read("dumpsys", "battery");
                return has(out, "status:\\s*[1-5]\\b") ? parseCharging(out) : null;
            case "in_phone_call": case "phone_ringing":
                out = knownReader.read("dumpsys", "audio");
                if (parseAudioMode(out) == null) return null;
                return "phone_ringing".equals(type) ? parsePhoneRinging(out) : parseInPhoneCall(out);
            case "flashlight_on": return knownTorchState.get();
            case BridgeConfig.CONSTRAINT_AT_PLACE: return knownPlaceSide(p);
            case "app_in_foreground":
                if (!foregroundReadable || blank(p.get("packageName"))) return null;
                String resumed = parseResumedPackage(knownReader.read("dumpsys", "activity", "activities"));
                return resumed == null ? null : resumed.equals(p.get("packageName").trim());
            case "media_is_playing":
                out = knownReader.read("dumpsys", "media_session");
                return has(out, "(?i)MEDIA SESSION SERVICE|MediaSessionService|Sessions Stack|PlaybackState") ? parseMediaPlaying(out) : null;
            case "bluetooth_device_connected":
                if (blank(p.get("address")) && blank(p.get("name"))) return null;
                out = knownReader.read("dumpsys", "bluetooth_manager");
                // A row for this device carries explicit ACL Y/N evidence. An absent device is unknown.
                String address = p.get("address");
                String name = p.get("name");
                for (String line : out.split("\\n")) {
                    if (!has(line, "\\[ACL [^\\]]*\\]")) continue;
                    String upper = line.toUpperCase(Locale.ROOT);
                    boolean match = !blank(address) && (upper.contains(address.trim().toUpperCase(Locale.ROOT)) ||
                            (address.trim().length() == 17 && upper.contains("XX:XX:XX:XX:" + address.trim().substring(12).toUpperCase(Locale.ROOT))));
                    if (blank(address) && !blank(name)) match = line.trim().toLowerCase(Locale.ROOT).endsWith(" " + name.trim().toLowerCase(Locale.ROOT));
                    if (match) return has(line, "\\[ACL [^\\]]*:Y[^\\]]*\\]");
                }
                return has(out, "(?i)enabled:\\s*false|state:\\s*OFF\\b") ? false : null;
            case "screen_orientation":
                out = knownReader.read("dumpsys", "display");
                return has(out, "mCurrentOrientation=[0-3]\\b") &&
                        ("portrait".equals(normalized(p.get("orientation"))) || "landscape".equals(normalized(p.get("orientation")))) ? parseOrientation(out, p.get("orientation")) : null;
            case "dark_mode_on":
                out = knownReader.read("cmd", "uimode", "night");
                if (has(out, "Night mode:\\s*(yes|no)\\b")) return parseDarkMode(out);
                Matcher uiMode = Pattern.compile("mCurUiMode=0x([0-9a-fA-F]+)").matcher(knownReader.read("dumpsys", "uimode"));
                if (!uiMode.find()) return null;
                int night = Integer.parseInt(uiMode.group(1), 16) & 0x30;
                return night == 0x10 ? false : night == 0x20 ? true : null;
            case "connected_to_wifi_network":
                out = knownReader.read("cmd", "wifi", "status");
                if (out.contains("Wifi is not connected") || out.contains("Wifi is disabled")) return false;
                Matcher ssid = Pattern.compile("Wifi is connected to \"(.*)\"").matcher(out);
                if (!ssid.find() || ssid.group(1).isEmpty() || "<unknown ssid>".equals(ssid.group(1))) return null;
                return blank(p.get("ssid")) || ssid.group(1).equals(p.get("ssid").trim());
            case "keyboard_showing":
                out = knownReader.read("dumpsys", "input_method");
                return has(out, "mInputShown=(true|false)\\b") ? parseKeyboardShowing(out) : null;
            case "device_locked":
                out = knownReader.read("dumpsys", "trust");
                return has(out, "deviceLocked=[01]\\b") ? parseDeviceLocked(out) : null;
            case "lock_screen_showing":
                out = knownReader.read("dumpsys", "window", "policy");
                return has(out, "KeyguardServiceDelegate\\s+showing=(true|false)\\b") ? lockScreenShowing(out) : null;
            case "no_app_open": return knownNoAppOpen(foregroundReadable);
            case "charging_wired": case "charging_wireless":
                out = knownReader.read("dumpsys", "battery");
                if ("charging_wireless".equals(type)) return has(out, "Wireless powered: (true|false)") ? parseChargingWireless(out) : null;
                return has(out, "AC powered: (true|false)") && has(out, "USB powered: (true|false)") ? parseChargingWired(out) : null;
            case "battery_above": case "battery_below":
                out = knownReader.read("dumpsys", "battery");
                Matcher level = Pattern.compile("level:\\s*(\\d+)").matcher(out);
                try {
                    if (!level.find()) return null;
                    int actual = Integer.parseInt(level.group(1));
                    int limit = Integer.parseInt(p.get("percent").trim());
                    if (actual < 0 || actual > 100 || limit < 0 || limit > 100) return null;
                    return "battery_above".equals(type) ? actual > limit : actual < limit;
                } catch (RuntimeException e) { return null; }
            case "location_on":
                // Numeric location_mode distinguishes a disabled provider from a failed/empty command.
                out = knownReader.read("settings", "get", "secure", "location_mode").trim();
                return out.matches("[0-3]") ? !"0".equals(out) : null;
            case "time":
                return parseTime(p.get("start")) == null || parseTime(p.get("end")) == null ? null : isWithinTime(p.get("start"), p.get("end"), LocalTime.now());
            case "day_of_week":
                return !knownDays(p.get("days")) ? null : isDayOfWeek(p.get("days"), LocalDate.now().getDayOfWeek());
            case "ringer_normal": case "ringer_vibrate": case "ringer_silent":
                out = knownReader.read("settings", "get", "global", "mode_ringer").trim();
                if (!out.matches("[0-2]")) return null;
                return out.equals("ringer_normal".equals(type) ? "2" : "ringer_vibrate".equals(type) ? "1" : "0");
            case "dnd_on": return knownSetting("zen_mode", 3);
            case "headphones_connected":
                out = knownReader.read("dumpsys", "audio");
                return out.contains("Connected devices:") ? parseHeadphonesConnected(out) : null;
            case BridgeConfig.CONSTRAINT_APP_PLAYING_MEDIA:
                if (blank(p.get("packageName"))) return null;
                return parseAppPlayingMedia(knownReader.read("dumpsys", "media_session"), p.get("packageName").trim());
            case BridgeConfig.CONSTRAINT_INPUT_METHOD_CHOSEN:
                if (blank(p.get("packageName"))) return null;
                String ime = parseInputMethodPackage(knownReader.read("settings", "get", "secure", "default_input_method"));
                return ime == null ? null : ime.equals(p.get("packageName").trim());
            case BridgeConfig.CONSTRAINT_PHYSICAL_ORIENTATION:
                return PhysicalOrientation.matches(p.get("orientation"),
                        PhysicalOrientation.fromSensorDump(knownReader.read("dumpsys", "sensorservice"), LocalTime.now()));
            default: return null; // App-only, unknown, coming-soon, or unsupported mode_is.
        }
    }

    private Boolean knownNoAppOpen(boolean foregroundReadable) {
        if (!foregroundReadable) return null;
        String audio = knownReader.read("dumpsys", "audio");
        if (parseAudioMode(audio) == null) return null;
        if (parseInPhoneCall(audio) || parsePhoneRinging(audio)) return false;
        String activities = knownReader.read("dumpsys", "activity", "activities");
        String policy = knownReader.read("dumpsys", "window", "policy");
        Boolean locked = parseKeyguardControllerLocked(activities);
        if (locked == null && has(policy, "KeyguardServiceDelegate\\s+showing=(true|false)\\b")) locked = lockScreenShowing(policy);
        if (locked == null) return null;
        if (locked) {
            Boolean occluded = parseKeyguardOccluded(policy, activities);
            return occluded == null ? null : !occluded;
        }
        String resumed = parseResumedPackage(activities);
        String home = parseHomePackage(knownReader.read("cmd", "package", "resolve-activity", "--brief", "--user", "current",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"));
        return resumed == null || home == null ? null : isHomeInForeground(resumed, home);
    }

    private Boolean knownSetting(String key, int max) {
        try {
            int value = Integer.parseInt(knownReader.read("settings", "get", "global", key).trim());
            return value < 0 || value > max ? null : value != 0;
        } catch (NumberFormatException e) { return null; }
    }

    private static boolean knownDays(String days) {
        if (blank(days)) return false;
        for (String day : days.split(",")) {
            if (day.trim().toLowerCase(Locale.ROOT).matches("mon|tue|wed|thu|fri|sat|sun")) return true;
        }
        return false;
    }

    private static String normalized(String value) { return value == null ? "" : value.trim().toLowerCase(Locale.ROOT); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static boolean has(String output, String regex) { return Pattern.compile(regex).matcher(output).find(); }

    /**
     * Mirrors cooldownAllows in app/src/main/java/com/example/service/ConstraintEvaluator.kt
     * exactly: minutes clamp to 1..1440, blank or malformed never blocks, a script that has not
     * run yet passes, and a clock earlier than the last run never blocks.
     */
    static boolean cooldownAllows(Long lastRunMs, String minutes, long nowMs) {
        long limit;
        try {
            limit = Long.parseLong(minutes == null ? "" : minutes.trim());
        } catch (NumberFormatException e) {
            return true;
        }
        limit = Math.max(1L, Math.min(1440L, limit));
        if (lastRunMs == null || nowMs < lastRunMs) {
            return true;
        }
        return nowMs - lastRunMs >= limit * 60_000L;
    }

    static boolean isScreenOn() {
        return parseScreenOn(shell("dumpsys", "power"));
    }

    // Package-private so BridgeMain can read the same state before flipping a toggle action.

    static boolean isWifiOn() {
        return parseSettingOn(shell("settings", "get", "global", "wifi_on"));
    }

    // Package-private so BridgeMain can read the same state before flipping a toggle action.
    static boolean isBluetoothOn() {
        return parseSettingOn(shell("settings", "get", "global", "bluetooth_on"));
    }

    static boolean isMobileDataOn() {
        return parseSettingOn(shell("settings", "get", "global", "mobile_data"));
    }

    static boolean isAirplaneModeOn() {
        return parseSettingOn(shell("settings", "get", "global", "airplane_mode_on"));
    }

    /** location_providers_allowed is empty when every provider (and so location) is off. */
    static boolean isLocationOn() {
        return !shell("settings", "get", "secure", "location_providers_allowed").trim().isEmpty();
    }

    /** zen_mode is 0 when DND is off and 1/2/3 for its priority/silence/alarms-only levels. */
    static boolean isDndOn() {
        return !"0".equals(shell("settings", "get", "global", "zen_mode").trim());
    }

    private static boolean isCharging() {
        return parseCharging(shell("dumpsys", "battery"));
    }

    private boolean isInPhoneCall() {
        return parseInPhoneCall(cachedAudio(System.nanoTime(), true, ""));
    }

    private static boolean isMediaPlaying() {
        return parseMediaPlaying(shell("dumpsys", "media_session"));
    }

    private static boolean isBluetoothDeviceConnected(String address, String name) {
        return parseBluetoothDeviceConnected(shell("dumpsys", "bluetooth_manager"), address, name);
    }

    private static boolean isOrientation(String orientation) {
        return parseOrientation(shell("dumpsys", "display"), orientation);
    }

    private static boolean isDarkMode() {
        return parseDarkMode(shell("cmd", "uimode", "night"));
    }

    private static boolean isConnectedToWifi(String ssid) {
        return parseConnectedToWifi(shell("cmd", "wifi", "status"), ssid);
    }

    private static boolean isKeyboardShowing() {
        return parseKeyboardShowing(shell("dumpsys", "input_method"));
    }

    private static boolean isDeviceLocked() {
        return parseDeviceLocked(shell("dumpsys", "trust"));
    }

    /** Re-resolve periodically so changing the default launcher does not require a bridge restart. */
    private synchronized String defaultHomePackage() {
        return resolveHome(System.nanoTime(), true, "");
    }

    /** Success stays for 30s. A failed resolve is kept for about a second, then tried again. */
    synchronized String resolveHome(long nowNanos, boolean runShell, String cannedOutput) {
        if (homeResolved && homeCacheFresh(homePackage, nowNanos - homeResolvedAtNanos)) {
            return homePackage;
        }
        String output = runShell
                ? shell("cmd", "package", "resolve-activity", "--brief", "--user", "current",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME")
                : cannedOutput;
        homePackage = parseHomePackage(output);
        homeResolved = true;
        homeResolvedAtNanos = nowNanos;
        return homePackage;
    }

    static boolean homeCacheFresh(String cachedPackage, long ageNanos) {
        long ttl = cachedPackage == null ? HOME_FAILURE_CACHE_NANOS : HOME_CACHE_NANOS;
        return ageNanos >= 0 && ageNanos < ttl;
    }

    static boolean dumpCacheFresh(long ageNanos) {
        return ageNanos >= 0 && ageNanos < DUMP_CACHE_NANOS;
    }

    private synchronized String activitiesDump() {
        return cachedActivities(System.nanoTime(), true, "");
    }

    private synchronized String policyDump() {
        return cachedPolicy(System.nanoTime(), true, "");
    }

    synchronized String cachedActivities(long nowNanos, boolean runShell, String canned) {
        if (activitiesCache != null && dumpCacheFresh(nowNanos - activitiesCacheAtNanos)) return activitiesCache;
        activitiesCache = runShell ? shell("dumpsys", "activity", "activities") : canned;
        activitiesCacheAtNanos = nowNanos;
        return activitiesCache;
    }

    synchronized String cachedPolicy(long nowNanos, boolean runShell, String canned) {
        if (policyCache != null && dumpCacheFresh(nowNanos - policyCacheAtNanos)) return policyCache;
        policyCache = runShell ? shell("dumpsys", "window", "policy") : canned;
        policyCacheAtNanos = nowNanos;
        return policyCache;
    }

    synchronized String cachedAudio(long nowNanos, boolean runShell, String canned) {
        if (audioCache != null && dumpCacheFresh(nowNanos - audioCacheAtNanos)) return audioCache;
        audioCache = runShell ? shell("dumpsys", "audio") : canned;
        audioCacheAtNanos = nowNanos;
        return audioCache;
    }

    static String parseHomePackage(String output) {
        // --brief may precede the flattened component with priority/match metadata.
        Matcher m = Pattern.compile("(?m)^\\s*([a-zA-Z][\\w]*(?:\\.[\\w]+)+)/[\\w.$]+\\s*$").matcher(output);
        return m.find() ? m.group(1) : null;
    }

    static boolean isHomeInForeground(String foreground, String home) {
        return home != null && !home.isEmpty() && home.equals(foreground);
    }

    static boolean parseNoAppOpen(String policy, String activities, String resolvedHome) {
        return parseNoAppOpen(policy, activities, resolvedHome, true);
    }

    static boolean parseNoAppOpen(String policy, String activities, String resolvedHome, boolean foregroundReadable) {
        return parseNoAppOpen(policy, activities, resolvedHome, foregroundReadable, "mMode=0");
    }

    static boolean parseNoAppOpen(String policy, String activities, String resolvedHome, boolean foregroundReadable, String audio) {
        if (!foregroundReadable || parseAudioMode(audio) == null || parsePhoneRinging(audio) || parseInPhoneCall(audio)) return false;
        if (Boolean.TRUE.equals(keyguardLockedForNoAppOpen(policy, activities))) {
            return Boolean.FALSE.equals(parseKeyguardOccluded(policy, activities));
        }
        return isHomeInForeground(parseResumedPackage(activities), parseHomePackage(resolvedHome));
    }

    /** Prefer the default display's KeyguardController state; never match Changed/Pending fields. */
    static Boolean parseKeyguardOccluded(String policy, String activities) {
        for (String line : activities.split("\\r?\\n")) {
            if (!line.contains("KeyguardShowing=")) continue;
            Matcher display = Pattern.compile("\\bat display=(\\d+)\\b").matcher(line);
            if (display.find() && !"0".equals(display.group(1))) continue;
            Matcher occluded = Pattern.compile("\\bOccluded=(true|false)\\b").matcher(line);
            if (occluded.find()) return Boolean.valueOf(occluded.group(1));
        }
        Matcher policyState = Pattern.compile("\\bmKeyguardOccluded=(true|false)\\b").matcher(policy);
        if (policyState.find()) return Boolean.valueOf(policyState.group(1));
        Matcher delegate = Pattern.compile("(?m)^\\s*occluded=(true|false)\\b").matcher(policy);
        return delegate.find() ? Boolean.valueOf(delegate.group(1)) : null;
    }

    /**
     * Same meaning as {@code KeyguardManager.isKeyguardLocked}: true while the lock screen is
     * showing, including when a camera or call occludes it. {@code mKeyguardShowing} on
     * KeyguardController stays true in that case; the delegate's {@code showing} flag does not.
     * Unknown stays null so {@code no_app_open} does not treat it as locked.
     * {@link #parseLockScreenShowing} is unchanged and still follows the delegate flag.
     */
    static Boolean keyguardLockedForNoAppOpen(String policy, String activities) {
        Boolean controller = parseKeyguardControllerLocked(activities);
        if (controller != null) return controller;
        return lockScreenShowing(policy);
    }

    /** {@code mKeyguardShowing && !mKeyguardGoingAway} for the default display, or null if absent. */
    static Boolean parseKeyguardControllerLocked(String activities) {
        if (activities == null || activities.isEmpty()) return null;
        for (String line : activities.split("\\r?\\n")) {
            Matcher showing = Pattern.compile("\\bKeyguardShowing=(true|false)\\b").matcher(line);
            if (!showing.find()) continue;
            Matcher display = Pattern.compile("\\bat display=(\\d+)\\b").matcher(line);
            if (display.find() && !"0".equals(display.group(1))) continue;
            return "true".equals(showing.group(1)) && !line.contains("KeyguardGoingAway=true");
        }
        int at = activities.indexOf("KeyguardController");
        if (at < 0) return null;
        String section = activities.substring(at);
        Matcher showing = Pattern.compile("mKeyguardShowing=(true|false)").matcher(section);
        if (!showing.find()) return null;
        boolean locked = "true".equals(showing.group(1));
        Matcher away = Pattern.compile("mKeyguardGoingAway=(true|false)").matcher(section);
        if (away.find() && "true".equals(away.group(1))) locked = false;
        return locked;
    }

    private static boolean isBatteryAbove(String percent, boolean above) {
        return parseBatteryLevel(shell("dumpsys", "battery"), percent, above);
    }

    /** mode_ringer: 2 = NORMAL, 1 = VIBRATE, 0 = SILENT. Unreadable → true, like every other predicate. */
    private static boolean isRingerMode(String expected) {
        String mode = shell("settings", "get", "global", "mode_ringer").trim();
        return !mode.matches("\\d+") || expected.equals(mode);
    }

    // Package-private so tests can feed canned command output without shelling out.

    static boolean parseScreenOn(String dumpsysPowerOutput) {
        // "mWakefulness=Awake" while on; "mWakefulness=Asleep" (or Dozing) while off.
        Matcher m = Pattern.compile("mWakefulness=(\\w+)").matcher(dumpsysPowerOutput);
        if (m.find()) {
            return "Awake".equals(m.group(1));
        }
        return true;
    }

    static boolean parseSettingOn(String settingsGetOutput) {
        return "1".equals(settingsGetOutput.trim());
    }

    static boolean parseCharging(String dumpsysBatteryOutput) {
        // status: 2 = CHARGING, 5 = FULL (plugged in, not actively drawing) both count as charging.
        Matcher m = Pattern.compile("status:\\s*(\\d+)").matcher(dumpsysBatteryOutput);
        if (m.find()) {
            String status = m.group(1);
            return "2".equals(status) || "5".equals(status);
        }
        return false;
    }

    static boolean parseInPhoneCall(String dumpsysTelephonyRegistryOutput) {
        Integer audioMode = parseAudioMode(dumpsysTelephonyRegistryOutput);
        if (audioMode != null) return audioMode == 2 || audioMode == 3;
        // mCallState=2 is CALL_STATE_OFFHOOK.
        Matcher m = Pattern.compile("mCallState=(\\d+)").matcher(dumpsysTelephonyRegistryOutput);
        if (m.find()) {
            return "2".equals(m.group(1));
        }
        return false;
    }

    static boolean parsePhoneRinging(String dumpsysTelephonyRegistryOutput) {
        Integer audioMode = parseAudioMode(dumpsysTelephonyRegistryOutput);
        if (audioMode != null) return audioMode == 1;
        // mCallState=1 is CALL_STATE_RINGING.
        Matcher m = Pattern.compile("mCallState=(\\d+)").matcher(dumpsysTelephonyRegistryOutput);
        return m.find() ? "1".equals(m.group(1)) : true;
    }

    /** AudioService uses named actual modes on recent Android; older/OEM dumps use mMode. */
    static Integer parseAudioMode(String audio) {
        Matcher mode = Pattern.compile("(?m)^\\s*(?:-\\s*)?Actual mode\\s*=\\s*(MODE_[A-Z_]+|[0-9]+)\\b").matcher(audio);
        if (!mode.find()) {
            mode = Pattern.compile("(?m)^\\s*mMode\\s*=\\s*(MODE_[A-Z_]+|[0-9]+)\\b").matcher(audio);
            if (!mode.find()) return null;
        }
        switch (mode.group(1)) {
            case "MODE_NORMAL": case "0": return 0;
            case "MODE_RINGTONE": case "1": return 1;
            case "MODE_IN_CALL": case "2": return 2;
            case "MODE_IN_COMMUNICATION": case "3": return 3;
            case "MODE_CALL_SCREENING": case "4": return 4;
            case "MODE_CALL_REDIRECT": case "5": return 5;
            case "MODE_COMMUNICATION_REDIRECT": case "6": return 6;
            default: return null;
        }
    }

    /**
     * Newer builds print "topResumedActivity=ActivityRecord{... u0 pkg/.Activity t2}"; some OEM
     * builds only print "mResumedActivity:" or "ResumedActivity:". {@code mLastResumedActivity}
     * contains the same token and is not the current one.
     */
    static boolean parseAppInForeground(String dumpsysActivitiesOutput, String packageName) {
        if (packageName == null || packageName.trim().isEmpty()) {
            return true;
        }
        String resumed = parseResumedPackage(dumpsysActivitiesOutput);
        return resumed == null || resumed.equals(packageName.trim());
    }

    /** The current resumed activity's package, or null when the output has none in a known format. */
    static String parseResumedPackage(String dumpsysActivitiesOutput) {
        if (dumpsysActivitiesOutput == null) return null;
        Matcher m = Pattern.compile(
                "(?m)^[ \\t]*((?:top|m)?ResumedActivity)[=:][ \\t]*ActivityRecord\\{\\S+[ \\t]+u\\d+[ \\t]+([^/\\s]+)/")
                .matcher(dumpsysActivitiesOutput);
        String top = null;
        String current = null;
        String legacy = null;
        while (m.find()) {
            String kind = m.group(1);
            String pkg = m.group(2);
            if ("topResumedActivity".equals(kind)) {
                if (top == null) top = pkg;
            } else if ("mResumedActivity".equals(kind)) {
                if (current == null) current = pkg;
            } else if ("ResumedActivity".equals(kind) && legacy == null) {
                legacy = pkg;
            }
        }
        if (top != null) return top;
        if (current != null) return current;
        return legacy;
    }

    /** Playback state 3 is PLAYING; printed as "state=PlaybackState {state=PLAYING(3)," or "{state=3,". */
    static boolean parseMediaPlaying(String dumpsysMediaSessionOutput) {
        return Pattern.compile("PlaybackState \\{state=(?:[A-Z_]+\\()?3(?!\\d)")
                .matcher(dumpsysMediaSessionOutput).find();
    }

    private static final Pattern SESSION_STACK = Pattern.compile("(?m)^\\s*Sessions Stack - have (\\d+) sessions?:?\\s*$");
    /** "    tag pkg/tag/id (userId=0)": the tag is printed twice, so a forged header always comes in pairs. */
    private static final Pattern SESSION_HEADER = Pattern.compile("^\\s+(.+) ([\\w.]+)/\\1/\\d+ \\(userId=\\d+\\)$");
    private static final Pattern PLAYING = Pattern.compile("^state=PlaybackState \\{state=(?:[A-Z_]+\\()?3(?!\\d)");

    /**
     * Whether one app's media session in the Sessions Stack is PLAYING. A session's tag and title
     * are the app's own text and can hold line breaks, so a playing app could print a fake block
     * for another package. Hence: only each block's first package= and state= lines count, the
     * package= line must repeat the header's package, and the headers found must equal the count
     * the service printed; anything else is unknown (null), never a guess.
     */
    static Boolean parseAppPlayingMedia(String dump, String packageName) {
        Matcher stack = SESSION_STACK.matcher(dump == null ? "" : dump);
        if (!stack.find()) return null;
        // "Media button session is <pkg>/<tag>" sits above the stack, so a tag could forge a second one.
        if (SESSION_STACK.matcher(dump.substring(stack.end())).find()) return null;
        int headers = 0;
        String owner = null;
        boolean sawPackage = false, sawState = false, playing = false;
        for (String line : dump.substring(stack.end()).split("\\r?\\n")) {
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0))) break;
            Matcher header = SESSION_HEADER.matcher(line);
            if (header.matches()) {
                headers++;
                owner = header.group(2);
                sawPackage = false;
                sawState = false;
                continue;
            }
            String t = line.trim();
            if (owner == null) continue;
            if (!sawPackage && t.startsWith("package=")) {
                sawPackage = true;
                if (!owner.equals(t.substring("package=".length()))) return null;
            } else if (sawPackage && !sawState && t.startsWith("state=")) {
                sawState = true;
                if (owner.equals(packageName) && PLAYING.matcher(t).find()) playing = true;
            }
        }
        return headers == Integer.parseInt(stack.group(1)) ? playing : null;
    }

    /** "com.pkg/.Service" from {@code settings get secure default_input_method}; null when unset or not a component. */
    static String parseInputMethodPackage(String output) {
        Matcher m = Pattern.compile("^\\s*([a-zA-Z][\\w]*(?:\\.[\\w]+)+)/\\S+\\s*$").matcher(output == null ? "" : output);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Each bonded device is one line in BluetoothRemoteDevices with its live ACL link flags:
     * "XX:XX:XX:XX:12:BC(Public ) => ... [ACL BR/EDR:N LE:Y] Device Name". The stack prints
     * addresses anonymized (getAnonymizedAddress keeps only the last two octets), so a device is
     * matched by its full address, its anonymized address, or its name.
     */
    static boolean parseBluetoothDeviceConnected(String dumpsysBluetoothOutput, String address, String name) {
        String addr = address == null ? "" : address.trim().toUpperCase(Locale.ROOT);
        String anonymized = addr.length() == 17 ? "XX:XX:XX:XX:" + addr.substring(12) : "";
        String trimmedName = name == null ? "" : name.trim();
        if (addr.isEmpty() && trimmedName.isEmpty()) {
            return true;
        }
        Pattern acl = Pattern.compile("\\[ACL [^\\]]*:Y[^\\]]*\\]");
        for (String line : dumpsysBluetoothOutput.split("\n")) {
            if (!acl.matcher(line).find()) {
                continue;
            }
            String upper = line.toUpperCase(Locale.ROOT);
            if (!addr.isEmpty() && (upper.contains(addr) || upper.contains(anonymized))) {
                return true;
            }
            if (!trimmedName.isEmpty() && line.trim().endsWith(" " + trimmedName)) {
                return true;
            }
        }
        return false;
    }

    /** Surface rotation 0/2 is portrait, 1/3 landscape; read from "mCurrentOrientation=N". */
    static boolean parseOrientation(String dumpsysDisplayOutput, String expected) {
        Matcher m = Pattern.compile("mCurrentOrientation=(\\d)").matcher(dumpsysDisplayOutput);
        if (!m.find() || expected == null) {
            return true;
        }
        boolean landscape = "1".equals(m.group(1)) || "3".equals(m.group(1));
        switch (expected.trim().toLowerCase(Locale.ROOT)) {
            case "portrait":
                return !landscape;
            case "landscape":
                return landscape;
            default:
                return true;
        }
    }

    static boolean parseDarkMode(String cmdUimodeNightOutput) {
        Matcher m = Pattern.compile("Night mode:\\s*(\\w+)").matcher(cmdUimodeNightOutput);
        return m.find() ? "yes".equals(m.group(1)) : true;
    }

    /** "Wifi is connected to \"SSID\"" while connected, "Wifi is not connected" otherwise. Blank ssid = any. */
    static boolean parseConnectedToWifi(String cmdWifiStatusOutput, String ssid) {
        if (cmdWifiStatusOutput.contains("Wifi is not connected")) {
            return false;
        }
        Matcher m = Pattern.compile("Wifi is connected to \"(.*)\"").matcher(cmdWifiStatusOutput);
        if (!m.find()) {
            return true;
        }
        String wanted = ssid == null ? "" : ssid.trim();
        return wanted.isEmpty() || wanted.equals(m.group(1));
    }

    static boolean parseKeyboardShowing(String dumpsysInputMethodOutput) {
        Matcher m = Pattern.compile("mInputShown=(\\w+)").matcher(dumpsysInputMethodOutput);
        return m.find() ? "true".equals(m.group(1)) : true;
    }

    /** dumpsys trust lists "deviceLocked=1" per user; prefer the line flagged "(current)". */
    static boolean parseDeviceLocked(String dumpsysTrustOutput) {
        Matcher m = Pattern.compile("\\(current\\)[^\\n]*deviceLocked=(\\d)").matcher(dumpsysTrustOutput);
        if (!m.find()) {
            m = Pattern.compile("deviceLocked=(\\d)").matcher(dumpsysTrustOutput);
            if (!m.find()) {
                return true;
            }
        }
        return "1".equals(m.group(1));
    }

    /** The keyguard's "showing=true" is the first field under "KeyguardServiceDelegate". */
    static boolean parseLockScreenShowing(String dumpsysWindowPolicyOutput) {
        Boolean showing = lockScreenShowing(dumpsysWindowPolicyOutput);
        return showing == null || showing;
    }

    private static Boolean lockScreenShowing(String dumpsysWindowPolicyOutput) {
        Matcher m = Pattern.compile("KeyguardServiceDelegate\\s+showing=(\\w+)").matcher(dumpsysWindowPolicyOutput);
        return m.find() ? "true".equals(m.group(1)) : null;
    }

    static boolean parseChargingWired(String dumpsysBatteryOutput) {
        return Pattern.compile("(AC|USB) powered: true").matcher(dumpsysBatteryOutput).find();
    }

    static boolean parseChargingWireless(String dumpsysBatteryOutput) {
        return dumpsysBatteryOutput.contains("Wireless powered: true");
    }

    /** above: level > percent; below: level < percent. Either side unparsable → true. */
    static boolean parseBatteryLevel(String dumpsysBatteryOutput, String percent, boolean above) {
        Matcher m = Pattern.compile("level:\\s*(\\d+)").matcher(dumpsysBatteryOutput);
        if (!m.find() || percent == null || !percent.trim().matches("\\d+")) {
            return true;
        }
        int level = Integer.parseInt(m.group(1));
        int threshold = Integer.parseInt(percent.trim());
        return above ? level > threshold : level < threshold;
    }

    /** now ∈ [start, end); end ≤ start wraps past midnight. Malformed "HH:MM" → true. */
    static boolean isWithinTime(String start, String end, LocalTime now) {
        LocalTime from = parseTime(start);
        LocalTime to = parseTime(end);
        if (from == null || to == null) {
            return true;
        }
        if (to.compareTo(from) <= 0) {
            return !now.isBefore(from) || now.isBefore(to);
        }
        return !now.isBefore(from) && now.isBefore(to);
    }

    private static LocalTime parseTime(String value) {
        if (value == null || !value.trim().matches("\\d{1,2}:\\d{2}")) {
            return null;
        }
        try {
            String[] parts = value.trim().split(":");
            return LocalTime.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** days = "mon,tue,...,sun" (case-insensitive, three-letter). Empty → true. */
    static boolean isDayOfWeek(String days, DayOfWeek today) {
        if (days == null || days.trim().isEmpty()) {
            return true;
        }
        String key = today.name().substring(0, 3).toLowerCase(Locale.ROOT);
        for (String day : days.toLowerCase(Locale.ROOT).split(",")) {
            if (day.trim().equals(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * AudioDeviceInventory lists "[DeviceInfo: type:0x4 (wired_headset) name:... addr:...]" per
     * attached device under "Connected devices:", ending at the next blank line.
     */
    static boolean parseHeadphonesConnected(String dumpsysAudioOutput) {
        int start = dumpsysAudioOutput.indexOf("Connected devices:");
        if (start < 0) {
            return false;
        }
        int end = dumpsysAudioOutput.indexOf("\n\n", start);
        String section = end < 0 ? dumpsysAudioOutput.substring(start) : dumpsysAudioOutput.substring(start, end);
        return Pattern.compile("\\((wired_headset|wired_headphone|usb_headset|bt_a2dp\\w*|bt_sco\\w*|ble_headset)\\)")
                .matcher(section).find();
    }

    /** Failed commands are unknown even if stderr looks like a recognizable state field. */
    private static String knownShell(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) out.append(line).append('\n');
            }
            return process.waitFor() == 0 ? out.toString() : "";
        } catch (Exception e) {
            return "";
        }
    }

    static String shell(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
            process.waitFor();
            return out.toString();
        } catch (Exception e) {
            BridgeLog.w("Constraint shell command failed: " + String.join(" ", command) + ": " + e);
            return "";
        }
    }
}
