package com.example.bridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Only while held" long presses the bridge ran and has not yet put back. Before a held run, the
 * current value of each setting its actions change ({@link UndoKinds}) is read and noted on disk;
 * on the release each one that still holds what the run left is put back, then the shortcut's
 * "When you let go" actions run unless it is paused by then. The app gets TRIGGER (held) and
 * RELEASE so it can do the same for its own share, but nothing here waits for it.
 *
 * <p>Used only on the bridge's action executor, which keeps every TRIGGER ahead of its RELEASE.
 */
final class HeldPresses {

    interface Out {
        /** The key is still physically down. */
        boolean down(int keyCode);

        /** RELEASE to the app, which puts back its own share. */
        void release(int keyCode);

        /** [kind]'s current value in {@link UndoKinds}' encoding; null when this side cannot read it (never put back). */
        String read(String kind);

        /** Runs the actions that put each kind back to its value, then [letGo]. */
        void putBack(Map<String, String> before, List<BridgeConfig.Action> letGo);

        /** [scriptId]'s "When you let go" actions; none when it is paused now or no longer held on [keyCode]. */
        List<BridgeConfig.Action> letGo(String scriptId, int keyCode);

        /** Runs [task] on the action executor after [delayMs]. */
        void later(Runnable task, long delayMs);

        /** The held_restore note ({@link #putBackLeftovers}); null when nothing is held. */
        void save(String note);
    }

    /** One held run, from its long press until what it changed is put back. */
    static final class Run {
        final int keyCode;
        final String scriptId;
        final Map<String, String> before;
        /** Kinds inherited from an earlier still-settling run of the same shortcut: never dropped if skipped this time. */
        final java.util.Set<String> inherited;
        /** What the run left, read once it settled; null until then. */
        Map<String, String> after;
        /** Its actions ran and its TRIGGER is out. */
        boolean ran;
        boolean released;

        Run(int keyCode, String scriptId, Map<String, String> before, java.util.Set<String> inherited) {
            this.keyCode = keyCode;
            this.scriptId = scriptId;
            this.before = before;
            this.inherited = inherited;
        }
    }

    private final List<Run> runs = new ArrayList<>();
    private final Out out;

    HeldPresses(Out out) {
        this.out = out;
    }

    /**
     * Before [script]'s held run on [keyCode]: reads and notes what to put back. Call {@link #ran}
     * once its actions ran. A run of the same script that was let go but is still settling was
     * never put back: this one takes over its values, so the original setting is what comes back
     * (AutomationUndo.remember's rule), and its "When you let go" actions run now.
     */
    Run start(int keyCode, BridgeConfig.Script script) {
        Map<String, String> before = new LinkedHashMap<>();
        Run earlier = null;
        for (Run run : runs) {
            if (run.released && run.ran && run.scriptId.equals(script.id)) earlier = run;
        }
        java.util.Set<String> inherited = new java.util.LinkedHashSet<>();
        if (earlier != null) {
            runs.remove(earlier);
            before.putAll(earlier.before);
            inherited.addAll(earlier.before.keySet());
        }
        for (BridgeConfig.Action action : script.actions) {
            String kind = UndoKinds.keyOf(action.type, action.params);
            if (kind == null || before.containsKey(kind)) continue;
            String value = out.read(kind);
            if (value != null) before.put(kind, value);
        }
        Run run = new Run(keyCode, script.id, before, inherited);
        runs.add(run);
        save();
        if (earlier != null) out.putBack(Collections.<String, String>emptyMap(), out.letGo(earlier.scriptId, earlier.keyCode));
        return run;
    }

    /** [run]'s actions ran and its TRIGGER is out. A key let go before this is released now, after that TRIGGER. */
    void ran(Run run) {
        ran(run, null);
    }

    /**
     * Same as {@link #ran(Run)}, retaining only [ranKinds] (when non-null) so any setting whose
     * action was skipped by its per-action conditions is never restored or persisted in held_restore.
     */
    void ran(Run run, java.util.Set<String> ranKinds) {
        if (!runs.contains(run)) return;
        if (ranKinds != null && run.before.keySet().removeIf(k -> !ranKinds.contains(k) && !run.inherited.contains(k))) {
            save();
        }
        run.ran = true;
        if (!run.released && !out.down(run.keyCode)) run.released = true;
        if (run.released) out.release(run.keyCode);
        if (UndoKinds.settlesLate(run.before.keySet())) {
            out.later(() -> settled(run), UndoKinds.SETTLE_MS);
        } else {
            settled(run);
        }
    }

    /** The key's release (PressTimingMachine / PatternTracker longReleased): lets go of every held run on it. */
    void end(int keyCode) {
        boolean releaseSent = false;
        for (Run run : new ArrayList<>(runs)) {
            if (run.keyCode != keyCode || run.released) continue;
            run.released = true;
            // Still running: ran() sends the RELEASE after its TRIGGER.
            if (!run.ran) continue;
            if (!releaseSent) {
                out.release(keyCode);
                releaseSent = true;
            }
            if (run.after != null) finish(run);
        }
    }

    /**
     * Every held press is let go: a config reload (no release will be reported) or, [exiting], the
     * bridge stopping, which puts everything back now.
     */
    void endAll(boolean exiting) {
        for (Run run : new ArrayList<>(runs)) {
            if (!run.released) {
                run.released = true;
                if (run.ran) out.release(run.keyCode);
            }
            if (exiting) {
                // ponytail: a late setting read before it settled may look unchanged and stay as the run left it.
                if (run.after == null) run.after = readAll(run.before);
                finish(run);
            } else if (run.ran && run.after != null) {
                finish(run);
            }
        }
    }

    boolean has(int keyCode) {
        return held(keyCode) != null;
    }

    /**
     * At start, before any press: puts back what a bridge that stopped mid-hold noted, only where
     * the setting still holds what that run left. Returns how many settings it put back.
     */
    int putBackLeftovers(String note) {
        Map<String, String> back = new LinkedHashMap<>();
        try {
            JSONArray entries = new JSONArray(note);
            for (int i = 0; i < entries.length(); i++) {
                JSONArray entry = entries.getJSONArray(i);
                String kind = entry.getString(0);
                String before = entry.getString(1);
                // Stopped before it settled: what the run left is unknown, so nothing is written.
                String left = entry.isNull(2) ? null : entry.getString(2);
                if (UndoKinds.known(kind) && !back.containsKey(kind) && changed(before, left) && left.equals(out.read(kind))) {
                    back.put(kind, before);
                }
            }
        } catch (Exception unreadable) {
            back.clear();
        }
        if (!back.isEmpty()) out.putBack(back, Collections.<BridgeConfig.Action>emptyList());
        save();
        return back.size();
    }

    private Run held(int keyCode) {
        for (Run run : runs) {
            if (run.keyCode == keyCode && !run.released) return run;
        }
        return null;
    }

    private void settled(Run run) {
        if (!runs.contains(run) || run.after != null) return;
        run.after = readAll(run.before);
        save();
        if (run.released) finish(run);
    }

    /** Puts back each setting the run changed that still holds what it left (a change since is the user's), then "When you let go". */
    private void finish(Run run) {
        runs.remove(run);
        Map<String, String> back = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : run.before.entrySet()) {
            String left = run.after.get(entry.getKey());
            if (changed(entry.getValue(), left) && left.equals(out.read(entry.getKey()))) back.put(entry.getKey(), entry.getValue());
        }
        out.putBack(back, out.letGo(run.scriptId, run.keyCode));
        // Noted until it is back: a kill during the put-back repeats it at the next start, where a setting already back no longer matches.
        save();
    }

    private static boolean changed(String before, String left) {
        return left != null && !left.equals(before);
    }

    private Map<String, String> readAll(Map<String, String> before) {
        Map<String, String> now = new LinkedHashMap<>();
        for (String kind : before.keySet()) {
            String value = out.read(kind);
            if (value != null) now.put(kind, value);
        }
        return now;
    }

    /** Every held run's settings as [kind, before, after or null]. */
    private void save() {
        JSONArray note = new JSONArray();
        for (Run run : runs) {
            for (Map.Entry<String, String> entry : run.before.entrySet()) {
                String left = run.after == null ? null : run.after.get(entry.getKey());
                note.put(new JSONArray().put(entry.getKey()).put(entry.getValue()).put(left == null ? JSONObject.NULL : left));
            }
        }
        out.save(note.length() == 0 ? null : note.toString());
    }
}
