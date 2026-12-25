package com.example.bridge;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.io.File;

/**
 * Mind Space through the phone's own side key (OPPO Snap Key / OnePlus Plus Key). The system turns
 * that key into an internal code which {@code com.oplus.gesture} handles according to the
 * {@code oplus_action_button_switch_state} setting. Sending the code ourselves while the setting is
 * {@code flash_memory} does what the key would: one tap saves the screen to Mind Space, two taps about
 * 150 ms apart open Mind Space. {@link #KEYCODE_SIDE_KEY_HOLD} is the key held down: with the screen on
 * the gesture app runs the current job's press-and-hold action (screen translate, start recording).
 * The setting is put back right after, so the user's own key keeps its
 * job. {@code input keyevent} cannot send these codes (above LAST_KEYCODE), hence InputManager.
 * Verified on PLG110 (ColorOS 17 CN) 2026-11-21/22; a phone without the setting reports "null" and
 * nothing is sent.
 *
 * <p>Two jobs last: Recorder's hold code starts a recording and, sent again, stops it
 * ({@link #record}, {@link #stopRecording}); Mind Space records a voice memo for as long as the hold
 * code stays down ({@link #voiceMemo}), so the setting stays on Mind Space until it goes up. Verified
 * on PLG110 2026-12-09.
 */
final class SideKey {

    static final int KEYCODE_SIDE_KEY_TAP = 781;
    static final int KEYCODE_SIDE_KEY_HOLD = 782;
    static final String SETTING = "oplus_action_button_switch_state";
    static final String MIND_SPACE = "flash_memory";
    static final String TRANSLATE = "translate";
    static final String RECORDING = "recording";
    private static final long TAP_GAP_MS = 150;
    private static final long RESTORE_DELAY_MS = 400;
    /**
     * The key's own app learns of a new job from a settings observer, a few ms after the write. A code
     * sent before that is handled as the old job, i.e. dropped: 10 of 28 were, with no wait (PLG110,
     * 2026-12-09).
     */
    private static final long SWITCH_DELAY_MS = 200;
    private static final int INJECT_ASYNC = 0;

    private SideKey() {
    }

    /** One tap = save the screen to Mind Space; two = open Mind Space. */
    static boolean mindSpace(int taps) {
        return press(MIND_SPACE, KEYCODE_SIDE_KEY_TAP, taps);
    }

    /** The press-and-hold action of [job]. */
    static boolean hold(String job) {
        return press(job, KEYCODE_SIDE_KEY_HOLD, 1);
    }

    // ---- Recorder: the hold code starts a recording, and stops the one running ----

    static final String RECORDER_PACKAGE = "com.coloros.soundrecorder";
    /**
     * Recorder ignores the hold code for about a second after it started a recording (PLG110: sent
     * 900 ms later it is ignored, 1200 ms later it stops), so a stop waits this long after a start.
     */
    private static final long RECORDER_SETTLE_MS = 2_000;
    /** When this bridge last started a recording; 0 once it is stopped or was not this bridge's. */
    private static long recorderStarted;

    /** Record audio as the side key does it: starts a recording, or stops the one running. */
    static synchronized boolean record() {
        boolean wasRecording = recording();
        boolean sent = hold(RECORDING);
        recorderStarted = sent && !wasRecording ? SystemClock.uptimeMillis() : 0;
        return sent;
    }

    /** Stops Recorder's recording, once one this bridge just started can be stopped; with none, does nothing. */
    static synchronized boolean stopRecording() {
        // ponytail: a fixed wait, not a retry; a Recorder slower than this keeps recording until the next run.
        if (settling()) SystemClock.sleep(recorderStarted + RECORDER_SETTLE_MS - SystemClock.uptimeMillis());
        recorderStarted = 0;
        return !recording() || hold(RECORDING);
    }

    /** Recorder is recording, or about to because this bridge just asked. */
    static synchronized boolean recordingOrStarting() {
        return settling() || recording();
    }

    private static boolean settling() {
        return recorderStarted != 0 && SystemClock.uptimeMillis() - recorderStarted < RECORDER_SETTLE_MS;
    }

    /** Unlogged: the dump names every app that records. */
    private static boolean recording() {
        return recorderActive(ShellKeyInjector.runShellForOutputUnlogged("dumpsys", "audio"));
    }

    /**
     * Whether {@code dumpsys audio} lists an active recording of Recorder's: under
     * "## RecordActivityMonitor", a "riid N; active? true" line followed by its client's line.
     */
    static boolean recorderActive(String audioDump) {
        boolean inMonitor = false;
        boolean active = false;
        for (String raw : audioDump.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("##")) {
                if (inMonitor) return false;
                inMonitor = line.startsWith("## RecordActivityMonitor");
            } else if (inMonitor && line.startsWith("riid ")) {
                active = line.endsWith("active? true");
            } else if (inMonitor && active && (line + " ").contains("pack:" + RECORDER_PACKAGE + " ")) {
                return true;
            }
        }
        return false;
    }

    // ---- Mind Space voice memo: recorded while the hold code is down ----

    private static final String MEMO_NOTE = "side_key_memo";
    /** The side key's job before a voice memo's key went down; null while the key is up. */
    private static String memoPrevious;
    private static long memoDownTime;

    static synchronized boolean voiceMemoOn() {
        return memoPrevious != null;
    }

    /**
     * Starts ([on]) or ends a Mind Space voice memo. The job before it is noted in [baseDir] first,
     * so a bridge that stops mid-memo is cleaned up by the next one ({@link #endLeftMemo}).
     */
    static synchronized boolean voiceMemo(boolean on, File baseDir) {
        if (on == voiceMemoOn()) return true;
        if (!on) {
            boolean up = inject(event(memoDownTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KEYCODE_SIDE_KEY_HOLD));
            endMemo(memoPrevious, baseDir);
            return up;
        }
        String previous = ShellKeyInjector.runShellForOutput("settings", "get", "system", SETTING).trim();
        if (!isKnownValue(previous)) return false;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(baseDir, MEMO_NOTE))) {
            out.write(previous.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        if ((!MIND_SPACE.equals(previous) && !switchTo(MIND_SPACE))
                || !inject(event(now, now, KeyEvent.ACTION_DOWN, KEYCODE_SIDE_KEY_HOLD))) {
            endMemo(previous, baseDir);
            return false;
        }
        memoPrevious = previous;
        memoDownTime = now;
        return true;
    }

    /** At start: a bridge that stopped mid-memo left the key down and the side key on Mind Space. */
    static synchronized void endLeftMemo(File baseDir) {
        File note = new File(baseDir, MEMO_NOTE);
        if (!note.exists()) return;
        String previous = "";
        try {
            previous = new String(java.nio.file.Files.readAllBytes(note.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception unreadable) {
            // The key still goes up; the job stays as it is.
        }
        long now = SystemClock.uptimeMillis();
        inject(event(now, now, KeyEvent.ACTION_UP, KEYCODE_SIDE_KEY_HOLD));
        endMemo(previous, baseDir);
    }

    private static void endMemo(String previous, File baseDir) {
        memoPrevious = null;
        if (isKnownValue(previous) && !MIND_SPACE.equals(previous)) {
            SystemClock.sleep(RESTORE_DELAY_MS);
            ShellKeyInjector.runShell("settings", "put", "system", SETTING, previous);
        }
        new File(baseDir, MEMO_NOTE).delete();
    }

    private static synchronized boolean press(String job, int keyCode, int taps) {
        String previous = ShellKeyInjector.runShellForOutput("settings", "get", "system", SETTING).trim();
        if (!isKnownValue(previous)) return false;
        boolean switched = !job.equals(previous);
        if (switched && !switchTo(job)) return false;
        try {
            for (int i = 0; i < taps; i++) {
                if (i > 0) SystemClock.sleep(TAP_GAP_MS);
                if (!tap(keyCode)) return false;
            }
            return true;
        } finally {
            if (switched) {
                SystemClock.sleep(RESTORE_DELAY_MS);
                ShellKeyInjector.runShell("settings", "put", "system", SETTING, previous);
            }
        }
    }

    /** Points the side key at [job] and waits until the key's own app has seen it. */
    private static boolean switchTo(String job) {
        if (!ShellKeyInjector.runShell("settings", "put", "system", SETTING, job)) return false;
        SystemClock.sleep(SWITCH_DELAY_MS);
        return true;
    }

    /** "null" (or nothing) means this phone has no side key setting at all. */
    static boolean isKnownValue(String value) {
        return value != null && !value.isEmpty() && !"null".equals(value) && value.matches("[a-z_]+");
    }

    private static boolean tap(int keyCode) {
        long now = SystemClock.uptimeMillis();
        return inject(event(now, now, KeyEvent.ACTION_DOWN, keyCode)) && inject(event(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode));
    }

    private static KeyEvent event(long downTime, long eventTime, int action, int keyCode) {
        return new KeyEvent(downTime, eventTime, action, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
    }

    private static boolean inject(KeyEvent event) {
        try {
            Object manager;
            try {
                manager = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
            } catch (ClassNotFoundException olderThan14) {
                manager = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
            }
            Object ok = manager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class)
                    .invoke(manager, event, INJECT_ASYNC);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            BridgeLog.w("side key: inject failed (" + cause.getClass().getSimpleName() + ")");
            return false;
        }
    }
}
