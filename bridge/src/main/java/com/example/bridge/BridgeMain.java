package com.example.bridge;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Entry point of the detached System Bridge.
 *
 * <p>Launched by app_process as the shell UID from a session that has already been detached
 * (setsid + nohup), so this process has no parent in the app's process tree and is unaffected
 * when the OEM lifecycle manager kills the app. Everything it needs — the mapping config, the
 * control port and the auth token — is read from a file the app owns, so it never calls back
 * into the app to stay alive.
 */
public final class BridgeMain implements GeteventReader.Listener, EventServer.Listener,
        PressTimingMachine.Listener {

    private static final long CONFIG_POLL_MS = 1000L;
    private static final long MAX_DELAY_MS = 5000L;
    private static final int MAX_REPEAT_COUNT = 20;

    private final File configFile;
    /** From the spawn command only, never from disk: it keys the control handshake and the config signature. */
    private final String token;
    // 5 missed 1 s polls: the app's rewrite never removes the file, so this only trips on uninstall.
    private final MissingConfigWatch missingConfig = new MissingConfigWatch(5);
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "arda-bridge-timer");
                thread.setDaemon(true);
                return thread;
            });

    private final ExecutorService actionExecutor =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "arda-bridge-actions");
                thread.setDaemon(true);
                return thread;
            });

    private final TorchController torch = new TorchController();
    private final RingerController ringer = new RingerController();
    private BrightnessScale brightnessScale;
    private final BridgeModes modes;
    private final ConstraintEvaluator constraints;
    /** Script id -> elapsedRealtime of its last run, for the cooldown constraint. */
    private final Map<String, Long> lastRunByScript = new ConcurrentHashMap<>();
    private PressTimingMachine pressTiming;
    private final ChordTracker chords = new ChordTracker();
    /** Keys with a "Your own pattern" shortcut resolve here instead of {@link #pressTiming}. */
    private final PatternTracker patterns = new PatternTracker();
    /** The key on which no gesture runs for now: the app is recording or testing a pattern (HOLD). */
    private final KeyHold hold = new KeyHold();
    /** "Only while held" long presses run and not yet put back. Touched only on actionExecutor. */
    private final HeldPresses heldPresses = new HeldPresses(new HeldPresses.Out() {
        @Override
        public boolean down(int keyCode) {
            PressTimingMachine timing = pressTiming;
            return (timing != null && timing.isHeld(keyCode)) || patterns.isHeld(keyCode);
        }

        @Override
        public void release(int keyCode) {
            server.broadcastRelease(keyCode);
        }

        @Override
        public String read(String kind) {
            return undoState(kind);
        }

        @Override
        public void putBack(Map<String, String> before, List<BridgeConfig.Action> letGo) {
            putBackHeld(before, letGo);
        }

        @Override
        public List<BridgeConfig.Action> letGo(String scriptId, int keyCode) {
            return config.letGo(scriptId, keyCode);
        }

        @Override
        public void later(Runnable task, long delayMs) {
            try {
                scheduler.schedule(() -> actionExecutor.execute(task), delayMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                // Exiting: endAll(true) puts it back.
            }
        }

        @Override
        public void save(String note) {
            saveHeldNote(note);
        }
    });
    private EventServer server;
    private GeteventReader reader;
    /** Null when it could not be set up; key handling never depends on it. */
    private volatile SensitiveAppGuard sensitive;

    private volatile BridgeConfig config;
    private volatile long configLastModified;
    private long lastFeedbackRunId;
    private final java.util.concurrent.atomic.AtomicBoolean feedbackWakePending =
            new java.util.concurrent.atomic.AtomicBoolean();

    @Override
    public void onFeedbackWakeRequested() {
        BridgeConfig current = config;
        if (current == null || !current.capsuleFeedbackEnabled || !current.globallyEnabled
                || !current.packageName.matches("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")
                || !feedbackWakePending.compareAndSet(false, true)) return;
        scheduler.execute(() -> {
            try {
                // Fixed internal component, no payload/credentials in the intent or process log.
                Process process = new ProcessBuilder("am", "startservice", "-a",
                        "com.example.capsule.SHOW_FEEDBACK", "-n",
                        current.packageName + "/com.example.capsule.CapsuleFeedbackService")
                        .redirectOutput(new File("/dev/null"))
                        .redirectError(new File("/dev/null")).start();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroy();
                }
            } catch (Exception ignored) {
                BridgeLog.w("Capsule service wake unavailable");
            } finally {
                feedbackWakePending.set(false);
            }
        });
    }

    private BridgeMain(File configFile, String token) {
        this.configFile = configFile;
        this.token = token;
        // Sibling of the disposable bridge directory, created by the app before config publication.
        this.modes = BridgeModes.open(configFile);
        this.constraints = new ConstraintEvaluator(torch, modes);
    }

    /** This bridge's working directory, from the launcher's --base; older scripts omit it. */
    private static volatile String baseDir = BridgeProtocol.BASE_DIR;

    static String baseDir() {
        return baseDir;
    }

    public static void main(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--base".equals(args[i]) && BridgeProtocol.isValidBaseDir(args[i + 1])) {
                baseDir = args[i + 1];
            }
        }
        File base = new File(baseDir);
        if (!base.exists() && !base.mkdirs()) {
            System.err.println("Cannot create " + base);
        }
        BridgeLog.init(new File(base, BridgeProtocol.LOG_NAME));

        String configPath = null;
        String token = null;
        for (int i = 0; i < args.length - 1; i++) {
            if ("--config".equals(args[i])) {
                configPath = args[i + 1];
            }
            if ("--token".equals(args[i])) {
                token = args[i + 1];
            }
        }
        if (configPath == null || !BridgeAuth.isToken(token)) {
            BridgeLog.w("Missing --config or --token argument; refusing to start");
            System.exit(2);
            return;
        }
        try {
            new BridgeMain(new File(configPath), token).start();
        } catch (Throwable t) {
            BridgeLog.e("Bridge failed to start", t);
            System.exit(1);
        }
    }

    private void start() throws Exception {
        Looper.prepareMainLooper();

        config = BridgeConfig.readSigned(configFile, token);
        configLastModified = configFile.lastModified();
        if (config.port <= 0) {
            BridgeLog.w("Config has no control port; refusing to start");
            System.exit(2);
            return;
        }
        BridgeLog.i("Bridge v" + BridgeProtocol.VERSION + " starting: pid="
                + android.os.Process.myPid() + " uid=" + android.os.Process.myUid()
                + " scripts=" + config.scripts.size() + " port=" + config.port);

        server = new EventServer(config.port, token, this);
        try {
            server.bind();
        } catch (Exception e) {
            // Another bridge instance already owns the port. Leave it running and exit quietly:
            // relaunching would leave two readers competing for the same gestures.
            BridgeLog.w("Control port " + config.port + " already bound; another bridge is running. Exiting.");
            System.exit(3);
            return;
        }

        // Now that this is the only bridge: switches a killed predecessor left off come back first.
        try {
            SensitiveAppGuard guard = new SensitiveAppGuard(new File(baseDir), new SensitiveAppGuard.Reporter() {
                @Override
                public void report(String packageName, boolean steppedAside) {
                    server.broadcastSensitive(packageName, steppedAside);
                }

                @Override
                public void leaving(String packageName) {
                    server.broadcastSensitiveLeaving(packageName, 500L);
                    releaseHardware();
                }
            });
            guard.restoreLeftovers(config.packageName);
            // A no-op once the guard is leaving for wireless debugging: that exit puts nothing back.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> guard.restoreAll(1_500L), "arda-bridge-sensitive-exit"));
            sensitive = guard;
        } catch (Throwable t) {
            BridgeLog.w("Sensitive apps unavailable: " + t.getClass().getSimpleName());
        }

        pressTiming = new PressTimingMachine(scheduler, this);

        ringer.initialize();

        Context context = SystemContext.create();
        brightnessScale = BrightnessSettings.scale(context);
        if (context != null) {
            torch.initialize(context);
        } else {
            BridgeLog.w("No system context; torch actions will be unavailable");
        }
        // Queued before the key reader starts, so it runs ahead of any press.
        actionExecutor.execute(() -> SideKey.endLeftMemo(new File(baseDir)));
        actionExecutor.execute(this::putBackHeldLeftovers);

        Thread serverThread = new Thread(server, "arda-bridge-server");
        serverThread.setDaemon(true);
        serverThread.start();

        reader = new GeteventReader(this);
        Thread readerThread = new Thread(reader, "arda-bridge-getevent");
        readerThread.setDaemon(true);
        readerThread.start();

        scheduler.scheduleWithFixedDelay(this::reloadConfigIfChanged,
                CONFIG_POLL_MS, CONFIG_POLL_MS, TimeUnit.MILLISECONDS);

        requestBatteryWhitelist(config.packageName);

        SensitiveAppGuard guard = sensitive;
        if (guard != null) guard.onConfig(config);

        server.setStatus("running");
        BridgeLog.i("Bridge running");

        // The main thread owns the Looper so CameraManager torch callbacks are delivered.
        Looper.loop();
    }

    /**
     * Exempts the app from Doze while the bridge is set up.
     *
     * The shell UID may change the whitelist, the app UID may not, so this is done here. It only
     * helps the app: this process is not managed by the app standby machinery at all, and its
     * survival comes from being detached rather than from any exemption.
     */
    private void requestBatteryWhitelist(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        try {
            Process process = new ProcessBuilder(
                    "dumpsys", "deviceidle", "whitelist", "+" + packageName)
                    .redirectErrorStream(true)
                    .start();
            process.waitFor();
            BridgeLog.i("deviceidle whitelist +" + packageName + " exited " + process.exitValue());
        } catch (Exception e) {
            // Optional hardening: an OEM build may refuse or rename the command.
            BridgeLog.w("Could not add " + packageName + " to the deviceidle whitelist: " + e);
        }
    }

    private void reloadConfigIfChanged() {
        try {
            long modified = configFile.lastModified();
            if (missingConfig.shouldShutDown(configFile.exists())) {
                BridgeLog.w("Config file gone (app uninstalled?); shutting down");
                shutDown();
                return;
            }
            if (modified == configLastModified || modified == 0L) {
                return;
            }
            // Noted before the read: a document that fails (an unsigned change) is reported once,
            // not every poll; the app's next write is a new modification and is read again.
            configLastModified = modified;
            BridgeConfig updated = BridgeConfig.readSigned(configFile, token);
            // Rewritten or re-requested with nothing changed: no reset, and a held press stays held.
            if (updated.sameDocument(config)) return;
            if (updated.port != config.port) {
                BridgeLog.w("Control port changed in config; a bridge restart is required to apply it");
            }
            config = updated;
            // Same lock as onKeyEvent, so a reset never lands between a chord decision and its commands.
            synchronized (chords) {
                chords.reset();
                pressTiming.reset();
                patterns.reset();
            }
            // A reset press never reports its release: let go of every held one now, so nothing stays on.
            actionExecutor.execute(() -> heldPresses.endAll(false));
            SensitiveAppGuard guard = sensitive;
            if (guard != null) guard.onConfig(updated);
            BridgeLog.i("Config reloaded: scripts=" + updated.scripts.size()
                    + " globallyEnabled=" + updated.globallyEnabled);
        } catch (Exception e) {
            BridgeLog.w("Config reload failed, keeping previous config: " + e);
        }
    }

    // ---- getevent ----

    @Override
    public void onKeyEvent(KeyEventMapping.ParsedKey key, String deviceName) {
        BridgeConfig current = config;
        long now = System.currentTimeMillis();
        boolean down = key.action == KeyEventMapping.ACTION_DOWN;
        boolean mapped = current.isMappedKey(key.androidKeyCode);

        String source = "Advanced Mode (" + key.kernelName
                + (deviceName != null && !deviceName.isEmpty() ? "; " + deviceName : "")
                + (key.device != null ? "; " + key.device : "") + ")";
        server.broadcastKeyEvent(now, key.androidKeyCode, down, mapped, source);

        if (!mapped) {
            return;
        }
        // Lock order: chords, then pressTiming's own lock. onGesture never takes chords.
        synchronized (chords) {
            List<List<Integer>> liveChords = current.chords();
            for (ChordTracker.Command command : chords.onEvent(key.androidKeyCode, down, now, liveChords, current.soloKeys())) {
                if (command.kind == ChordTracker.CANCEL) {
                    pressTiming.cancel(command.keyCode);
                    patterns.cancel(command.keyCode);
                    continue;
                }
                // Patterns are one key only, so a chord id never has a setup. Same split as KeyGestureFeed.
                PatternTracker.Setup setup = current.patternSetup(command.keyCode);
                if (setup != null) {
                    onPatternResult(command.keyCode, patterns.onEvent(command.keyCode, command.down, now, setup), now);
                } else {
                    pressTiming.onEvent(command.keyCode, command.down, now,
                            current.doublePressWindowFor(command.keyCode), current.longPressThresholdFor(command.keyCode),
                            PressTimingMachine.singlePressAt(command.keyCode, current.pressTypesFor(command.keyCode), liveChords));
                }
            }
        }
    }

    @Override
    public void onDevicesChanged(Map<String, String> devicesByPath) {
        for (Map.Entry<String, String> entry : devicesByPath.entrySet()) {
            server.broadcastDevice(entry.getKey(), entry.getValue());
        }
    }

    @Override
    public void onStreamError(String message) {
        server.setStatus("getevent-restarting");
    }

    /** Runs what [result] fired and arms its next step; [at] is the time the result was computed for. */
    private void onPatternResult(int keyCode, PatternTracker.Result result, long at) {
        for (PatternTracker.Gesture gesture : result.fired) {
            onGesture(keyCode, gesture.pressType, gesture.pattern);
        }
        if (result.longReleased) onLongReleased(keyCode);
        long due = result.deadline;
        if (due != PatternTracker.NONE) {
            scheduler.schedule(() -> onPatternResult(keyCode, patterns.onTimer(keyCode, due), due),
                    Math.max(0L, due - at), TimeUnit.MILLISECONDS);
        }
    }

    /** The app is recording or testing a pattern on [keyCode]: no gesture of it runs for [ttlMs] (0 ends it). See BridgeProtocol.CMD_HOLD. */
    @Override
    public String onHoldRequested(int keyCode, long ttlMs) {
        hold.set(keyCode, ttlMs, SystemClock.elapsedRealtime());
        return "held";
    }

    // ---- gestures ----

    /**
     * Actions run off the caller's thread: this is invoked from the getevent reader thread, and an
     * action chain can block for seconds (a delay, or an {@code input keyevent} subprocess). The
     * executor is single-threaded so chained actions still run in order.
     */
    @Override
    public void onGesture(int keyCode, String pressType) {
        onGesture(keyCode, pressType, null);
    }

    /**
     * "Only while held": the key whose long press was reported is let go. Queued behind that press's
     * own task, so the app always reads its TRIGGER before this RELEASE.
     */
    @Override
    public void onLongReleased(int keyCode) {
        actionExecutor.execute(() -> heldPresses.end(keyCode));
    }

    /** [pattern]: the one a PATTERN gesture matched (a MULTI_PRESS one: its count), else null. */
    private void onGesture(int keyCode, String pressType, PressPattern pattern) {
        BridgeConfig current = config;
        // Cooldowns use the physical gesture's time, even when earlier actions delay this task.
        long now = SystemClock.elapsedRealtime();
        // "Try it" and recording in the app: the press is a test, not a shortcut.
        if (hold.holds(keyCode, now)) return;
        actionExecutor.execute(() -> {
            // The previous gesture's mode pulses may still be playing after its trigger report.
            // Wait before matching, so mode_is and this gesture's own haptic keep their order.
            if (!modes.awaitBuzz()) return;
            // Evaluate after earlier gestures finish, including a queued cycle_mode. Otherwise a
            // rapid second key could select the old mode while the first action is still queued.
            List<BridgeConfig.Script> matched = new ArrayList<>();
            for (BridgeConfig.Script script : current.scriptsFor(keyCode, pressType, pattern)) {
                if (!constraintsSatisfied(script, current.foregroundReadable) || !cooldownAllows(script, now)) {
                    continue;
                }
                lastRunByScript.put(script.id, now);
                matched.add(script);
            }
            // Select all shortcuts before running any: a mode change in this gesture must not
            // make another mode's shortcut on the SAME gesture match as well.
            List<Long> runIds = new ArrayList<>();
            for (BridgeConfig.Script script : matched) {
                long runId = lastFeedbackRunId = Math.max(lastFeedbackRunId + 1, SystemClock.uptimeMillis());
                runIds.add(runId);
                if (current.capsuleFeedbackEnabled) {
                    server.broadcastPending(System.currentTimeMillis(), keyCode, pressType, script.id,
                            BridgeProtocol.encodeActionResults(typesOf(script.actions), new boolean[script.actions.size()]), runId);
                }
            }
            for (int i = 0; i < matched.size(); i++) {
                BridgeConfig.Script script = matched.get(i);
                long runId = runIds.get(i);
                // "Only while held": what it changes is noted first and put back on the release (HeldPresses).
                boolean held = BridgeConfig.PRESS_LONG.equals(pressType) && BridgeConfig.heldOn(script, keyCode);
                HeldPresses.Run heldRun = held ? heldPresses.start(keyCode, script) : null;
                if (BridgeConfig.waitsLong(script.actions)) {
                    // ponytail: one thread per long-waiting run, never cancelled; a bridge restart drops it.
                    // On the queue its Wait would hold every other key press until it ends.
                    Thread thread = new Thread(() -> {
                        java.util.Set<String> ranKinds = runScript(script, keyCode, pressType, runId, held);
                        if (heldRun != null) actionExecutor.execute(() -> heldPresses.ran(heldRun, ranKinds));
                    }, "long-wait");
                    thread.setDaemon(true);
                    thread.start();
                    continue;
                }
                java.util.Set<String> ranKinds = runScript(script, keyCode, pressType, runId, held);
                if (heldRun != null) heldPresses.ran(heldRun, ranKinds);
                // The trigger is already out. Hold the queue so the next script cannot replace the pulses.
                if (!modes.awaitBuzz()) return;
            }
        });
    }

    private boolean constraintsSatisfied(BridgeConfig.Script script, boolean foregroundReadable) {
        return constraintsSatisfied(script.constraints, script.matchAny, foregroundReadable);
    }

    private boolean constraintsSatisfied(List<BridgeConfig.Constraint> list, boolean matchAny, boolean foregroundReadable) {
        if (list.isEmpty()) return true;
        return ConstraintMatch.matches(list, matchAny, c -> c.type,
                matchAny ? c -> constraints.isKnownTrue(c, foregroundReadable)
                        : c -> constraints.isSatisfied(c, foregroundReadable));
    }

    /** The per-script half of the cooldown constraint. Mirrors HardwareKeyTriggerCoordinator.passesCooldown. */
    private boolean cooldownAllows(BridgeConfig.Script script, long now) {
        for (BridgeConfig.Constraint constraint : script.constraints) {
            if (BridgeConfig.CONSTRAINT_COOLDOWN.equals(constraint.type)
                    && !ConstraintNegation.cooldownAllows(lastRunByScript.get(script.id),
                            constraint.params, now)) {
                return false;
            }
        }
        return true;
    }

    /**
     * "repeat_previous" has no meaning as a standalone action; it replays whichever real action
     * immediately preceded it in this same list, so it's expanded here rather than passed to
     * {@link #executeAction}. A leading "repeat_previous" (no previous action yet) fails safe.
     * Mirrors the equivalent expansion in the app's ScriptActionExecutor.execute(List).
     */
    private java.util.Set<String> runScript(BridgeConfig.Script script, int keyCode, String pressType, long runId) {
        return runScript(script, keyCode, pressType, runId, false);
    }

    /**
     * [held]: an "Only while held" run; its TRIGGER says so, so the app can put back its own share on RELEASE.
     * Returns the {@link UndoKinds} keys of actions that actually executed (excluding steps skipped by
     * per-action conditions) so {@link HeldPresses} never undoes a skipped step.
     */
    private java.util.Set<String> runScript(BridgeConfig.Script script, int keyCode, String pressType, long runId, boolean held) {
        // One result per configured action for the app's run log; a "repeat_previous" counts as ok
        // only if every repetition was.
        // The bridge owns the trigger haptic: the app process may be dead (OEM kill) and could not
        // buzz on the TRIGGER broadcast. Once per press; the app no longer vibrates for these.
        BridgeConfig current = config;
        if (current != null && current.shouldVibrate(script)) {
            java.util.List<Long> pattern = current.hapticPatternFor(script);
            long duration = BuzzPattern.total(pattern); // What the pauses below wait out.
            Runnable buzz = () -> {
                if (pattern.size() == 1) vibrate(duration);
                else ShellBuzz.play(BuzzPattern.waveform(pattern), false);
            };
            long modePause = BridgeModes.triggerPause(script.actions, duration);
            for (BridgeConfig.Action action : script.actions) {
                modePause = Math.max(modePause, RingerBuzz.triggerPause(action.type, action.params, duration));
            }
            if (modePause > 0) {
                buzz.run();
                if (!sleepFor(Long.toString(modePause))) return java.util.Collections.emptySet();
            } else {
                // Nothing below waits for the buzz: start it beside the actions, not before them (a shell spawn, ~0.1 s).
                Thread thread = new Thread(buzz, "trigger-buzz");
                thread.setDaemon(true);
                thread.start();
            }
        }
        List<BridgeConfig.Action> actions = script.actions;
        boolean[] ok = new boolean[actions.size()];
        java.util.Arrays.fill(ok, true);
        java.util.Set<String> ranKinds = new java.util.LinkedHashSet<>();
        boolean foregroundReadable = current != null && current.foregroundReadable;
        java.util.Set<Integer> skipped = new java.util.LinkedHashSet<>();
        List<Boolean> decisions = new ArrayList<>();
        runActions(actions, foregroundReadable, skipped, decisions, (index, action, success) -> {
            ok[index] &= success;
            String kind = UndoKinds.keyOf(action.type, action.params);
            if (kind != null) ranKinds.add(kind);
            logActionResult(script, keyCode, pressType, action, success);
        });
        // One broadcast per physical press, not per action, mirroring the app process's own
        // per-script counting in HardwareKeyTriggerCoordinator.executeActions; otherwise a
        // multi-action script vibrates and increments "Triggers today" once per action.
        // The skipped steps and each If's outcome let the app run its own share in the same branches.
        server.broadcastTrigger(System.currentTimeMillis(), keyCode, pressType, script.id, true,
                BridgeProtocol.encodeActionResults(typesOf(actions), ok), runId, held,
                BridgeProtocol.encodeIndices(skipped), ActionBlocks.encodeDecisions(decisions));
        return ranKinds;
    }

    private static List<String> typesOf(List<BridgeConfig.Action> actions) {
        List<String> types = new ArrayList<>();
        for (BridgeConfig.Action action : actions) {
            types.add(action.type);
        }
        return types;
    }

    /** Runs one chain, evaluating per-action conditions live and expanding "repeat_previous". */
    private int runActions(List<BridgeConfig.Action> actions, boolean foregroundReadable,
            java.util.Set<Integer> skippedIndices, ActionReporter reporter) {
        return runActions(actions, foregroundReadable, skippedIndices, null, reporter);
    }

    private int runActions(List<BridgeConfig.Action> actions, boolean foregroundReadable,
            java.util.Set<Integer> skippedIndices, List<Boolean> decisions, ActionReporter reporter) {
        return runActionChain(
                actions,
                action -> constraintsSatisfied(action.constraints, action.matchAny, foregroundReadable),
                this::executeAction,
                constraints::clearCache,
                skippedIndices,
                decisions,
                reporter);
    }

    /**
     * Pure chain-runner shared by live execution and JVM tests; mirrors the app's
     * {@code ScriptActionExecutor.runEach}:
     * <ul>
     *   <li>The list is walked by {@link ActionBlocks.Walk}: an If's conditions are evaluated live when
     *       it is reached and pick its own steps or its Otherwise; a Repeat runs its steps that many times.</li>
     *   <li>Each step's per-action conditions are evaluated live right before it runs (after any prior
     *       delay or state-changing step).</li>
     *   <li>Unmatched steps are skipped cleanly: not executed, not reported as failures. Every step that
     *       never ran (skipped each time, or in a branch not taken) is recorded in {@code skippedIndices}
     *       when non-null; markers never are.</li>
     *   <li>{@code repeat_previous} repeats the step the walk reached right before it. If that step was
     *       skipped by its conditions, {@code repeat_previous} also skips cleanly.</li>
     * </ul>
     * [decisions], when non-null, receives each If's outcome in walk order: the app follows it to run
     * its own share in the same branches and repetitions ({@link ActionBlocks#encodeDecisions}).
     */
    static int runActionChain(
            List<BridgeConfig.Action> actions,
            java.util.function.Predicate<BridgeConfig.Action> conditionsMatch,
            java.util.function.Predicate<BridgeConfig.Action> execute,
            Runnable afterStep,
            java.util.Set<Integer> skippedIndices,
            ActionReporter reporter) {
        return runActionChain(actions, conditionsMatch, execute, afterStep, skippedIndices, null, reporter);
    }

    static int runActionChain(
            List<BridgeConfig.Action> actions,
            java.util.function.Predicate<BridgeConfig.Action> conditionsMatch,
            java.util.function.Predicate<BridgeConfig.Action> execute,
            Runnable afterStep,
            java.util.Set<Integer> skippedIndices,
            List<Boolean> decisions,
            ActionReporter reporter) {
        int ran = 0;
        boolean[] didRun = new boolean[actions.size()];
        BridgeConfig.Action previous = null;
        boolean previousSkipped = false;
        ActionBlocks.Walk walk = ActionBlocks.Walk.of(actions, a -> a.type, a -> a.params.get("count"));
        for (int index = walk.next(); index >= 0; index = walk.next()) {
            BridgeConfig.Action action = actions.get(index);
            if (walk.isIf(index)) {
                boolean taken = conditionsMatch.test(action);
                if (decisions != null) decisions.add(taken);
                walk.decide(taken);
                continue;
            }
            if (BridgeConfig.ACTION_REPEAT_PREVIOUS.equals(action.type)) {
                if (!conditionsMatch.test(action) || previousSkipped) {
                    continue;
                }
                Integer count = parseInt(action.params.get("count"));
                int clamped = count == null ? 0 : Math.max(0, Math.min(MAX_REPEAT_COUNT, count));
                if (previous == null || clamped <= 0) {
                    didRun[index] = true;
                    reporter.report(index, action, false);
                } else {
                    for (int i = 0; i < clamped; i++) {
                        if (!conditionsMatch.test(previous)) {
                            continue;
                        }
                        didRun[index] = true;
                        boolean success = execute.test(previous);
                        if (afterStep != null) afterStep.run();
                        ran += success ? 1 : 0;
                        reporter.report(index, previous, success);
                    }
                }
                continue;
            }
            previous = action;
            if (!conditionsMatch.test(action)) {
                previousSkipped = true;
                continue;
            }
            previousSkipped = false;
            didRun[index] = true;
            boolean success = execute.test(action);
            if (afterStep != null) afterStep.run();
            ran += success ? 1 : 0;
            reporter.report(index, action, success);
        }
        if (skippedIndices != null) {
            for (int i = 0; i < actions.size(); i++) {
                if (!didRun[i] && !ActionBlocks.isMarker(actions.get(i).type)) skippedIndices.add(i);
            }
        }
        return ran;
    }

    /** [index] is the configured action's position; a repeat reports once per repetition. */
    interface ActionReporter {
        void report(int index, BridgeConfig.Action action, boolean success);
    }

    /**
     * The editor's Run button and the app's automations, so both do what a real press does rather
     * than what the app process alone can do. No trigger broadcast: the app counts and buzzes for
     * an automation itself, and a test press must not do either. The reply ends with the same
     * per-action field a TRIGGER carries, for the automation's run log.
     */
    @Override
    public String onTestActionRequested(String payloadJson) {
        long start = System.nanoTime();
        ActionTestResult result;
        try {
            List<BridgeConfig.Action> actions = BridgeConfig.parseActions(payloadJson);
            if (actions.size() != 1) throw new IllegalArgumentException();
            BridgeConfig.Action action = actions.get(0);
            switch (action.type) {
                case BridgeConfig.ACTION_SHELL_COMMAND:
                    result = ShellKeyInjector.shellCommand(action.params, true);
                    break;
                case BridgeConfig.ACTION_HTTP_REQUEST:
                    result = HttpAction.execute(action.params);
                    break;
                default:
                    ActionTestResult[] system = new ActionTestResult[1];
                    ShellKeyInjector.TEST_CAPTURE.set(system);
                    try {
                        boolean ok = executeAction(action);
                        result = system[0] == null ? ActionTestResult.outcome(ok, start)
                                : new ActionTestResult(ok, system[0].exitCode, null, ActionTestResult.elapsed(start),
                                        system[0].timedOut, system[0].output);
                    } finally {
                        ShellKeyInjector.TEST_CAPTURE.remove();
                    }
            }
        } catch (Exception ignored) {
            result = ActionTestResult.outcome(false, start);
        }
        try {
            return result.toWire();
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private SettingsTeach.Snapshot teachStart, teachChanged;
    private long teachStartedAt;

    /**
     * "Teach a setting". The snapshots hold device names and ids, so they live only in these fields
     * and are dropped on success, clear, or after 10 minutes. A "back" that finds nothing keeps them,
     * so the user can tap again once they have really changed the switch back.
     */
    @Override
    public String onShortcutsRequested(String packageName) {
        if (!packageName.matches("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")) return "unavailable";
        java.util.List<String[]> shortcuts = AppShortcuts.list(packageName);
        if (shortcuts == null) return "unavailable";
        org.json.JSONArray out = new org.json.JSONArray();
        try {
            for (String[] s : shortcuts) out.put(new org.json.JSONObject().put("id", s[0]).put("label", s[1]));
        } catch (org.json.JSONException e) {
            return "unavailable";
        }
        return out.toString();
    }

    @Override
    public synchronized String onTeachRequested(String step) {
        if (teachStart != null && System.nanoTime() / 1_000_000L - teachStartedAt > 10 * 60_000L) clearTeach();
        switch (step) {
            case "start":
                teachStart = settingsSnapshot();
                teachChanged = null;
                teachStartedAt = System.nanoTime() / 1_000_000L;
                return "ok";
            case "changed":
                if (teachStart == null) return "expired";
                teachChanged = settingsSnapshot();
                return String.valueOf(SettingsTeach.moved(teachStart, teachChanged));
            case "back": {
                if (teachStart == null || teachChanged == null) return "expired";
                SettingsTeach.Result result = SettingsTeach.result(teachStart, teachChanged, settingsSnapshot());
                if (!SettingsTeach.NONE.equals(result.status)) clearTeach();
                return teachJson(result);
            }
            default:
                clearTeach();
                return "ok";
        }
    }

    private void clearTeach() {
        teachStart = null;
        teachChanged = null;
    }

    private static SettingsTeach.Snapshot settingsSnapshot() {
        SettingsTeach.Snapshot snapshot = new SettingsTeach.Snapshot();
        for (String ns : LearnedSetting.NAMESPACES) {
            SettingsTeach.put(snapshot, ns, ShellKeyInjector.runShellForOutputUnlogged("settings", "list", ns));
        }
        return snapshot;
    }

    static String teachJson(SettingsTeach.Result result) {
        try {
            org.json.JSONArray changes = new org.json.JSONArray();
            for (SettingsTeach.Change c : result.changes) {
                changes.put(new org.json.JSONObject().put("ns", c.namespace).put("key", c.key)
                        .put("changed", c.changed).put("back", c.back));
            }
            return new org.json.JSONObject().put("status", result.status).put("changes", changes).toString();
        } catch (org.json.JSONException e) {
            return "{\"status\":\"none\",\"changes\":[]}";
        }
    }

    @Override
    public String onRunRequested(String payloadJson) {
        List<BridgeConfig.Action> actions;
        try {
            actions = BridgeConfig.parseActions(payloadJson);
        } catch (Exception e) {
            // The payload carries the actions being tested, so a JSONTokener message would
            // echo the user's shell command or request body; log only the failure kind.
            BridgeLog.w("RUN payload could not be parsed: " + e.getClass().getSimpleName());
            return "0	0";
        }
        boolean[] ok = new boolean[actions.size()];
        java.util.Arrays.fill(ok, true);
        BridgeConfig current = config;
        boolean foregroundReadable = current != null && current.foregroundReadable;
        java.util.Set<Integer> skipped = new java.util.LinkedHashSet<>();
        List<Boolean> decisions = new ArrayList<>();
        int ran = runActions(actions, foregroundReadable, skipped, decisions, (index, action, success) -> {
            ok[index] &= success;
            BridgeLog.i("Run from the app: action=" + action.type + " success=" + success);
        });
        modes.awaitBuzz();
        String base = ran + "\t" + actions.size() + "\t" + BridgeProtocol.encodeActionResults(typesOf(actions), ok);
        if (skipped.isEmpty() && decisions.isEmpty()) return base;
        return base + "\t" + BridgeProtocol.encodeIndices(skipped) + "\t" + ActionBlocks.encodeDecisions(decisions);
    }

    /**
     * send_message's "Send automatically". The payload is the chat app and the message the app just
     * typed into it: user data, so only the outcome word is logged. Runs on this control connection's
     * own thread, so a press never waits behind a script's actions or holds them up.
     */
    @Override
    public String onPressSendRequested(String payloadJson) {
        String result;
        try {
            org.json.JSONObject payload = new org.json.JSONObject(payloadJson);
            String packageName = payload.optString("packageName", "");
            String text = payload.optString("text", "");
            // The recipient as the app knows it, matched against the chat's header; never logged.
            String contactName = payload.optString("contactName", "");
            String number = payload.optString("number", "");
            // The app opened the chat by a link naming that one chat (see SendButton).
            boolean pinned = payload.optBoolean("pinned", false);
            result = packageName.isEmpty() || text.trim().isEmpty() ? "bad-request"
                    : SendButton.press(packageName, text, contactName, number, pinned);
        } catch (Throwable t) {
            result = "error";
        }
        BridgeLog.i("press_send: " + result);
        return result;
    }

    @Override
    public boolean onShowAssistantRequested() {
        return AssistantLauncher.show();
    }

    private void logActionResult(BridgeConfig.Script script, int keyCode, String pressType,
            BridgeConfig.Action action, boolean success) {
        BridgeLog.i("Triggered script=" + script.id + " key=" + keyCode
                + " press=" + pressType + " action=" + action.type + " success=" + success);
    }

    /**
     * Mirrors the AVAILABLE subset of the app's ScriptActionCatalog. Every other catalog entry is
     * COMING_SOON in the app UI and is deliberately inert here, so an old persisted script
     * referencing a not-yet-implemented action fails safe instead of crashing the bridge.
     */
    private static boolean vibrate(long ms) {
        // Android 12+ moved vibration to the "vibrator_manager" service; "vibrator" is gone
        // on some 13+ builds. Try the current API first, fall back to the pre-12 one.
        String clamped = String.valueOf(ms);
        return ShellKeyInjector.runShell("cmd", "vibrator_manager", "synced",
                "-d", "arda_mapper", "oneshot", clamped)
                || ShellKeyInjector.runShell("cmd", "vibrator", "vibrate", clamped, "arda_mapper");
    }

    private boolean executeAction(BridgeConfig.Action action) {
        // A cycle_mode earlier in this chain started its pulses without blocking the trigger.
        // The next action waits here so it cannot replace that waveform.
        if (!modes.awaitBuzz()) return false;
        try {
            return runAction(action);
        } catch (Throwable t) {
            // The action executor runs on its own thread, where an uncaught throwable takes the
            // whole bridge process down with it and Advanced Mode silently stops working.
            BridgeLog.e("Action " + action.type + " threw", t);
            return false;
        }
    }

    private boolean runAction(BridgeConfig.Action action) {
        if (BridgeConfig.ACTION_CYCLE_MODE.equals(action.type)) {
            return modes.cycle(action.params, server::broadcastMode) >= 1;
        }
        if (BridgeConfig.ACTION_TOGGLE_FLASHLIGHT.equals(action.type)) {
            return torch.toggle();
        }
        if (BridgeConfig.ACTION_ENABLE_FLASHLIGHT.equals(action.type)) {
            return torch.set(true);
        }
        if (BridgeConfig.ACTION_DISABLE_FLASHLIGHT.equals(action.type)) {
            return torch.set(false);
        }
        if (BridgeConfig.ACTION_MEDIA_PLAY_PAUSE.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_PLAY_PAUSE);
        }
        if (BridgeConfig.ACTION_MEDIA_NEXT.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_NEXT);
        }
        if (BridgeConfig.ACTION_MEDIA_PREVIOUS.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_PREVIOUS);
        }
        if (BridgeConfig.ACTION_MEDIA_PLAY.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_PLAY);
        }
        if (BridgeConfig.ACTION_MEDIA_PAUSE.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_PAUSE);
        }
        if (BridgeConfig.ACTION_MEDIA_STOP.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_STOP);
        }
        if (BridgeConfig.ACTION_MEDIA_FAST_FORWARD.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_FAST_FORWARD);
        }
        if (BridgeConfig.ACTION_MEDIA_REWIND.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MEDIA_REWIND);
        }
        // KEYCODE_VOLUME_MUTE toggles Android's suggested stream (the ringer when nothing plays),
        // not media. The app toggles STREAM_MUSIC. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_VOLUME_TOGGLE_MUTE.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_VOLUME_UP.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_VOLUME_UP);
        }
        if (BridgeConfig.ACTION_VOLUME_DOWN.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_VOLUME_DOWN);
        }
        if (BridgeConfig.ACTION_DELAY.equals(action.type)) {
            String duration = action.params.get("duration");
            Long wait = duration == null ? Long.valueOf(0L) : BridgeConfig.waitMs(duration);
            return wait != null && sleepMs(wait);
        }
        if (BridgeConfig.ACTION_GO_BACK.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_BACK);
        }
        if (BridgeConfig.ACTION_GO_HOME.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_HOME);
        }
        // KEYCODE_APP_SWITCH is unbound on several gesture-navigation ROMs, where the shell key
        // is silently swallowed; Accessibility's GLOBAL_ACTION_RECENTS works everywhere. Left to
        // the app path. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_OPEN_RECENTS.equals(action.type)
                || BridgeConfig.ACTION_GO_LAST_APP.equals(action.type)) {
            return false;
        }
        // Needs Accessibility's soft-keyboard controller. Left to the app path.
        if (BridgeConfig.ACTION_HIDE_KEYBOARD.equals(action.type)) {
            return false;
        }
        // The strongest torch level is a camera characteristic, unreadable from this UID (see
        // TorchController). Left to the app path.
        if (BridgeConfig.ACTION_CHANGE_FLASHLIGHT_BRIGHTNESS.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_OPEN_MENU.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_MENU);
        }
        if (BridgeConfig.ACTION_EXPAND_NOTIFICATION_DRAWER.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "statusbar", "expand-notifications");
        }
        if (BridgeConfig.ACTION_EXPAND_QUICK_SETTINGS.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "statusbar", "expand-settings");
        }
        if (BridgeConfig.ACTION_COLLAPSE_STATUS_BAR.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "statusbar", "collapse");
        }
        // Most OEM builds bind the screenshot to the power+volume-down chord rather than to
        // KEYCODE_SYSRQ, so the shell key does nothing on them; Accessibility's
        // GLOBAL_ACTION_TAKE_SCREENSHOT is the supported API. Left to the app path.
        if (BridgeConfig.ACTION_TAKE_SCREENSHOT.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_INPUT_KEY_CODE.equals(action.type)
                || BridgeConfig.ACTION_INPUT_KEY_EVENT.equals(action.type)) {
            Integer keyCode = parseInt(action.params.get("keyCode"));
            if (keyCode == null) {
                return false;
            }
            return ShellKeyInjector.sendKey(keyCode);
        }
        // `input text` is ASCII-only -- it drops or mangles every non-ASCII character, so a
        // Turkish, Russian or Arabic string arrives corrupted -- and it types into the field
        // instead of replacing its contents. The app's AccessibilityNodeInfo ACTION_SET_TEXT does
        // neither. Left to the app path.
        if (BridgeConfig.ACTION_INPUT_TEXT.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_TAP_SCREEN.equals(action.type)) {
            Integer x = parseInt(action.params.get("x"));
            Integer y = parseInt(action.params.get("y"));
            if (x == null || y == null) {
                return false;
            }
            int count = BridgeConfig.tapCount(action.params);
            long interval = BridgeConfig.tapIntervalMs(action.params);
            for (int i = 0; i < count; i++) {
                if (i > 0) {
                    try {
                        Thread.sleep(interval);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                if (!ShellKeyInjector.runShell("input", "tap", String.valueOf(x), String.valueOf(y))) {
                    return false;
                }
            }
            return true;
        }
        if (BridgeConfig.ACTION_SWIPE_SCREEN.equals(action.type)) {
            Integer x1 = parseInt(action.params.get("x1"));
            Integer y1 = parseInt(action.params.get("y1"));
            Integer x2 = parseInt(action.params.get("x2"));
            Integer y2 = parseInt(action.params.get("y2"));
            if (x1 == null || y1 == null || x2 == null || y2 == null) {
                return false;
            }
            // Mirrors the app's swipeScreen clamp exactly (see BridgeConfig.swipeDurationMs) so the
            // same script behaves identically on both sides.
            long clampedDuration = BridgeConfig.swipeDurationMs(action.params);
            return ShellKeyInjector.runShell("input", "swipe", String.valueOf(x1), String.valueOf(y1),
                    String.valueOf(x2), String.valueOf(y2), String.valueOf(clampedDuration));
        }
        // Android's `input` tool has no multi-touch primitive; only Accessibility's concurrent
        // GestureDescription strokes can do a real pinch. Only reachable through the app/
        // Accessibility path.
        if (BridgeConfig.ACTION_PINCH_SCREEN.equals(action.type)) {
            return false;
        }
        // No shell primitive toggles split-screen from the shell UID; only reachable through
        // Accessibility's GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN in the app path.
        if (BridgeConfig.ACTION_TOGGLE_SPLIT_SCREEN.equals(action.type)) {
            return false;
        }
        // Both need a live AccessibilityNodeInfo to read/set text selection on the focused field;
        // only reachable through the app/Accessibility path.
        if (BridgeConfig.ACTION_MOVE_CURSOR_TO_END.equals(action.type)
                || BridgeConfig.ACTION_SELECT_WORD_AT_CURSOR.equals(action.type)) {
            return false;
        }
        // There is no distinct mute/unmute keycode and no stream-set primitive wired through
        // ShellKeyInjector. Only reachable through AudioManager in the app path.
        if (BridgeConfig.ACTION_VOLUME_MUTE.equals(action.type)
                || BridgeConfig.ACTION_VOLUME_UNMUTE.equals(action.type)
                || BridgeConfig.ACTION_SHOW_VOLUME_DIALOG.equals(action.type)
                || BridgeConfig.ACTION_CHANGE_VOLUME_STREAM.equals(action.type)) {
            return false;
        }
        // Silent without the DND icon: the app process only has the public setRingerMode, whose
        // external path always creates a manual Zen rule. See RingerController.
        if (BridgeConfig.ACTION_CYCLE_RINGER_MODE.equals(action.type)) {
            return ringer.cycle(action.params);
        }
        if (BridgeConfig.ACTION_CHANGE_RINGER_MODE.equals(action.type)) {
            return ringer.set(RingerController.modeFor(action.params.get("mode")));
        }
        if (BridgeConfig.ACTION_ENABLE_BLUETOOTH.equals(action.type)) {
            return BluetoothSwitch.set(true);
        }
        if (BridgeConfig.ACTION_DISABLE_BLUETOOTH.equals(action.type)) {
            return BluetoothSwitch.set(false);
        }
        if (BridgeConfig.ACTION_TOGGLE_BLUETOOTH.equals(action.type)) {
            return BluetoothSwitch.toggle();
        }
        if (BridgeConfig.ACTION_ENABLE_WIFI.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "wifi", "enable");
        }
        if (BridgeConfig.ACTION_DISABLE_WIFI.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "wifi", "disable");
        }
        if (BridgeConfig.ACTION_TOGGLE_WIFI.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "wifi", ConstraintEvaluator.isWifiOn() ? "disable" : "enable");
        }
        if (BridgeConfig.ACTION_TOGGLE_MOBILE_DATA.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "data", ConstraintEvaluator.isMobileDataOn() ? "disable" : "enable");
        }
        if (BridgeConfig.ACTION_ENABLE_MOBILE_DATA.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "data", "enable");
        }
        if (BridgeConfig.ACTION_DISABLE_MOBILE_DATA.equals(action.type)) {
            return ShellKeyInjector.runShell("svc", "data", "disable");
        }
        if (BridgeConfig.ACTION_TOGGLE_AIRPLANE_MODE.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "connectivity", "airplane-mode",
                    ConstraintEvaluator.isAirplaneModeOn() ? "disable" : "enable");
        }
        if (BridgeConfig.ACTION_ENABLE_AIRPLANE_MODE.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "connectivity", "airplane-mode", "enable");
        }
        if (BridgeConfig.ACTION_DISABLE_AIRPLANE_MODE.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "connectivity", "airplane-mode", "disable");
        }
        if (BridgeConfig.ACTION_TOGGLE_LOCATION.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "location", "set-location-enabled",
                    ConstraintEvaluator.isLocationOn() ? "false" : "true");
        }
        if (BridgeConfig.ACTION_ENABLE_LOCATION.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "location", "set-location-enabled", "true");
        }
        if (BridgeConfig.ACTION_DISABLE_LOCATION.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "location", "set-location-enabled", "false");
        }
        // KEYCODE_SLEEP only turns the screen off -- the same thing ACTION_SCREEN_OFF does --
        // and leaves locking to the lock-screen timeout. Accessibility's GLOBAL_ACTION_LOCK_SCREEN
        // locks immediately, which is what the action promises. Left to the app path.
        if (BridgeConfig.ACTION_LOCK_DEVICE.equals(action.type)) {
            return false;
        }
        // Bridge-only: strong auth, then lockNow + screen off (see SecureLock).
        if (BridgeConfig.ACTION_SECURE_LOCK_DEVICE.equals(action.type)) {
            return SecureLock.lock();
        }
        // No shell primitive reliably simulates a long power-button press across Android versions;
        // only reachable through Accessibility's GLOBAL_ACTION_POWER_DIALOG in the app path.
        if (BridgeConfig.ACTION_POWER_DIALOG.equals(action.type)) {
            return false;
        }
        // Through NotificationManager: it owns zen_mode and reverts a direct `settings put`
        // (verified on ColorOS 2026-10-23: the write "succeeded" and DND stayed off).
        if (BridgeConfig.ACTION_ENABLE_DND.equals(action.type)) {
            return setDnd(dndArgument(action.params.get("filter")));
        }
        if (BridgeConfig.ACTION_DISABLE_DND.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "notification", "set_dnd", "off");
        }
        if (BridgeConfig.ACTION_TOGGLE_DND.equals(action.type)) {
            return setDnd(ConstraintEvaluator.isDndOn() ? "off" : dndArgument(action.params.get("filter")));
        }
        // `cmd power set-mode` also switches ColorOS's own power-saving mode (PLG110, 2026-11-16).
        if (BridgeConfig.ACTION_ENABLE_BATTERY_SAVER.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "power", "set-mode", "1");
        }
        if (BridgeConfig.ACTION_DISABLE_BATTERY_SAVER.equals(action.type)) {
            return ShellKeyInjector.runShell("cmd", "power", "set-mode", "0");
        }
        if (BridgeConfig.ACTION_TOGGLE_BATTERY_SAVER.equals(action.type)) {
            boolean on = "1".equals(ShellKeyInjector.runShellForOutput("settings", "get", "global", "low_power").trim());
            return ShellKeyInjector.runShell("cmd", "power", "set-mode", on ? "0" : "1");
        }
        if (BridgeConfig.ACTION_ALWAYS_ON_DISPLAY.equals(action.type)) {
            return PresetSettings.apply(PresetSettings.ALWAYS_ON_DISPLAY, action.params.get("state"), SHELL_SETTINGS);
        }
        if (BridgeConfig.ACTION_LEARNED_SETTING.equals(action.type)) {
            return LearnedSetting.apply(action.params.get(LearnedSetting.PARAM_WRITES), action.params.get(LearnedSetting.PARAM_STATE), LEARNED_SETTINGS);
        }
        if (BridgeConfig.ACTION_SET_PAYMENT_APP.equals(action.type)) {
            return PaymentApp.apply(action.params.get("packageName"),
                    "switch".equals(action.params.get("mode")) ? action.params.get("otherPackage") : null);
        }
        if (BridgeConfig.ACTION_GRAYSCALE.equals(action.type)) {
            return PresetSettings.apply(PresetSettings.GRAYSCALE, action.params.get("state"), SHELL_SETTINGS);
        }
        if (BridgeConfig.ACTION_CHARGE_LIMIT.equals(action.type)) {
            return PresetSettings.applyChargeLimit(action.params.get("state"), action.params.get("level"), SHELL_SETTINGS);
        }
        // Bedtime = DND + grayscale + the brand's warm colour where known. Toggle follows grayscale.
        if (BridgeConfig.ACTION_BEDTIME.equals(action.type)) {
            String state = action.params.get("state");
            boolean on = "on".equals(state) || (!"off".equals(state)
                    && !Boolean.TRUE.equals(PresetSettings.isOn(PresetSettings.GRAYSCALE, SHELL_SETTINGS)));
            String target = on ? "on" : "off";
            boolean ok = setDnd(on ? "priority" : "off");
            ok &= PresetSettings.apply(PresetSettings.GRAYSCALE, target, SHELL_SETTINGS);
            if (PresetSettings.pick(PresetSettings.WARM_COLOR, SHELL_SETTINGS) != null) {
                ok &= PresetSettings.apply(PresetSettings.WARM_COLOR, target, SHELL_SETTINGS);
            }
            return ok;
        }
        // `cmd uimode night yes|no` switched the system theme on ColorOS 17 (PLG110, 2026-11-18).
        if (BridgeConfig.ACTION_DARK_MODE.equals(action.type)) {
            String state = action.params.get("state");
            String current = "on".equals(state) || "off".equals(state) ? "" : ShellKeyInjector.runShellForOutput("cmd", "uimode", "night");
            return ShellKeyInjector.runShell("cmd", "uimode", "night", PresetSettings.darkModeArgument(state, current));
        }
        if (BridgeConfig.ACTION_NIGHT_LIGHT.equals(action.type)) {
            return PresetSettings.apply(PresetSettings.NIGHT_LIGHT, action.params.get("state"), SHELL_SETTINGS);
        }
        if (BridgeConfig.ACTION_EXTRA_DIM.equals(action.type)) {
            return PresetSettings.apply(PresetSettings.EXTRA_DIM, action.params.get("state"), SHELL_SETTINGS);
        }
        if (BridgeConfig.ACTION_SCREEN_TIMEOUT.equals(action.type)) {
            String ms = PresetSettings.screenTimeout(action.params.get("timeout"));
            return ms != null && SHELL_SETTINGS.put("system", "screen_off_timeout", ms);
        }
        // The open shade holds window focus as "NotificationShade" (PLG110, 2026-11-18): close it,
        // else open it. Quick settings closes the same shade.
        if (BridgeConfig.ACTION_TOGGLE_NOTIFICATION_DRAWER.equals(action.type)
                || BridgeConfig.ACTION_TOGGLE_QUICK_SETTINGS.equals(action.type)) {
            boolean open = shadeOpen(ShellKeyInjector.runShellForOutput("dumpsys", "window", "displays"));
            String expand = BridgeConfig.ACTION_TOGGLE_QUICK_SETTINGS.equals(action.type) ? "expand-settings" : "expand-notifications";
            return ShellKeyInjector.runShell("cmd", "statusbar", open ? "collapse" : expand);
        }
        // Needs the app's bound notification listener. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_DISMISS_ALL_NOTIFICATIONS.equals(action.type)) {
            return false;
        }
        // Media sessions are reached through the app's notification listener. See
        // ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_MEDIA_SHUFFLE.equals(action.type)
                || BridgeConfig.ACTION_MEDIA_REPEAT.equals(action.type)) {
            return false;
        }
        // `dumpsys nfc` prints mState=on|off (PLG110, 2026-11-18).
        if (BridgeConfig.ACTION_TOGGLE_NFC.equals(action.type)) {
            return setNfc(!ShellKeyInjector.runShellForOutput("dumpsys", "nfc").contains("mState=on"));
        }
        if (BridgeConfig.ACTION_ENABLE_NFC.equals(action.type)) {
            return setNfc(true);
        }
        if (BridgeConfig.ACTION_DISABLE_NFC.equals(action.type)) {
            return setNfc(false);
        }
        // KEYCODE_CUT/COPY/PASTE only reach a view that handles those key codes itself, which
        // WebViews and many custom editors don't; the app's AccessibilityNodeInfo ACTION_CUT/
        // COPY/PASTE act on the focused node directly. Left to the app path.
        if (BridgeConfig.ACTION_TEXT_CUT.equals(action.type)
                || BridgeConfig.ACTION_TEXT_COPY.equals(action.type)
                || BridgeConfig.ACTION_TEXT_PASTE.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_SWITCH_KEYBOARD.equals(action.type)) {
            return switchToNextInputMethod();
        }
        // showInputMethodPicker() shows UI anchored to the caller's own window; the shell UID has
        // none to anchor it to. Only reachable through InputMethodManager in the app path.
        if (BridgeConfig.ACTION_SHOW_KEYBOARD_PICKER.equals(action.type)) {
            return false;
        }
        if (BridgeConfig.ACTION_LAUNCH_APP.equals(action.type)) {
            return AppLauncher.launch(action.params.get("packageName"), new AppLauncher.Commands() {
                public String output(String... command) { return ShellKeyInjector.runShellForOutput(command); }
                public boolean start(String... command) { return ShellKeyInjector.runShellUnlogged(command); }
            });
        }
        if (BridgeConfig.ACTION_OPEN_URL.equals(action.type)) {
            String url = action.params.get("url");
            if (url == null || url.isEmpty()) {
                return false;
            }
            return ShellKeyInjector.runShellUnlogged("am", "start", "-a", "android.intent.action.VIEW", "-d", url);
        }
        // Open the active assistant without depending on a live app subscriber. The launcher
        // rejects KeySnap's own voice service; the app then discovers an alternative instead.
        if (BridgeConfig.ACTION_LAUNCH_VOICE_ASSISTANT.equals(action.type)
                || BridgeConfig.ACTION_LAUNCH_DEVICE_ASSISTANT.equals(action.type)) {
            return AssistantLauncher.show();
        }
        if (BridgeConfig.ACTION_CIRCLE_TO_SEARCH.equals(action.type)) {
            return AssistantLauncher.showCircleToSearch();
        }
        if (BridgeConfig.ACTION_OPEN_CAMERA.equals(action.type)) {
            return ShellKeyInjector.runShell("am", "start", "-a", "android.media.action.STILL_IMAGE_CAMERA");
        }
        if (BridgeConfig.ACTION_OPEN_SETTINGS.equals(action.type)) {
            return ShellKeyInjector.runShell("am", "start", "-a", "android.settings.SETTINGS");
        }
        // The clock app's AlarmClock API without its screen (checked on ColorOS 17, PLG110). Only
        // validated numbers reach the command, so the logging runShell is fine.
        if (BridgeConfig.ACTION_SET_TIMER.equals(action.type)) {
            Integer seconds = AlarmIntents.timerSeconds(action.params);
            return seconds != null && ShellKeyInjector.runShell("am", "start", "-a", "android.intent.action.SET_TIMER",
                    "--ei", "android.intent.extra.alarm.LENGTH", String.valueOf(seconds),
                    "--ez", "android.intent.extra.alarm.SKIP_UI", "true");
        }
        if (BridgeConfig.ACTION_SET_ALARM.equals(action.type)) {
            int[] time = AlarmIntents.alarmTime(action.params);
            return time != null && ShellKeyInjector.runShell("am", "start", "-a", "android.intent.action.SET_ALARM",
                    "--ei", "android.intent.extra.alarm.HOUR", String.valueOf(time[0]),
                    "--ei", "android.intent.extra.alarm.MINUTES", String.valueOf(time[1]),
                    "--ez", "android.intent.extra.alarm.SKIP_UI", "true");
        }
        // The clipboard is the app's to set, and keep_screen_awake remembers the user's timeout in
        // the app's prefs. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_COPY_TO_CLIPBOARD.equals(action.type)
                || BridgeConfig.ACTION_KEEP_SCREEN_AWAKE.equals(action.type)) {
            return false;
        }
        // The AOSP hotspot page (Personal hotspot on ColorOS); else the network settings.
        if (BridgeConfig.ACTION_OPEN_HOTSPOT_SETTINGS.equals(action.type)) {
            return ShellKeyInjector.runShell("am", "start", "-a", "com.android.settings.WIFI_TETHER_SETTINGS")
                    || ShellKeyInjector.runShell("am", "start", "-a", "android.settings.WIRELESS_SETTINGS");
        }
        // Bridge-only: the side key's own code while its setting points at Mind Space (see SideKey).
        if (BridgeConfig.ACTION_MIND_SPACE_CAPTURE.equals(action.type)) {
            return SideKey.mindSpace(1);
        }
        if (BridgeConfig.ACTION_OPEN_MIND_SPACE.equals(action.type)) {
            return SideKey.mindSpace(2);
        }
        // The side key's press-and-hold jobs (see SideKey).
        if (BridgeConfig.ACTION_TRANSLATE_SCREEN.equals(action.type)) {
            return SideKey.hold(SideKey.TRANSLATE);
        }
        // "off" is the release of an "Only while held" run (UndoKinds); the action itself starts or stops.
        if (BridgeConfig.ACTION_RECORD_AUDIO.equals(action.type)) {
            return "off".equals(action.params.get("state")) ? SideKey.stopRecording() : SideKey.record();
        }
        if (BridgeConfig.ACTION_MIND_SPACE_VOICE_MEMO.equals(action.type)) {
            return SideKey.voiceMemo(!"off".equals(action.params.get("state")) && !SideKey.voiceMemoOn(), new File(baseDir));
        }
        if (BridgeConfig.ACTION_OPEN_OSEE.equals(action.type)) {
            return ShellKeyInjector.runShell("am", "start", "-a", "coloros.ocrscanner.intent.action.OSEE", "-p", "com.coloros.ocrscanner");
        }
        // The screen a long press of power opens on OPPO/OnePlus/realme China builds (app: OemActions).
        if (BridgeConfig.ACTION_BUILT_IN_ASSISTANT.equals(action.type)) {
            return ShellKeyInjector.runShell("am", "start", "-a", "heytap.speechassist.action.LOCK_SCREEN_UI",
                    "-n", "com.heytap.speechassist/.business.lockscreen.FloatSpeechActivity");
        }
        // Bridge-only: the tethering service's binder as the shell (see Hotspot).
        if (BridgeConfig.ACTION_TOGGLE_HOTSPOT.equals(action.type)) {
            return Hotspot.apply(action.params.get("state"));
        }
        // Bridge-only: the subscription service's binder as the shell (see CallingSim).
        if (BridgeConfig.ACTION_SET_CALLING_SIM.equals(action.type)) {
            return CallingSim.apply(action.params.get("sim"));
        }
        // Bridge-only: the subscription service's binder as the shell (see SimSwitch).
        if (BridgeConfig.ACTION_TOGGLE_SIM.equals(action.type)) {
            return SimSwitch.apply(action.params.get("sim"), action.params.get("state"));
        }
        // Fetched from the launcher apps service here, started by the app (see AppShortcuts).
        if (BridgeConfig.ACTION_LAUNCH_APP_SHORTCUT.equals(action.type)) {
            BridgeConfig current = config;
            return current != null && AppShortcuts.launch(action.params.get("packageName"), action.params.get("shortcutId"), current.packageName);
        }
        if (BridgeConfig.ACTION_FORCE_STOP_APP.equals(action.type)) {
            String packageName = action.params.get("packageName");
            if (packageName == null || packageName.isEmpty()) {
                return false;
            }
            return ShellKeyInjector.runShell("am", "force-stop", packageName);
        }
        // force-stop keeps the app's cards in Recents (PLG110, 2026-11-18); `am stack remove`
        // takes each one out.
        if (BridgeConfig.ACTION_CLOSE_AND_CLEAR_APP.equals(action.type)) {
            String packageName = action.params.get("packageName");
            if (packageName == null || packageName.isEmpty() || !ShellKeyInjector.runShell("am", "force-stop", packageName)) {
                return false;
            }
            for (String taskId : recentTaskIds(ShellKeyInjector.runShellForOutput("dumpsys", "activity", "recents"), packageName)) {
                ShellKeyInjector.runShell("am", "stack", "remove", taskId);
            }
            return true;
        }
        if (BridgeConfig.ACTION_MODIFY_SETTING.equals(action.type)) {
            return modifySetting(action);
        }
        if (BridgeConfig.ACTION_SEND_INTENT.equals(action.type)) {
            return sendIntent(action);
        }
        if (BridgeConfig.ACTION_HTTP_REQUEST.equals(action.type)) {
            return httpRequest(action);
        }
        if (BridgeConfig.ACTION_SHELL_COMMAND.equals(action.type)) {
            String command = action.params.get("command");
            if (command == null || command.isEmpty()) {
                return false;
            }
            return ShellKeyInjector.shellCommand(action.params, false).ok;
        }
        // Telecom answers a ringing call on KEYCODE_CALL and ends or rejects one on KEYCODE_ENDCALL
        // (PLG110, 2026-11-19). With no call, ENDCALL puts the phone to sleep, so a key is sent only
        // while telephony reports a call; with none there is nothing to do.
        if (BridgeConfig.ACTION_ANSWER_CALL.equals(action.type) || BridgeConfig.ACTION_END_CALL.equals(action.type)) {
            int state = callState(ShellKeyInjector.runShellForOutput("dumpsys", "telephony.registry"));
            if (state < 0) return false;
            boolean answer = BridgeConfig.ACTION_ANSWER_CALL.equals(action.type);
            if (answer ? state != 1 : state == 0) return true;
            return ShellKeyInjector.sendKey(answer ? ShellKeyInjector.KEYCODE_CALL : ShellKeyInjector.KEYCODE_ENDCALL);
        }
        if (BridgeConfig.ACTION_SCREEN_ON.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_WAKEUP);
        }
        if (BridgeConfig.ACTION_SCREEN_OFF.equals(action.type)) {
            return ShellKeyInjector.sendKey(ShellKeyInjector.KEYCODE_SLEEP);
        }
        if (BridgeConfig.ACTION_TOGGLE_SCREEN.equals(action.type)) {
            return ShellKeyInjector.sendKey(ConstraintEvaluator.isScreenOn()
                    ? ShellKeyInjector.KEYCODE_SLEEP : ShellKeyInjector.KEYCODE_WAKEUP);
        }
        if (BridgeConfig.ACTION_TOGGLE_AUTO_ROTATE.equals(action.type)) {
            return ShellKeyInjector.runShell("settings", "put", "system", "accelerometer_rotation",
                    isAutoRotateOn() ? "0" : "1");
        }
        if (BridgeConfig.ACTION_PORTRAIT_MODE.equals(action.type)) {
            return lockToRotation(0);
        }
        if (BridgeConfig.ACTION_LANDSCAPE_MODE.equals(action.type)) {
            return lockToRotation(1);
        }
        if (BridgeConfig.ACTION_CYCLE_ROTATIONS.equals(action.type)) {
            return lockToRotation((currentUserRotation() + 1) % 4);
        }
        if (BridgeConfig.ACTION_CHANGE_BRIGHTNESS.equals(action.type)) {
            Integer value = parseInt(action.params.get("value"));
            if (value == null) {
                return false;
            }
            return setBrightness(brightnessScale.fromLegacy(value));
        }
        if (BridgeConfig.ACTION_TOGGLE_AUTO_BRIGHTNESS.equals(action.type)) {
            return ShellKeyInjector.runShell("settings", "put", "system", "screen_brightness_mode",
                    isAutoBrightnessOn() ? "0" : "1");
        }
        if (BridgeConfig.ACTION_INCREASE_BRIGHTNESS.equals(action.type)) {
            return adjustBrightness(1);
        }
        if (BridgeConfig.ACTION_DECREASE_BRIGHTNESS.equals(action.type)) {
            return adjustBrightness(-1);
        }
        if (BridgeConfig.ACTION_VIBRATE.equals(action.type)) {
            Integer duration = parseInt(action.params.get("duration"));
            if (duration == null || duration <= 0) {
                return false;
            }
            return vibrate(Math.min(duration, MAX_DELAY_MS));
        }
        // Speaking/playing audio needs a bound engine (TTS engine app, or the audio framework for
        // arbitrary content URIs); this process has no package identity to bind as and no window,
        // the same limitation documented for AudioManager in ShellKeyInjector. Only reachable
        // through the app's TextToSpeech/MediaPlayer in the Accessibility/Activity path.
        if (BridgeConfig.ACTION_TEXT_TO_SPEECH.equals(action.type)
                || BridgeConfig.ACTION_STOP_TEXT_TO_SPEECH.equals(action.type)
                || BridgeConfig.ACTION_PLAY_SOUND.equals(action.type)) {
            return false;
        }
        // Posted from the app so it carries KeySnap's name, the "Shortcut notifications" channel
        // the user can mute, and the tap target; shell's `cmd notification post` would show it as
        // coming from Shell with none of those. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_SHOW_NOTIFICATION.equals(action.type)) {
            return false;
        }
        // The picked image is a content:// URI whose read grant belongs to the app's UID; this
        // shell-UID process cannot open it. Only reachable through WallpaperManager in the app path.
        if (BridgeConfig.ACTION_SET_WALLPAPER.equals(action.type)) {
            return false;
        }
        // The app owns shortcut_scripts_v1 and rewrites bridge.json from it; this process
        // only reads that file and has no path to write a pause/resume back into the app's state.
        // Only reachable through ScriptRepository in the app/Accessibility path.
        if (BridgeConfig.ACTION_TOGGLE_MAPPING.equals(action.type)
                || BridgeConfig.ACTION_PAUSE_MAPPING.equals(action.type)
                || BridgeConfig.ACTION_RESUME_MAPPING.equals(action.type)) {
            return false;
        }
        // Replying needs a bound NotificationListenerService and the chat app's PendingIntent;
        // this process has neither. Left to the app path. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        if (BridgeConfig.ACTION_REPLY_TO_NOTIFICATION.equals(action.type)) {
            return false;
        }
        // Choosing how to open the chat needs the app's PackageManager (the default SMS app, which
        // apps take an smsto: link) and the SIM country for the number; the activity is started
        // from the app process. Left to the app path. See ScriptActionCatalog.UNSUPPORTED_BY_BRIDGE.
        // Its "Send automatically" reaches this process only as CMD_PRESS_SEND from the app.
        if (BridgeConfig.ACTION_SEND_MESSAGE.equals(action.type)) {
            return false;
        }
        BridgeLog.w("Unknown action type: " + action.type);
        return false;
    }

    /**
     * Task ids of [packageName]'s cards in `dumpsys activity recents`, from lines like
     * "Recent #1: Task{73097cd #4830 type=standard A=10301:com.coloros.calculator}".
     */
    static java.util.List<String> recentTaskIds(String dump, String packageName) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        java.util.regex.Pattern line = java.util.regex.Pattern.compile("Recent #\\d+: Task\\{\\S+ #(\\d+) .*?(?:A=\\d+:|I=)([\\w.]+)[}/]");
        for (String row : String.valueOf(dump).split("\n")) {
            java.util.regex.Matcher m = line.matcher(row);
            if (m.find() && m.group(2).equals(packageName)) ids.add(m.group(1));
        }
        return ids;
    }

    /** The busiest SIM slot's mCallState: 0 idle, 1 ringing, 2 in a call; -1 when the dump shows none. */
    static int callState(String dumpsysTelephonyRegistry) {
        int state = -1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("mCallState=(\\d)").matcher(dumpsysTelephonyRegistry);
        while (m.find()) state = Math.max(state, Integer.parseInt(m.group(1)));
        return state;
    }

    /** True when `dumpsys window displays` shows the notification shade holding focus. */
    static boolean shadeOpen(String dump) {
        for (String line : String.valueOf(dump).split("\n")) {
            if (line.contains("mCurrentFocus=") && line.contains(" NotificationShade}")) return true;
        }
        return false;
    }

    /** Preset values only (never a user-authored key or value), so the logging runShell is fine. */
    private static final PresetSettings.Store SHELL_SETTINGS = new PresetSettings.Store() {
        public String get(String namespace, String key) {
            return ShellKeyInjector.runShellForOutput("settings", "get", namespace, key).trim();
        }

        public boolean put(String namespace, String key, String value) {
            return ShellKeyInjector.runShell("settings", "put", namespace, key, value);
        }
    };

    /** Keys and values the user's phone showed us while teaching: kept out of bridge.log. */
    private static final PresetSettings.Store LEARNED_SETTINGS = new PresetSettings.Store() {
        public String get(String namespace, String key) {
            return ShellKeyInjector.runShellForOutputUnlogged("settings", "get", namespace, key).trim();
        }

        public boolean put(String namespace, String key, String value) {
            return ShellKeyInjector.runShellUnlogged("settings", "put", namespace, key, value);
        }
    };

    // ---- "Only while held": reading and putting back what a held run changed ----

    /** In this bridge's own directory: what held runs changed, put back by the next start if this one stops mid-hold. */
    private static final String HELD_RESTORE = "held_restore";

    /**
     * [kind]'s current value as the shell UID reads it, in {@link UndoKinds}' encoding (the app reads
     * the same kinds through Android APIs). Null when it cannot be read here, so it is never put back:
     * the volume kinds belong to change_volume_stream, which the app runs and undoes.
     */
    private String undoState(String kind) {
        try {
            if (kind.startsWith(UndoKinds.LEARNED)) {
                List<LearnedSetting.Write> writes = LearnedSetting.parse(kind.substring(UndoKinds.LEARNED.length()));
                Integer option = writes == null ? null : LearnedSetting.current(writes, LEARNED_SETTINGS);
                return option == null || option < 0 ? null : option.toString();
            }
            switch (UndoKinds.Kind.valueOf(kind)) {
                case FLASHLIGHT:
                    return text(torch.knownState());
                case DND:
                    return UndoKinds.dndFromZenMode(SHELL_SETTINGS.get("global", "zen_mode"));
                case RINGER: {
                    String mode = SHELL_SETTINGS.get("global", "mode_ringer");
                    return mode.matches("[012]") ? mode : null;
                }
                case BRIGHTNESS: {
                    String raw = SHELL_SETTINGS.get("system", "screen_brightness");
                    String mode = SHELL_SETTINGS.get("system", "screen_brightness_mode");
                    return raw.matches("\\d+") && mode.matches("\\d+") ? raw + "," + mode : null;
                }
                case WIFI:
                    return onOff(SHELL_SETTINGS.get("global", "wifi_on"));
                case BLUETOOTH:
                    return onOff(SHELL_SETTINGS.get("global", "bluetooth_on"));
                case BATTERY_SAVER:
                    return onOff(SHELL_SETTINGS.get("global", "low_power"));
                case ALWAYS_ON_DISPLAY:
                    return text(PresetSettings.isOn(PresetSettings.ALWAYS_ON_DISPLAY, SHELL_SETTINGS));
                case GRAYSCALE:
                    return text(PresetSettings.isOn(PresetSettings.GRAYSCALE, SHELL_SETTINGS));
                case CHARGE_LIMIT: {
                    Boolean on = PresetSettings.isOn(PresetSettings.CHARGE_LIMIT, SHELL_SETTINGS);
                    if (on == null) return null;
                    return on ? "on:" + SHELL_SETTINGS.get("system", PresetSettings.CHARGE_LEVEL_KEY) : "off";
                }
                case RECORDER:
                    return String.valueOf(SideKey.recordingOrStarting());
                case VOICE_MEMO:
                    return String.valueOf(SideKey.voiceMemoOn());
                default:
                    return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static String text(Boolean on) {
        return on == null ? null : on.toString();
    }

    /** A 0/1 setting as "true"/"false" (1 = on, as ConstraintEvaluator reads it); null when it is not a number. */
    private static String onOff(String value) {
        return value.matches("\\d+") ? String.valueOf("1".equals(value)) : null;
    }

    /** Puts each kind back to its value, then runs [letGo]; app-only actions among them fail here and are the app's. */
    private void putBackHeld(Map<String, String> before, List<BridgeConfig.Action> letGo) {
        List<BridgeConfig.Action> actions = new ArrayList<>();
        for (Map.Entry<String, String> entry : before.entrySet()) {
            try {
                for (UndoKinds.Step step : UndoKinds.restore(entry.getKey(), entry.getValue(), brightnessScale)) {
                    actions.add(new BridgeConfig.Action(step.type, step.params));
                }
            } catch (RuntimeException unreadable) {
                // A malformed value is never written.
            }
        }
        actions.addAll(letGo);
        if (actions.isEmpty()) return;
        // Counts only: a learned kind carries setting keys, and values stay out of bridge.log.
        BridgeLog.i("Held key let go: undo=" + before.size() + " letGo=" + letGo.size());
        BridgeConfig current = config;
        runActions(actions, current != null && current.foregroundReadable, null, (index, action, success) -> { });
    }

    private static void saveHeldNote(String note) {
        File file = new File(baseDir, HELD_RESTORE);
        if (note == null) {
            file.delete();
            return;
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(note.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            BridgeLog.w("Held shortcut: could not note what to put back (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** At start, on the action queue before any press: what a bridge stopped mid-hold left noted. */
    private void putBackHeldLeftovers() {
        File file = new File(baseDir, HELD_RESTORE);
        if (!file.exists()) return;
        String note;
        try {
            note = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            file.delete();
            return;
        }
        BridgeLog.i("Held shortcut: put back " + heldPresses.putBackLeftovers(note) + " setting(s) a stopped bridge left");
    }

    /** `cmd notification set_dnd` word for a DND action's "filter" param; mirrors the app's dndFilterFor. */
    static String dndArgument(String filter) {
        return "alarms".equals(filter) || "none".equals(filter) ? filter : "priority";
    }

    /**
     * `svc nfc disable` is killed outright on ColorOS 17 (exit 137, PLG110 2026-11-18) while
     * `cmd nfc disable-nfc` works; `cmd nfc` is newer than minSdk, so svc stays the fallback.
     * "persist" keeps it off across a reboot, as the user's own switch does.
     */
    private static boolean setNfc(boolean on) {
        return on
                ? ShellKeyInjector.runShell("cmd", "nfc", "enable-nfc") || ShellKeyInjector.runShell("svc", "nfc", "enable")
                : ShellKeyInjector.runShell("cmd", "nfc", "disable-nfc", "persist") || ShellKeyInjector.runShell("svc", "nfc", "disable");
    }

    /**
     * Going straight from alarms-only or total silence to another DND type leaves the ringer stuck
     * on Silent, even after DND ends (ColorOS 17, 2026-11-17: alarms → priority → off ended Silent).
     * Passing through off first lets the system restore the ringer.
     */
    private static boolean setDnd(String arg) {
        String zen = ShellKeyInjector.runShellForOutput("settings", "get", "global", "zen_mode").trim();
        if (switchesDndType(zen, arg)) ShellKeyInjector.runShell("cmd", "notification", "set_dnd", "off");
        return ShellKeyInjector.runShell("cmd", "notification", "set_dnd", arg);
    }

    /** True when DND is on ([zen] ≠ 0) and [arg] asks for a different type. zen: 1 priority, 2 none, 3 alarms. */
    static boolean switchesDndType(String zen, String arg) {
        if ("off".equals(arg) || "0".equals(zen) || zen.isEmpty()) return false;
        String target = "alarms".equals(arg) ? "3" : "none".equals(arg) ? "2" : "1";
        return !zen.equals(target);
    }

    /** Locking rotation always disables auto-rotate first, matching the quick-settings tile. */
    private static boolean lockToRotation(int rotation) {
        boolean lockedAutoRotate = ShellKeyInjector.runShell("settings", "put", "system", "accelerometer_rotation", "0");
        boolean setRotation = ShellKeyInjector.runShell("settings", "put", "system", "user_rotation", String.valueOf(rotation));
        return lockedAutoRotate && setRotation;
    }

    private boolean setBrightness(int value) {
        if (!brightnessScale.contains(currentBrightness())) return false;
        boolean manualMode = ShellKeyInjector.runShell("settings", "put", "system", "screen_brightness_mode", "0");
        if (!manualMode) return false;
        boolean setValue = ShellKeyInjector.runShell("settings", "put", "system", "screen_brightness", String.valueOf(value));
        return manualMode && setValue;
    }

    private boolean adjustBrightness(int direction) {
        int current = currentBrightness();
        return brightnessScale.contains(current) && setBrightness(brightnessScale.step(current, direction));
    }

    private static boolean isAutoRotateOn() {
        return "1".equals(ShellKeyInjector.runShellForOutput("settings", "get", "system", "accelerometer_rotation").trim());
    }

    private static boolean isAutoBrightnessOn() {
        return "1".equals(ShellKeyInjector.runShellForOutput("settings", "get", "system", "screen_brightness_mode").trim());
    }

    private static int currentBrightness() {
        Integer value = parseInt(ShellKeyInjector.runShellForOutput("settings", "get", "system", "screen_brightness").trim());
        return value != null ? value : -1;
    }

    private static int currentUserRotation() {
        Integer value = parseInt(ShellKeyInjector.runShellForOutput("settings", "get", "system", "user_rotation").trim());
        return value != null ? value : 0;
    }

    private static Integer parseInt(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean modifySetting(BridgeConfig.Action action) {
        try {
            return ShellKeyInjector.runShellUnlogged(ActionPayloads.settingCommand(action.params));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /** "key=value" pairs separated by ';', each sent as a String extra via `am broadcast --es`. */
    private static boolean sendIntent(BridgeConfig.Action action) {
        try {
            return ShellKeyInjector.runShellUnlogged(ActionPayloads.intentCommand(action.params));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean httpRequest(BridgeConfig.Action action) {
        return HttpAction.execute(action.params).ok;
    }

    /**
     * Cycles to the next enabled input method, mirroring what a hardware "next keyboard" key does.
     * Reads the enabled set and current default from Settings (the same source {@code ime list -s}
     * and {@code default_input_method} always agree with) since this process has no IMM either.
     */
    private boolean switchToNextInputMethod() {
        String current = ShellKeyInjector.runShellForOutput(
                "settings", "get", "secure", "default_input_method").trim();
        List<String> enabled = new ArrayList<>();
        for (String line : ShellKeyInjector.runShellForOutput("ime", "list", "-s").split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                enabled.add(trimmed);
            }
        }
        if (enabled.size() < 2) {
            return false;
        }
        int index = enabled.indexOf(current);
        String next = enabled.get(index < 0 ? 0 : (index + 1) % enabled.size());
        return ShellKeyInjector.runShell("ime", "set", next);
    }

    /** A feedback pause, capped at 5 s so a bad config cannot stall the gesture thread. A Wait uses {@link BridgeConfig#waitMs}. */
    private boolean sleepFor(String durationParam) {
        long duration;
        try {
            duration = durationParam == null ? 0L : Long.parseLong(durationParam.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        return sleepMs(Math.max(0L, Math.min(MAX_DELAY_MS, duration)));
    }

    private static boolean sleepMs(long duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ---- control socket ----

    @Override
    public void onReloadRequested() {
        configLastModified = 0L;
        reloadConfigIfChanged();
    }

    @Override
    public void onShutdownRequested() {
        BridgeLog.i("Shutdown requested over control socket");
        shutDown();
    }

    private void shutDown() {
        new Thread(() -> {
            // Held shortcuts put back what they changed (bounded), before the torch goes off and the note's directory goes.
            try {
                actionExecutor.submit(() -> {
                    heldPresses.endAll(true);
                    // A voice memo started by a plain press is still running: its key goes up too.
                    SideKey.voiceMemo(false, new File(baseDir));
                }).get(2_000L, TimeUnit.MILLISECONDS);
            } catch (Exception busy) {
                // A busy queue must not keep Off from stopping the bridge.
            }
            releaseHardware();
            // Before the socket closes, so the app still hears it, and before the directory holding the note goes.
            SensitiveAppGuard guard = sensitive;
            if (guard != null) {
                guard.restoreAll(2_000L);
            }
            if (server != null) {
                server.stop();
            }
            BridgeLog.i("Bridge exiting");
            // The user asked for Advanced Mode to stop, so leave nothing runnable behind. Only the
            // shell UID can clear its own directory; the app cannot reach it at all.
            deleteBaseDir();
            System.exit(0);
        }, "arda-bridge-shutdown").start();
    }

    /** Torch off and the getevent child gone: what a running bridge holds outside itself, before it exits. */
    private void releaseHardware() {
        try {
            if (torch.isOn()) {
                torch.set(false);
            }
        } catch (Throwable ignored) {
            // Shutting down regardless.
        }
        if (reader != null) {
            reader.stop();
        }
    }

    private static void deleteBaseDir() {
        File base = new File(baseDir);
        File[] contents = base.listFiles();
        if (contents != null) {
            for (File file : contents) {
                file.delete();
            }
        }
        base.delete();
    }
}
