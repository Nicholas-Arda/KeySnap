package com.example.bridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A setting the user taught this phone ("Teach a setting"): the setting keys that changed together and
 * their values, one per option. Encoded in the action's {@code writes} param as
 * {@code ns/key=v0|v1|…;ns/key=v0|v1|…}; the first key is the state key, whose values tell the options
 * apart. A switch is two options, On ({@code v0}) and Off ({@code v1}). Shared by the app (editor, Undo,
 * the condition) and the bridge (runs it, checks the condition), so both read it the same way.
 */
public final class LearnedSetting {
    public static final String TYPE = "learned_setting";
    /** The "Only if" condition: the state key holds option {@link #PARAM_STATE}. */
    public static final String CONDITION = "learned_setting_is";
    public static final String PARAM_WRITES = "writes";
    /** "on" (option 0), "off" (option 1), an option number, or "toggle"/"next": the option after the current one. */
    public static final String PARAM_STATE = "state";
    public static final String PARAM_NAME = "name";
    /** The option's name, shown in the editor; the bridge never reads it. */
    public static final String PARAM_OPTION = "option";
    public static final String NEXT = "next";
    public static final int MAX_KEYS = 3;
    public static final int MAX_OPTIONS = 6;

    static final List<String> NAMESPACES = Arrays.asList("system", "secure", "global");
    /** Same shape as the app's PrivilegedEditor.SAFE_KEY. */
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    /** Short single tokens only: no lists, names, SSIDs or JSON, so no user data is ever stored. */
    static final Pattern VALUE = Pattern.compile("[A-Za-z0-9._-]{1,32}");
    /** Writing these turns off USB/wireless debugging, which kills the bridge itself. */
    static final Set<String> BLOCKED = new HashSet<>(Arrays.asList("adb_enabled", "adb_wifi_enabled", "development_settings_enabled"));

    public static final class Write {
        public final String namespace, key, on, off;
        /** One value per option; [on] and [off] are the first two. */
        public final List<String> values;

        public Write(String namespace, String key, String on, String off) {
            this(namespace, key, Arrays.asList(on, off));
        }

        public Write(String namespace, String key, List<String> values) {
            this.namespace = namespace;
            this.key = key;
            this.values = Collections.unmodifiableList(new ArrayList<>(values));
            this.on = values.get(0);
            this.off = values.get(1);
        }
    }

    private LearnedSetting() { }

    public static boolean allowed(String namespace, String key, String on, String off) {
        return allowed(namespace, key, Arrays.asList(on, off), true);
    }

    /** [distinct]: the state key's values must tell every option apart. */
    static boolean allowed(String namespace, String key, List<String> values, boolean distinct) {
        if (!NAMESPACES.contains(namespace) || key == null || !KEY.matcher(key).matches() || BLOCKED.contains(key)) return false;
        if (values.size() < 2 || values.size() > MAX_OPTIONS) return false;
        for (String value : values) if (value == null || !VALUE.matcher(value).matches()) return false;
        return !distinct || new HashSet<>(values).size() == values.size();
    }

    /** Null when [writes] is malformed, empty, too long, uneven or names a blocked key. */
    public static List<Write> parse(String writes) {
        if (writes == null || writes.trim().isEmpty()) return null;
        List<Write> result = new ArrayList<>();
        for (String part : writes.split(";")) {
            int slash = part.indexOf('/'), eq = part.indexOf('=');
            if (slash <= 0 || eq <= slash + 1) return null;
            List<String> values = Arrays.asList(part.substring(eq + 1).split("\\|", -1));
            String namespace = part.substring(0, slash), key = part.substring(slash + 1, eq);
            if (!allowed(namespace, key, values, result.isEmpty())) return null;
            if (!result.isEmpty() && values.size() != result.get(0).values.size()) return null;
            result.add(new Write(namespace, key, values));
        }
        return result.size() > MAX_KEYS ? null : Collections.unmodifiableList(result);
    }

    public static String encode(List<Write> writes) {
        StringBuilder out = new StringBuilder();
        for (Write w : writes) {
            if (out.length() > 0) out.append(';');
            out.append(w.namespace).append('/').append(w.key).append('=');
            for (int i = 0; i < w.values.size(); i++) out.append(i == 0 ? "" : "|").append(w.values.get(i));
        }
        return out.toString();
    }

    /** How many options [writes] has; 0 when it does not parse. */
    public static int options(String writes) {
        List<Write> parsed = parse(writes);
        return parsed == null ? 0 : parsed.get(0).values.size();
    }

    /** {@link #option}'s answer for a number this setting has no option for: nothing runs. */
    public static final int NO_SUCH_OPTION = -2;

    /**
     * The option [state] names; -1 for "the one after the current one" (toggle, next, anything that is
     * not a number); {@link #NO_SUCH_OPTION} for a number out of range.
     */
    public static int option(String state, int options) {
        if ("on".equals(state)) return 0;
        if ("off".equals(state)) return 1;
        try {
            int index = Integer.parseInt(String.valueOf(state).trim());
            return index >= 0 && index < options ? index : NO_SUCH_OPTION;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The option the phone is on: its number, -1 for a value no option has, null when the key is gone. */
    public static Integer current(List<Write> writes, PresetSettings.Store store) {
        Write state = writes.get(0);
        String value = String.valueOf(store.get(state.namespace, state.key)).trim();
        if (value.isEmpty() || "null".equals(value)) return null;
        return state.values.indexOf(value);
    }

    /**
     * Writes option [state] (or the next one after the current; the first when the current is no option),
     * state key first. False when [writes] is bad or the state key is gone after an update.
     */
    public static boolean apply(String writes, String state, PresetSettings.Store store) {
        List<Write> parsed = parse(writes);
        if (parsed == null) return false;
        Integer now = current(parsed, store);
        if (now == null) return false;
        int n = parsed.get(0).values.size();
        int target = option(state, n);
        if (target == NO_SUCH_OPTION) return false;
        if (target < 0) target = now < 0 ? 0 : (now + 1) % n;
        boolean ok = true;
        for (Write write : parsed) ok &= store.put(write.namespace, write.key, write.values.get(target));
        return ok;
    }

    /** The condition: whether the phone is on option [state]; null when it can't be read (callers fail closed). */
    public static Boolean holds(Map<String, String> params, PresetSettings.Store store) {
        List<Write> parsed = parse(params.get(PARAM_WRITES));
        if (parsed == null) return null;
        int target = option(params.get(PARAM_STATE), parsed.get(0).values.size());
        if (target < 0) return null;
        Integer now = current(parsed, store);
        return now == null ? null : now == target;
    }

    /** The writes of a switch as a preset, probed on the state key; null for a setting with more than two options. */
    public static List<PresetSettings.Variant> variants(String writes) {
        List<Write> parsed = parse(writes);
        if (parsed == null || parsed.get(0).values.size() != 2) return null;
        PresetSettings.Write[] list = new PresetSettings.Write[parsed.size()];
        for (int i = 0; i < parsed.size(); i++) {
            Write w = parsed.get(i);
            list[i] = new PresetSettings.Write(w.namespace, w.key, w.on, w.off);
        }
        Write state = parsed.get(0);
        return Collections.singletonList(new PresetSettings.Variant(state.namespace, state.key, list));
    }
}
