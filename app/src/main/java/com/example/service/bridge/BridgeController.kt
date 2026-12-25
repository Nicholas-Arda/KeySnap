package com.example.service.bridge

import android.content.Context
import android.util.Log
import com.example.bridge.BridgeProtocol
import com.example.data.AUTO_SEND_ADVANCED_OFF
import com.example.data.AUTO_SEND_NO_REPLY
import com.example.data.KeyMappingRepository
import com.example.data.ScriptAction
import com.example.data.ScriptRepository
import com.example.data.SensitiveApp
import com.example.data.activeApps
import com.example.service.HardwareKeyTriggerCoordinator
import com.example.service.AdvancedModeRecovery
import com.example.service.SensitiveAppsGate
import com.example.service.adb.AdvancedAutostart
import com.example.service.adb.LoopbackVouch
import com.example.service.adb.adbdOwnsListener
import com.example.service.adb.adbdTcpPort
import com.example.service.adb.listenerCheckCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Lifecycle of the detached privileged bridge, as the app understands it. */
enum class BridgeState {
    /** No bridge is answering the control port. */
    STOPPED,

    /** Payload written and spawn issued; waiting for the bridge to bind its port. */
    STARTING,

    /** Handshake succeeded: a privileged process is alive and owns key detection. */
    RUNNING,

    /** The last start attempt failed. */
    ERROR,
}

/**
 * Single owner of the System Bridge.
 *
 * Advanced Mode is defined as "a detached, shell-UID bridge answers the control port". The app
 * only installs the payload, asks an authorized ADB shell to spawn it, and then observes it.
 * The bridge does its own key detection and action execution, so it keeps working after the app
 * process is killed — which is the entire point of moving it out of the app.
 */
object BridgeController {

    private const val TAG = "BridgeController"

    /**
     * How the caller runs a one-shot command on an authorized ADB shell. [command] is called only once
     * the endpoint proved it is this phone's shell, and gives null when there is nothing to send.
     */
    fun interface ShellCommandRunner {
        suspend fun run(command: () -> String?, onLine: (String) -> Unit): Boolean
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _state = MutableStateFlow(BridgeState.STOPPED)
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    private val _statusMessage = MutableStateFlow("Advanced Mode is off.")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _bridgeInfo = MutableStateFlow<BridgeStatus?>(null)
    val bridgeInfo: StateFlow<BridgeStatus?> = _bridgeInfo.asStateFlow()

    private val _inputDevices = MutableStateFlow<Map<String, String>>(emptyMap())
    val inputDevices: StateFlow<Map<String, String>> = _inputDevices.asStateFlow()

    /** Most recent kernel key transition seen by the bridge, for the setup wizard diagnostics. */
    private val _lastKernelActivity = MutableStateFlow<String?>(null)
    val lastKernelActivity: StateFlow<String?> = _lastKernelActivity.asStateFlow()

    private var appContext: Context? = null
    private var payload: BridgePayload? = null
    private var streamJob: Job? = null
    private var watchdogJob: Job? = null
    private var feedbackConfigJob: Job? = null

    /**
     * Launch-time probes run concurrently (this object's [initialize] and WirelessAdbManager's), so
     * one must not report "nothing running" while the other is still shutting a stale bridge down.
     */
    private val probeLock = Mutex()
    private val lifecycleLock = Mutex()

    /**
     * Set once a stale bridge from before an app update was shut down, or a pre-63 bridge's config
     * deleted ([BridgePayload]'s init); see [takeStaleReplacement].
     */
    internal val staleReplaced = AtomicBoolean(false)

    private val telemetryListener = object : BridgeClient.Listener {
        override fun onKeyEvent(event: BridgeKeyEvent) {
            _lastKernelActivity.value =
                "${event.source} ${if (event.isDown) "DOWN" else "UP"} code=${event.keyCode}"
            // Routed through the coordinator so cross-source deduplication, key recording and
            // the event history all keep working. Local execution stays suppressed while the
            // bridge is running, so this cannot double-fire an action.
            HardwareKeyTriggerCoordinator.dispatchKeyEvent(
                keyCode = event.keyCode,
                isDown = event.isDown,
                source = event.source,
            )
        }

        override fun onTrigger(trigger: BridgeTrigger) {
            HardwareKeyTriggerCoordinator.onBridgeTrigger(
                keyCode = trigger.keyCode,
                pressType = trigger.pressType,
                scriptId = trigger.scriptId,
                success = trigger.success,
                actionResults = trigger.actionResults,
                capsuleRunId = trigger.capsuleRunId,
                held = trigger.held,
                bridgeSkipped = trigger.skippedIndices,
                bridgeDecisions = trigger.decisions,
            )
        }

        override fun onFeedback(trigger: BridgeTrigger) {
            appContext?.let { context ->
                if (ScriptRepository.getInstance(context).scripts.value.firstOrNull { it.id == trigger.scriptId }?.showCapsule == true) {
                    com.example.capsule.CapsuleHooks.onBridgeFeedback(context, trigger)
                }
            }
        }

        override fun onRelease(keyCode: Int) = HardwareKeyTriggerCoordinator.onBridgeRelease(keyCode)

        override fun onModeChanged(mode: Int) {
            appContext?.let { com.example.mode.ModeHooks.showToast(it, mode) }
        }

        override fun onSensitiveApp(packageName: String, steppedAside: Boolean) {
            val context = appContext ?: return
            val app = SensitiveAppsGate.store(context).value.apps.firstOrNull { it.packageName == packageName }
            if (steppedAside) {
                app?.let { SensitiveAppsGate.onSteppedAside(context, it) }
            } else {
                // Cancels the notice even for an app taken off the list meanwhile.
                SensitiveAppsGate.onRestored(context, app ?: SensitiveApp(packageName, packageName))
            }
        }

        // The bridge is about to exit; the watchdog then reports Advanced Mode off. Nothing respawns it.
        override fun onSensitiveLeaving(packageName: String) {
            val context = appContext ?: return
            AdvancedModeRecovery.onEnded(context)
            SensitiveAppsGate.store(context).value.apps.firstOrNull { it.packageName == packageName }
                ?.let { SensitiveAppsGate.onSteppedAside(context, it, leaving = true) }
        }

        override fun onDevice(path: String, name: String) {
            _inputDevices.value = _inputDevices.value + (path to name)
        }
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        payload = BridgePayload(context)
        feedbackConfigJob?.cancel()
        feedbackConfigJob = scope.launch {
            combine(
                com.example.capsule.CapsuleHooks.enabledFlow(context),
                com.example.data.EntitlementManager.getInstance(context).isPro,
                // Sensitive apps are enforced by the bridge, so the list rides in its config.
                SensitiveAppsGate.store(context).map { it.activeApps }.distinctUntilChanged(),
            ) { enabled, pro, sensitive ->
                Triple(enabled, pro, sensitive)
            }.collect {
                if (_state.value == BridgeState.RUNNING) publishConfig()
            }
        }
        // A bridge from a previous app lifetime may still be running. Adopt it instead of
        // relaunching: a second instance would compete for the same gestures.
        scope.launch { detectExistingBridge() }
        AdvancedModeRecovery.initialize(context)
    }

    private fun client(): BridgeClient? {
        val current = payload ?: return null
        return BridgeClient(port = current.controlPort, token = current.controlToken)
    }

    /**
     * Probes the control port, but replaces a bridge whose protocol version is stale instead of
     * adopting it. An app update can change bridge behavior (e.g. which actions it executes)
     * without touching the socket handshake, but the previous process — spawned by an older
     * app version — keeps running and answering the port until something kills it. Adopting it
     * silently would resurrect old, already-fixed bugs. A bridge from before protocol 63 never
     * authenticates, so it is neither adopted nor told anything: it goes with its config
     * ([BridgePayload] deletes that on first touch) or with the respawn's launcher.
     */
    private suspend fun freshBridgeStatus(): BridgeStatus? = probeLock.withLock {
        val status = client()?.probe() ?: return null
        if (status.protocolVersion == BridgeProtocol.VERSION) return status
        Log.i(
            TAG,
            "Replacing stale bridge (protocol v${status.protocolVersion}, " +
                "app expects v${BridgeProtocol.VERSION})",
        )
        // A proven shell until it goes: it checks adbd's plain-TCP listener first, so the restart that
        // follows an update can go over it without Wi-Fi.
        adbdTcpPort()?.let { vouchLoopback(it) }
        client()?.requestShutdown()
        repeat(6) {
            delay(500)
            if (client()?.probe() == null) {
                staleReplaced.set(true)
                return null
            }
        }
        Log.w(TAG, "Stale bridge did not shut down; leaving it running")
        return status
    }

    /**
     * True once per process after this process shut down a stale bridge or deleted a pre-63
     * bridge's config, so exactly one caller gets
     * to bring the new one up: an update, unlike a reboot, leaves Advanced Mode off without the
     * user having done anything.
     */
    fun takeStaleReplacement(): Boolean = staleReplaced.getAndSet(false)

    /** Shows a restart in progress; only [start]'s probe or [onBridgeUp] may report RUNNING. */
    fun markStarting(message: String) {
        _state.value = BridgeState.STARTING
        _statusMessage.value = message
    }

    /** Ends a restart that never reached a running bridge. */
    fun markStopped(message: String) = setStopped(message)

    /**
     * True once no bridge answers the control port, waiting up to 3 s for one that is exiting. Only an
     * authenticated answer counts: anything can take the port and refuse the handshake.
     */
    private suspend fun portStoppedAnswering(): Boolean {
        repeat(6) {
            if (client()?.probe() == null) return true
            delay(500)
        }
        return false
    }

    /** After adbd restarted (a switch to TCP): lets a dying bridge go before [start] probes, so it is not adopted. */
    suspend fun awaitGone(): Boolean = portStoppedAnswering()

    /** Adopts an already-running bridge without restarting it, unless its payload is stale. */
    suspend fun detectExistingBridge(): Boolean {
        val status = freshBridgeStatus()
        return if (status != null) {
            Log.i(TAG, "Adopted running bridge pid=${status.pid} started=${status.startedAtMillis}")
            onBridgeUp(status, "Advanced Mode is already running (pid ${status.pid}).")
            true
        } else {
            if (_state.value == BridgeState.RUNNING) {
                onStoppedAnswering()
            } else if (_state.value != BridgeState.STARTING) {
                setStopped("Advanced Mode is off.")
            }
            false
        }
    }

    /**
     * For a key-less run in a process an alarm or a place alert may have just started: adopts a
     * running bridge first. Skipped (no socket probe, no thread hop) when Advanced Mode left no
     * config behind, which is every phone that never turned it on.
     */
    suspend fun adoptIfInstalled(context: Context) {
        if (_state.value == BridgeState.RUNNING || !BridgePayload(context).hasConfig()) return
        withContext(Dispatchers.IO) { ensureAdopted(context.applicationContext) }
    }

    /**
     * For a widget or tile tap, an automation or an alarm, which can start this process cold: nothing
     * has adopted a running bridge yet, so without this probe every bridge-only action in the chain
     * would run in the app and fail. A start in flight (STARTING) is waited for, never probed past: it
     * may be letting a dying bridge go. From STOPPED or ERROR a live bridge is adopted; a missed probe
     * (a busy accept loop) is retried while Advanced Mode left a config behind, all within about a
     * second. A failed probe never changes the state, so ERROR keeps its message for the wizard.
     */
    suspend fun ensureAdopted(context: Context): Boolean {
        if (_state.value == BridgeState.RUNNING) return true
        if (payload == null) {
            appContext = context.applicationContext
            payload = BridgePayload(context)
        }
        if (_state.value == BridgeState.STARTING) {
            withTimeoutOrNull(ADOPT_WAIT_MS) { _state.first { it != BridgeState.STARTING } }
            return _state.value == BridgeState.RUNNING
        }
        val attempts = if (payload?.hasConfig() == true) ADOPT_ATTEMPTS else 1
        val deadline = android.os.SystemClock.elapsedRealtime() + ADOPT_WAIT_MS
        for (attempt in 1..attempts) {
            if (attempt > 1) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) break
                delay(ADOPT_RETRY_MS)
            }
            if (_state.value == BridgeState.RUNNING) return true
            val status = freshBridgeStatus()
            if (status != null) {
                Log.i(TAG, "Adopted running bridge pid=${status.pid} on probe $attempt")
                onBridgeUp(status, "Advanced Mode is already running (pid ${status.pid}).")
                return true
            }
        }
        if (attempts > 1) Log.w(TAG, "No bridge answered $attempts probes (state=${_state.value})")
        return false
    }

    private const val ADOPT_ATTEMPTS = 3
    private const val ADOPT_RETRY_MS = 300L
    private const val ADOPT_WAIT_MS = 900L

    /**
     * Installs the payload and spawns the bridge over an authorized shell.
     *
     * Publishes the config before spawning so the bridge has a valid mapping the moment it
     * starts, and never spawns when one is already running.
     */
    suspend fun start(runner: ShellCommandRunner): Boolean = lifecycleLock.withLock {
        val current = payload ?: return false
        if (detectExistingBridge()) {
            return true
        }
        _state.value = BridgeState.STARTING
        _statusMessage.value = "Loading bridge..."

        if (!current.install()) {
            setError("Could not write bridge files (external storage unreachable).")
            return false
        }
        // A bridge of ours that missed the probe gets one more before its port counts as taken.
        if (!current.controlPortFree() && detectExistingBridge()) return true

        _statusMessage.value = "Starting bridge as a detached process..."
        var committed = false
        var sawMarker = false
        // Built only once the endpoint proved it is this phone's shell: a spawn that never gets that far
        // changes nothing, so a running bridge this app could not reach keeps the token and port it is
        // found on, and is found again by the next probe instead of left running unseen.
        val ran = runner.run({
            // The new bridge exits at once when its port is taken: another app, or a bridge of ours this
            // app cannot reach. The port moves; the launcher ends any bridge of this build before the new
            // one starts ([BridgePayload.KILL_OTHER_BRIDGES]), so moving never leaves two running.
            var moves = 0
            while (!current.controlPortFree() && moves++ < 8) current.moveControlPort()
            // A token per spawn: one an earlier spawn sent anywhere opens nothing once this bridge is up.
            current.rotateControlToken()
            publishConfig()
            current.spawnCommand().also { committed = it != null }
        }) { line ->
            if (line.contains(com.example.bridge.BridgeProtocol.SPAWN_MARKER)) {
                sawMarker = true
            }
            Log.d(TAG, "spawn: $line")
        }
        if (!committed) {
            setError(if (ran) "Could not build the bridge startup script." else "ADB shell could not start the bridge.")
            return false
        }
        // Sent to a proven shell, so it may have run even if the stream then failed: the probe decides.
        Log.d(TAG, "Spawn command sent (completed=$ran, marker seen=$sawMarker)")

        // The bridge binds its port a moment after app_process starts; poll rather than guess.
        repeat(20) {
            val status = client()?.probe()
            if (status != null) {
                onBridgeUp(status, "Advanced Mode active (bridge pid ${status.pid}).")
                return true
            }
            delay(500)
        }
        setError(
            if (ran) "Bridge started but the control port didn't respond. Log: ${payload?.baseDir}/bridge.log"
            else "ADB shell could not start the bridge.",
        )
        return false
    }

    /**
     * Asks the bridge, a proven shell (it logs in with this app's token), whether every socket listening
     * on [port] is adbd's, and notes a yes in [LoopbackVouch]: the only way KeySnap may connect to adbd's
     * plain-TCP listener. A no clears every earlier check, a computer's too. False when no bridge answers.
     */
    suspend fun vouchLoopback(port: Int): Boolean {
        val check = JSONObject().put("type", com.example.bridge.BridgeConfig.ACTION_SHELL_COMMAND)
            .put("params", JSONObject().put("command", listenerCheckCommand(port)))
        val output = client()?.requestTestAction(JSONObject().put("actions", JSONArray().put(check)).toString())?.output
            ?: return false
        return adbdOwnsListener(output, port).also {
            if (it) LoopbackVouch.record(port) else LoopbackVouch.clear(android.os.SystemClock.elapsedRealtime() / 1000)
        }
    }

    /**
     * Terminates the bridge and removes its payload. Advanced Mode is off only once the port stops
     * answering; the bridge clears its own shell-owned directory as it exits, and the app clears
     * the files it owns, so "off" means nothing runnable is left on the device. True once no bridge
     * answers (including when none was running); false when one still does.
     */
    suspend fun stop(): Boolean {
        val context = appContext
        if (context != null) AdvancedAutostart.cancelJobs(context)
        com.example.service.adb.WirelessAdbManager.cancelPendingStart()
        return lifecycleLock.withLock { stopBridge(context) }
    }

    private suspend fun stopBridge(context: Context?): Boolean {
        if (context != null && !AdvancedAutostart.prepareStop(context)) {
            _statusMessage.value = "Couldn't remove the restart permission. Reconnect Advanced Mode and try again."
            return false
        }
        val requested = client()?.requestShutdown() ?: false
        // A lost or misread BYE must not read as "off" while the bridge still answers: keep it RUNNING,
        // with its payload, and say so, so the user can try again.
        if (!portStoppedAnswering()) {
            Log.w(TAG, "Bridge still answering after a shutdown request; leaving Advanced Mode on")
            _statusMessage.value = "Advanced Mode is still running. Try turning it off again."
            return false
        }
        synchronized(this) {
            streamJob?.cancel()
            streamJob = null
            watchdogJob?.cancel()
            watchdogJob = null
        }
        HardwareKeyTriggerCoordinator.setAdvancedBridgeActive(false)
        payload?.uninstall()
        setStopped(if (requested) "Advanced Mode stopped." else "No running bridge found.")
        if (context != null && !AdvancedAutostart.finishStop(context)) {
            _statusMessage.value = "Advanced Mode stopped, but Wireless debugging could not be restored."
            return false
        }
        return true
    }

    /**
     * For a state the app decides on its own (a place's side), possibly in a process a location
     * alert just started, where [initialize] never ran. Rewrites only a config that is already on
     * disk: after "Off" there is none, and none may come back. The bridge polls the file, so no
     * reload request is needed.
     */
    @Synchronized
    fun publishConfigIfInstalled(context: Context) {
        if (payload != null) return publishConfig()
        val cold = BridgePayload(context)
        if (!cold.hasConfig()) return
        val scripts = ScriptRepository.getInstance(context)
        cold.writeConfig(scripts.scripts.value, scripts.globallyEnabled.value, KeyMappingRepository.getInstance(context).config.value)
    }

    /** Rewrites the bridge's config from the current repositories and asks it to reload. */
    @Synchronized
    fun publishConfig() {
        val context = appContext ?: return
        val current = payload ?: return
        // After "Off" the payload is gone and must stay gone; only a start (or a running or adopted
        // bridge, whose config is on disk) may write one.
        if (_state.value == BridgeState.STOPPED && !current.hasConfig()) return
        val scriptRepository = ScriptRepository.getInstance(context)
        val keyRepository = KeyMappingRepository.getInstance(context)
        val written = current.writeConfig(
            scripts = scriptRepository.scripts.value,
            globallyEnabled = scriptRepository.globallyEnabled.value,
            config = keyRepository.config.value,
        )
        if (!written) {
            Log.w(TAG, "Bridge config could not be written")
            return
        }
        if (_state.value == BridgeState.RUNNING) {
            scope.launch { client()?.requestReload() }
        }
    }

    /**
     * Runs one chain in the bridge, for the editor's Run button and automations. Null when the
     * bridge is not the one executing right now, which leaves the caller on its own app-process path.
     */
    suspend fun runActions(actions: List<ScriptAction>): BridgeRunResult? {
        if (_state.value != BridgeState.RUNNING) return null
        val payload = JSONObject().put(
            "actions",
            JSONArray().apply {
                actions.forEach { action -> put(action.toBridgeJson(appContext)) }
            },
        )
        return client()?.requestRun(payload.toString())
    }

    /** No script telemetry or persistent output for an editor's single-action test. */
    suspend fun runSingleActionForTest(action: ScriptAction): com.example.bridge.ActionTestResult? {
        if (_state.value != BridgeState.RUNNING) return null
        val payload = JSONObject().put("actions", JSONArray().put(action.toBridgeJson(appContext)))
        return client()?.requestTestAction(payload.toString())
    }

    /** "Teach a setting" step; null while Advanced Mode is off or no answer came. Never log the reply. */
    suspend fun teach(step: String): String? {
        if (_state.value != BridgeState.RUNNING) return null
        return client()?.requestTeach(step)
    }

    /** One app's launcher shortcuts for the editor; null while Advanced Mode is off or unreadable. */
    suspend fun appShortcuts(packageName: String): List<Pair<String, String>>? {
        if (_state.value != BridgeState.RUNNING) return null
        return client()?.requestShortcuts(packageName)
    }

    /** "Your own pattern" is being recorded or tried on [keyCode]: the bridge runs none of its gestures for [ttlMs]. */
    suspend fun holdKey(keyCode: Int, ttlMs: Long) {
        if (_state.value != BridgeState.RUNNING) return
        client()?.requestHold(keyCode, ttlMs)
    }

    /** Called only after the app has ruled out KeySnap holding the assistant role. */
    suspend fun showAssistant(): Boolean {
        if (_state.value != BridgeState.RUNNING) return false
        return client()?.requestShowAssistant() == true
    }

    /**
     * send_message's "Send automatically": the bridge taps Send in the chat the app just opened, once
     * that chat shows [contactName] or [numberDigits], or at once in a [pinnedChat] the link itself
     * named (see SendButton). The bridge's outcome word (see
     * [BridgeProtocol.PRESS_SEND_OK]); [AUTO_SEND_ADVANCED_OFF] while Advanced Mode is off — only a
     * bridge answering its port may tap — and [AUTO_SEND_NO_REPLY] when no answer came, which may
     * mean the reply was lost after the tap. All four values are user data: never log them.
     */
    suspend fun pressSend(packageName: String, text: String, contactName: String, numberDigits: String, pinnedChat: Boolean = false): String {
        if (_state.value != BridgeState.RUNNING) return AUTO_SEND_ADVANCED_OFF
        val payload = JSONObject()
            .put("packageName", packageName)
            .put("text", text)
            .put("contactName", contactName)
            .put("number", numberDigits)
            .put("pinned", pinnedChat)
        return client()?.requestPressSend(payload.toString()) ?: AUTO_SEND_NO_REPLY
    }

    private fun onBridgeUp(status: BridgeStatus, message: String) {
        // A bridge is up, so any stale-replacement is settled: a later death in this process must not
        // read as "just updated" and restart on its own.
        staleReplaced.set(false)
        _bridgeInfo.value = status
        _state.value = BridgeState.RUNNING
        _statusMessage.value = message
        // The privileged bridge is authoritative while it runs; the in-app pipeline must not
        // execute the same script a second time.
        HardwareKeyTriggerCoordinator.setAdvancedBridgeActive(true)
        appContext?.let(SensitiveAppsGate::onBridgeUp)
        publishConfig()
        startStreaming()
        startWatchdog()
    }

    // Adoption runs from several callers at once (every initialize() starts two probes), so this must
    // not race, and a live stream is kept: its loop already reconnects to whatever bridge answers.
    @Synchronized
    private fun startStreaming() {
        if (streamJob?.isActive == true) return
        streamJob = scope.launch {
            while (isActive) {
                val result = client()?.stream(telemetryListener)
                // The bridge may still run, but a RELEASE sent meanwhile never arrives: put back its held runs now.
                HardwareKeyTriggerCoordinator.onBridgeStreamLost()
                if (!isActive) return@launch
                if (result == null) {
                    // Could not reconnect; the watchdog decides whether the bridge is really gone.
                    delay(2_000)
                } else {
                    delay(500)
                }
            }
        }
    }

    /**
     * Detects a bridge that died on its own (crash, reboot, manual kill) so the UI cannot keep
     * claiming Advanced Mode is active. Probing the port is the only reliable signal, since the app
     * has no parent/child relationship with the process.
     */
    @Synchronized
    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(5_000)
                if (_state.value != BridgeState.RUNNING) continue
                if (client()?.probe() == null) {
                    // One retry: a probe can lose a race against a busy accept loop.
                    delay(1_500)
                    if (client()?.probe() == null) onStoppedAnswering()
                }
            }
        }
    }

    /**
     * The bridge went without being asked. On this phone that means adbd restarted under it, and an
     * app may hold its plain-TCP port now, so no check of the old adbd's listener stands.
     * ponytail: a computer's check made in the seconds before the watchdog noticed is refused too;
     * running the lines again gets past it.
     */
    internal fun onStoppedAnswering() {
        Log.w(TAG, "Bridge stopped answering; marking Advanced Mode inactive")
        LoopbackVouch.clear(android.os.SystemClock.elapsedRealtime() / 1000)
        HardwareKeyTriggerCoordinator.setAdvancedBridgeActive(false)
        setStopped("Bridge terminated. Advanced Mode is off.")
    }

    private fun setStopped(message: String) {
        _state.value = BridgeState.STOPPED
        _statusMessage.value = message
        _bridgeInfo.value = null
    }

    private fun setError(message: String) {
        Log.w(TAG, message)
        _state.value = BridgeState.ERROR
        _statusMessage.value = message
        _bridgeInfo.value = null
        HardwareKeyTriggerCoordinator.setAdvancedBridgeActive(false)
    }
}
