package com.example.bridge;

import java.io.IOException;
import java.io.Reader;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Constants shared by the app and the detached bridge process.
 *
 * <p>The app and the bridge run as different UIDs and never share memory, so every name here
 * is part of a wire/disk contract. Changing one requires reinstalling the bridge payload.
 */
public final class BridgeProtocol {

    private BridgeProtocol() { }

    /** Bumped whenever the on-disk payload or the socket protocol changes incompatibly, or when
     *  :bridge behavior changes at all — an already-running detached bridge has no way to pick up
     *  a source-only fix otherwise. */
    public static final int VERSION = 103;

    /** Process name given to app_process, used by `pidof` for liveness checks. */
    public static final String NICE_NAME = "arda_bridge";

    /** Shell-owned working directory. The app UID cannot read this; it is for the bridge only. */
    public static final String BASE_DIR = "/data/local/tmp/ardamapper";

    /** The Play build's package; it keeps [BASE_DIR] so bridges already running there are found. */
    public static final String PLAY_PACKAGE = "io.github.nicholasarda.keysnap";

    /**
     * One working directory per installed build. Side-by-side builds (".dev") sharing one directory
     * overwrote each other's running bridge.dex and killed that bridge.
     */
    public static String baseDirFor(String packageName) {
        if (PLAY_PACKAGE.equals(packageName)) return BASE_DIR;
        return BASE_DIR + "-" + packageName.substring(packageName.lastIndexOf('.') + 1);
    }

    /** Only a directory [baseDirFor] can produce is accepted: the bridge deletes it on exit. */
    public static boolean isValidBaseDir(String dir) {
        return dir != null && dir.matches("/data/local/tmp/ardamapper(-[A-Za-z0-9_]+)?");
    }

    public static final String DEX_NAME = "bridge.dex";
    public static final String LOG_NAME = "bridge.log";
    /**
     * Written by bridges before protocol 63 once their port was bound; the launcher kills that leftover by
     * it, then deletes it. Protocol 63 writes none, so the kill can never reach a bridge it spawned.
     */
    public static final String LEGACY_PID_NAME = "bridge.pid";

    /** Written by the app into its external files dir; read by the bridge (shell is in ext_data_rw). */
    public static final String CONFIG_NAME = "bridge.json";

    /** Beside {@link #CONFIG_NAME}: {@link BridgeAuth#configMac} of it, written first; a config without a matching one is ignored. */
    public static final String CONFIG_MAC_NAME = "bridge.json.mac";

    /**
     * The config of bridges before protocol 63, which they poll and exit on their own once it is gone
     * (bridges since 2026-10-15). The app deletes it on first touch and never writes it again.
     */
    public static final String LEGACY_CONFIG_NAME = "bridge_config.json";

    /** Entry point class launched by app_process. */
    public static final String MAIN_CLASS = "com.example.bridge.BridgeMain";

    /** Printed by the spawn command once the detached process has been spawned. */
    public static final String SPAWN_MARKER = "ARDA_SPAWN";

    // ---- Loopback socket protocol (app connects as client; bridge listens) ----

    public static final String HOST = "127.0.0.1";

    /**
     * Client -> bridge. HELLO2 clientNonce, answered CHALLENGE serverNonce serverProof; the client
     * checks that proof, then sends AUTH clientProof and gets the OK line the cleartext
     * `HELLO token` of bridges before protocol 63 used to get. That HELLO is refused, and the app
     * never sends a token over the socket. See {@link BridgeAuth}.
     */
    public static final String CMD_HELLO2 = "HELLO2";
    public static final String CMD_AUTH = "AUTH";
    /** Explicit streaming subscriptions; probes and RUN clients never claim trigger delivery. */
    public static final String CMD_WATCH = "WATCH";
    public static final String CMD_WATCH_FEEDBACK = "WATCH_FEEDBACK";
    public static final String CMD_PING = "PING";
    public static final String CMD_RELOAD = "RELOAD";
    public static final String CMD_SHUTDOWN = "SHUTDOWN";
    /**
     * RUN <json>: run one action chain now, for the editor's Run button and automations. Answered
     * with OK ran total actionResults [skipped decisions]; see {@link #encodeActionResults}; a bridge
     * older than v11 omits actionResults. skipped and decisions are as on TRIGGER, sent when either is non-empty.
     */
    public static final String CMD_RUN = "RUN";
    /** TEST_ACTION {actions:[one action]}: private ActionTestResult JSON, never telemetry. */
    public static final String CMD_TEST_ACTION = "TEST_ACTION";
    /**
     * PRESS_SEND {"packageName":…,"text":…,"contactName":…,"number":…,"pinned":…}: send_message's "Send
     * automatically" (number as digits; the chat's header must show the name or number, unless
     * "pinned": the app opened it by a link naming that one chat), sent by the app
     * right after it opened that chat. A command of its own rather than an action type, so no script
     * in the config can reach it. Answered with OK and one outcome word, {@link #PRESS_SEND_OK} on success.
     */
    public static final String CMD_PRESS_SEND = "PRESS_SEND";
    /** Opens the selected assistant's voice-interaction session, after the app's role guard. */
    public static final String CMD_SHOW_ASSISTANT = "SHOW_ASSISTANT";
    /**
     * TEACH start|changed|back|clear: "Teach a setting" snapshots, held in memory only. start and
     * clear answer "ok"; changed answers how many keys moved; back answers the
     * {@link SettingsTeach} result JSON and forgets the snapshots.
     */
    public static final String CMD_TEACH = "TEACH";
    /**
     * SHORTCUTS <package>: that app's launcher shortcuts for the "Launch app shortcut" picker,
     * answered with OK and a one-line JSON array of {"id","label"}, or "unavailable".
     */
    public static final String CMD_SHORTCUTS = "SHORTCUTS";
    /**
     * HOLD <keyCode> <ttlMs>: no gesture of that key runs for that long (0 ends it), answered "OK held". The app renews it
     * while it records or tests "Your own pattern", so a test press never runs the key's shortcuts,
     * and a dead app's hold lapses on its own within {@link #MAX_HOLD_MS}.
     */
    public static final String CMD_HOLD = "HOLD";
    public static final long MAX_HOLD_MS = 5_000L;
    public static final String PRESS_SEND_OK = "ok";
    /** Send was tapped but the field did not visibly empty: the message may have gone out. */
    public static final String PRESS_SEND_UNCONFIRMED = "unconfirmed";
    /** The chat app never came to the front, so nothing was read or tapped. */
    public static final String PRESS_SEND_TIMEOUT = "timeout";
    /** The chat came to the front but the safety lock never held (message, recipient or Send not seen). */
    public static final String PRESS_SEND_NOT_FOUND = "not-found";
    /** The screen was off or locked, at the start or just before the tap. */
    public static final String PRESS_SEND_LOCKED = "locked";
    public static final String PRESS_SEND_TAP_FAILED = "tap-failed";

    /** Bridge -> client. */
    public static final String MSG_OK = "OK";
    public static final String MSG_PONG = "PONG";
    public static final String MSG_ERROR = "ERROR";
    public static final String MSG_CHALLENGE = "CHALLENGE";
    public static final String MSG_EVENT = "EVENT";
    /**
     * TRIGGER ts keyCode pressType scriptId success actionResults runId pending held skipped decisions; see
     * {@link #encodeActionResults}; held=1: an "Only while held" press; the app puts back its own share on RELEASE.
     * skipped: {@link #encodeIndices} of the steps that never ran; decisions: each If's outcome
     * ({@link ActionBlocks#encodeDecisions}), so the app runs its own share in the same branches. Both
     * are left off when both are empty.
     */
    public static final String MSG_TRIGGER = "TRIGGER";
    /** Same fields as TRIGGER, but display only: a pending match or a retained completed report. */
    public static final String MSG_FEEDBACK = "FEEDBACK";
    public static final String MSG_DEVICE = "DEVICE";
    /** RELEASE keyCode: an "Only while held" long press reported by TRIGGER was let go; the app undoes its own share. */
    public static final String MSG_RELEASE = "RELEASE";
    /** Display-only mode feedback. The durable value stays in the app-created mode file, never in telemetry. */
    public static final String MSG_MODE = "MODE";
    /**
     * SENSITIVE packageName aside|restored|leaving: the bridge turned a sensitive app's switches off,
     * or back on, or (leaving) is about to turn wireless debugging off for it and end. Display only,
     * like MODE: the app shows its notice; delivery never changes state.
     */
    public static final String MSG_SENSITIVE = "SENSITIVE";
    public static final String SENSITIVE_ASIDE = "aside";
    public static final String SENSITIVE_RESTORED = "restored";
    public static final String SENSITIVE_LEAVING = "leaving";
    public static final String MSG_BYE = "BYE";

    /** Longest line either end reads before a connection has logged in; HELLO2, CHALLENGE and AUTH are far shorter. */
    public static final int MAX_LOGIN_LINE = 4096;

    /** Longest line after it: a RUN chain, a TEST_ACTION result. */
    public static final int MAX_LINE = 1 << 20;

    public static String readLine(Reader in, int max) throws IOException {
        return readLine(in, max, Long.MAX_VALUE);
    }

    /**
     * One control-socket line, read the same way on both ends: more than [max] characters before the
     * newline, or a line still unfinished at [deadlineNanos] ({@link System#nanoTime}), ends the
     * connection instead of growing a buffer until the process runs out of memory. The deadline is
     * checked between characters, so the socket's read timeout bounds a peer that sends nothing at
     * all. Null at the end of the stream.
     */
    public static String readLine(Reader in, int max, long deadlineNanos) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) {
                return line.length() == 0 ? null : line.toString();
            }
            if (line.length() >= max || (deadlineNanos != Long.MAX_VALUE && System.nanoTime() - deadlineNanos > 0)) {
                throw new IOException("Control line over its limit");
            }
            line.append((char) c);
        }
        int end = line.length();
        if (end > 0 && line.charAt(end - 1) == '\r') {
            line.setLength(end - 1);
        }
        return line.toString();
    }

    /**
     * The TRIGGER line's last field: one {@code type=1|0} per configured action, in script order,
     * comma-separated. Only catalog type ids travel here, never an action's params.
     */
    public static String encodeActionResults(List<String> types, boolean[] ok) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < types.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(types.get(i)).append('=').append(ok[i] ? '1' : '0');
        }
        return out.toString();
    }

    /** Chain indices, comma-separated, in the order given; empty for none. */
    public static String encodeIndices(java.util.Collection<Integer> indices) {
        StringBuilder out = new StringBuilder();
        for (Integer index : indices) {
            if (out.length() > 0) out.append(',');
            out.append(index);
        }
        return out.toString();
    }

    /** Null when the field is missing (an older bridge) or malformed; the app then trusts the success flag. */
    public static List<Map.Entry<String, Boolean>> decodeActionResults(String field) {
        if (field == null) {
            return null;
        }
        List<Map.Entry<String, Boolean>> results = new ArrayList<>();
        if (field.isEmpty()) {
            return results;
        }
        for (String pair : field.split(",", -1)) {
            int eq = pair.lastIndexOf('=');
            if (eq <= 0 || eq != pair.length() - 2) {
                return null;
            }
            char flag = pair.charAt(eq + 1);
            if (flag != '0' && flag != '1') {
                return null;
            }
            results.add(new AbstractMap.SimpleImmutableEntry<>(pair.substring(0, eq), flag == '1'));
        }
        return results;
    }

    public static String configPath(String externalFilesDir) {
        return externalFilesDir + "/" + CONFIG_NAME;
    }
}
