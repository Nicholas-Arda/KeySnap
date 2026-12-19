package com.example.service.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.RemoteInput
import android.content.Intent
import androidx.core.app.NotificationCompat
import android.util.Log
import com.example.MainActivity
import com.example.bridge.BridgeProtocol
import com.example.service.bridge.BridgeController
import com.example.service.bridge.BridgeState
import io.github.nicholasarda.keysnap.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.NetworkInterface

enum class PairingStatus {
    IDLE,
    SEARCHING_MDNS_AND_SCREEN,
    CREDENTIALS_CAPTURED,
    PAIRING_IN_PROGRESS,
    PAIRED_SUCCESS,
    CONNECTING_STREAM,
    ADVANCED_MODE_RUNNING,
    ERROR
}

internal const val BRIDGE_RESTARTING_MESSAGE = "Restarting Advanced Mode after an update…"
internal const val BRIDGE_UPDATED_RESTART_MESSAGE =
    "KeySnap was updated, so Advanced Mode needs a restart. Open setup to restart it."
internal const val BRIDGE_NOT_RUNNING_MESSAGE =
    "Advanced Mode is on but the bridge isn't running (normal after a reboot). " +
        "Restart it from the setup wizard."
private const val RESTART_AFTER_UPDATE_TIMEOUT_MS = 20_000L
private const val KEEP_WITHOUT_WIFI_MESSAGE = "Restarting Advanced Mode to work without Wi-Fi…"

/** What the launch-time bridge check found, and did about it. */
internal enum class StartupBridge { ADOPTED, RESTARTED, RESTART_FAILED, NOT_RUNNING, OFF }

/**
 * Adopts a live bridge; otherwise restarts one only when this process just replaced a stale bridge
 * (an app update) and the user still wants Advanced Mode. A reboot leaves nothing to replace, so it
 * keeps asking the user as before. The stale flag is consumed either way, so it restarts at most once.
 */
internal suspend fun resolveStartupBridge(
    adoptExisting: suspend () -> Boolean,
    takeStaleReplacement: () -> Boolean,
    advancedWanted: Boolean,
    restart: suspend () -> Boolean,
): StartupBridge = when {
    adoptExisting() -> StartupBridge.ADOPTED
    takeStaleReplacement() && advancedWanted ->
        if (restart()) StartupBridge.RESTARTED else StartupBridge.RESTART_FAILED
    advancedWanted -> StartupBridge.NOT_RUNNING
    else -> StartupBridge.OFF
}

/**
 * After the restart cap cut a spawn off: the command may already have reached the phone, and the
 * bridge binds its port a moment later. Probes like [BridgeController.start] does after spawning
 * (every [intervalMs], [attempts] times), so a bridge that comes up late is adopted instead of the
 * app calling Advanced Mode off while it runs — and running every shortcut a second time.
 */
internal suspend fun adoptLateSpawn(adopt: suspend () -> Boolean, attempts: Int = 10, intervalMs: Long = 500L): Boolean {
    repeat(attempts) { attempt ->
        if (adopt()) return true
        if (attempt < attempts - 1) delay(intervalMs)
    }
    return false
}

/**
 * Spawns on [first], then on every other port already resolved for this device ([untried]), and on a
 * fresh browse ([rebrowse]) only once none is left, at most [maxRebrowses] times. A failed port does
 * not mean wireless debugging is off: the daemon can advertise several records and only one listens,
 * and an app can advertise one of its own, so each failed port costs one attempt and never ends the
 * chain while another resolved port is left. Returns the port that started the bridge, or null.
 */
internal suspend fun spawnOnConnectPorts(
    first: Int?,
    untried: () -> Int?,
    rebrowse: suspend () -> Int?,
    maxRebrowses: Int,
    spawn: suspend (Int) -> Boolean,
): Int? {
    val tried = mutableSetOf<Int>()
    var port = first
    var rebrowses = 0
    while (true) {
        if (port != null && tried.add(port)) {
            if (spawn(port)) return port
            port = untried()
            continue
        }
        if (rebrowses++ >= maxRebrowses) return null
        port = rebrowse() ?: return null
    }
}

/** The status line for [outcome]; null leaves the current one. */
internal fun startupStatusMessage(outcome: StartupBridge, bridgeMessage: String): String? = when (outcome) {
    StartupBridge.ADOPTED, StartupBridge.RESTARTED -> bridgeMessage
    StartupBridge.RESTART_FAILED -> BRIDGE_UPDATED_RESTART_MESSAGE
    StartupBridge.NOT_RUNNING -> BRIDGE_NOT_RUNNING_MESSAGE
    StartupBridge.OFF -> null
}

object WirelessAdbManager {
    private const val TAG = "WirelessAdbManager"
    const val PAIRING_CHANNEL_ID = "adb_pairing_urgent_v2"
    private const val PREFS_NAME = "arda_mapper_adb_prefs"
    private const val PREF_AUTO_ASSISTANT = "auto_setup_assistant_enabled"
    private const val PREF_SAVED_CONNECT_PORT = "saved_connect_port"
    private const val PREF_SAVED_IP = "saved_ip"
    private const val PREF_ADVANCED_ENABLED = "advanced_mode_enabled"

    /** Renamed from "Expert Mode" (a competitor's name for the same feature). Read as a fallback
     *  so a user who had it on before the rename doesn't see it come back off. */
    private const val PREF_ADVANCED_ENABLED_LEGACY = "expert_mode_enabled"

    private const val PREF_KEEP_WITHOUT_WIFI = "keep_without_wifi"

    /**
     * adbd's TCP port for "Keep running without Wi-Fi" and the "Start from a computer" command
     * (`adb tcpip`). Off 5555, which scanners probe, and off the bridge's 38200–38699. Only keys
     * the phone already trusts get in; anyone else gets Android's own allow prompt.
     */
    const val WIFI_FREE_PORT = 41555

    /**
     * What a computer runs to open [WIFI_FREE_PORT] and vouch for it ([computerVouchCommand]): the
     * lines Setup tools shows; the setup wizards show and copy them word for word.
     */
    val WIFI_FREE_COMMAND = computerVouchCommand(WIFI_FREE_PORT)
    private const val LOOPBACK = "127.0.0.1"

    /** Fresh mDNS browses for a spawn once every resolved connect port failed ([spawnOnConnectPorts]). */
    private const val MAX_CONNECT_RETRIES = 2
    private const val PAIR_TAP_WINDOW_MS = 120_000L
    private const val RETURN_NOTIFICATION_ID = 4568

    private val managerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val transportLock = Mutex()
    private val _advancedAutostartEnabled = MutableStateFlow(false)
    val advancedAutostartEnabled: StateFlow<Boolean> = _advancedAutostartEnabled.asStateFlow()
    private val _autostartPermissionHeld = MutableStateFlow(false)
    val autostartPermissionHeld: StateFlow<Boolean> = _autostartPermissionHeld.asStateFlow()
    private val _keepWithoutWifi = MutableStateFlow(false)
    val keepWithoutWifi: StateFlow<Boolean> = _keepWithoutWifi.asStateFlow()

    /**
     * adbd's plain-TCP port answers, but no proven shell found adbd alone listening there, so KeySnap
     * stays off it ([LoopbackVouch]): another app may hold it. Shown under "Keep running without Wi-Fi".
     */
    private val _loopbackUnconfirmed = MutableStateFlow(false)
    val loopbackUnconfirmed: StateFlow<Boolean> = _loopbackUnconfirmed.asStateFlow()
    private var initialized = false

    /**
     * Advanced Mode is owned by [BridgeController]: it is true exactly while a detached, shell-UID
     * bridge answers its control port. This manager no longer hosts key reading — it only pairs,
     * connects, and spawns that process.
     */
    val isAdvancedModeRunning: StateFlow<Boolean> = BridgeController.state
        .map { it == BridgeState.RUNNING }
        .stateIn(managerScope, SharingStarted.Eagerly, false)

    /**
     * True once the launch-time probe in [initialize] has resolved. Observers that only want to
     * animate a genuine off-to-on activation (not a bridge adopted from an earlier app lifetime)
     * should wait for this before reacting to [isAdvancedModeRunning].
     */
    private val _startupBridgeCheckComplete = MutableStateFlow(false)
    val startupBridgeCheckComplete: StateFlow<Boolean> = _startupBridgeCheckComplete.asStateFlow()

    private val _pairingStatus = MutableStateFlow(PairingStatus.IDLE)
    val pairingStatus: StateFlow<PairingStatus> = _pairingStatus.asStateFlow()

    private val _statusMessage = MutableStateFlow<String>("Ready")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _autoAssistantEnabled = MutableStateFlow(true)
    val autoAssistantEnabled: StateFlow<Boolean> = _autoAssistantEnabled.asStateFlow()

    private val _discoveredIp = MutableStateFlow("127.0.0.1")
    val discoveredIp: StateFlow<String> = _discoveredIp.asStateFlow()

    private val _discoveredPairingPort = MutableStateFlow<Int?>(null)
    val discoveredPairingPort: StateFlow<Int?> = _discoveredPairingPort.asStateFlow()

    private val _discoveredPairingCode = MutableStateFlow<String?>(null)
    val discoveredPairingCode: StateFlow<String?> = _discoveredPairingCode.asStateFlow()

    private val _discoveredConnectPort = MutableStateFlow<Int?>(null)
    val discoveredConnectPort: StateFlow<Int?> = _discoveredConnectPort.asStateFlow()

    /** Live kernel activity, now reported by the detached bridge over the control socket. */
    val lastRawKernelLine: StateFlow<String?> = BridgeController.lastKernelActivity

    /** Input nodes reported by the detached bridge, keyed by /dev/input path. */
    val inputDevices: StateFlow<Map<String, String>> = BridgeController.inputDevices

    private val _pairingEvents = MutableSharedFlow<PairingStatus>(extraBufferCapacity = 2)
    val pairingEvents: SharedFlow<PairingStatus> = _pairingEvents.asSharedFlow()

    private var streamJob: Job? = null
    private var pairingClient: AdbPairingClient? = null
    private var streamClient: AdbStreamClient? = null
    private var appContext: Context? = null
    private var nsdManager: NsdManager? = null
    private val discoveryListeners = mutableListOf<NsdManager.DiscoveryListener>()
    private var isNsdScanning = false
    private val flowLock = Any()
    private var pairingFlowJob: Job? = null
    private var pairingFlowGeneration = 0L
    private var activePairingCode: String? = null
    private var awaitingFreshPairingPort = false
    private var pairingAttemptInProgress = false
    private var activeStreamEndpoint: Pair<String, Int>? = null

    /**
     * Host this pairing/connect flow is locked to, so a second wireless-debugging-enabled device
     * (or a stale mDNS answer from a previous session) on the same LAN can never donate its
     * connect port to a different device's IP. Null until a host is known, at which point either
     * listener below locks it in from the first resolution it accepts.
     */
    @Volatile
    private var expectedPairingHost: String? = null

    @Volatile
    private var lastConnectServiceResolutionAtMillis = 0L

    /**
     * Every `_adb-tls-connect._tcp` port resolved for this device, in resolution order. The
     * daemon can have more than one live record at a time (a rebind after pairing leaves the
     * previous name cached, so the new one is advertised with a "… (2)" suffix), and only one of
     * them accepts a TLS connection. Which one that is cannot be told from the service name, so
     * the spawn loop tries them in turn instead of guessing. [triedConnectPorts] keeps a refused
     * port from being handed back by the next re-browse.
     */
    private val connectPortCandidates = LinkedHashSet<Int>()
    private val triedConnectPorts = mutableSetOf<Int>()

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        _advancedAutostartEnabled.value = AdvancedAutostart.enabled(context)
        refreshAutostartPermission()
        if (initialized) return
        initialized = true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _autoAssistantEnabled.value = prefs.getBoolean(PREF_AUTO_ASSISTANT, true)
        _keepWithoutWifi.value = prefs.getBoolean(PREF_KEEP_WITHOUT_WIFI, false)
        val savedPort = prefs.getInt(PREF_SAVED_CONNECT_PORT, -1)
        if (savedPort > 0) _discoveredConnectPort.value = savedPort
        val savedIp = prefs.getString(PREF_SAVED_IP, "127.0.0.1") ?: "127.0.0.1"
        _discoveredIp.value = savedIp

        pairingClient = AdbPairingClient(context.applicationContext)
        streamClient = AdbStreamClient(context.applicationContext)
        ensurePairingNotificationChannel(context.applicationContext)

        // Deliberately does not re-spawn. A bridge started in an earlier app lifetime is still
        // running, and launching a second one would leave two readers competing for the same
        // gestures. BridgeController probes the control port and adopts whatever it finds; the
        // user re-runs the ADB flow only when nothing answers. The one exception is a stale bridge
        // this process just shut down after an app update: that is respawned once, below.
        BridgeController.initialize(context)
        managerScope.launch {
            var outcome = resolveStartupBridge(
                adoptExisting = BridgeController::detectExistingBridge,
                takeStaleReplacement = BridgeController::takeStaleReplacement,
                advancedWanted = prefs.getBoolean(PREF_ADVANCED_ENABLED, prefs.getBoolean(PREF_ADVANCED_ENABLED_LEGACY, false)),
                restart = ::restartAfterUpdate,
            )
            // No Wi-Fi needed over adbd's loopback port, but only once a proven shell found adbd alone
            // on it; with no bridge running only a computer's check can, so this mostly flags the port as unconfirmed.
            if (outcome == StartupBridge.NOT_RUNNING && startOverLoopback()) outcome = StartupBridge.RESTARTED
            when (outcome) {
                StartupBridge.ADOPTED, StartupBridge.RESTARTED -> _pairingStatus.value = PairingStatus.ADVANCED_MODE_RUNNING
                StartupBridge.RESTART_FAILED -> {
                    _pairingStatus.value = PairingStatus.IDLE
                    AdvancedAutostart.retryAfterUpdate(context)
                }
                else -> Unit
            }
            // A second initialize() (Accessibility service and Activity both call it) must not
            // overwrite a restart that the first one has in flight.
            val restartInFlight = outcome == StartupBridge.NOT_RUNNING && BridgeController.state.value == BridgeState.STARTING
            if (!restartInFlight) {
                startupStatusMessage(outcome, BridgeController.statusMessage.value)?.let { _statusMessage.value = it }
            }
            _startupBridgeCheckComplete.value = true
            if (outcome == StartupBridge.ADOPTED) AdvancedAutostart.syncSecureSettingsGrant(context)
        }
    }

    /**
     * Brings the bridge back after an app update replaced a stale one, through the same spawn path
     * the Advanced Mode toggle uses: the saved connect port first, mDNS when there is none, and
     * [connectShellStream]'s own re-browse when that port refuses. [BridgeController.start] re-probes
     * before spawning, so this can never add a second bridge.
     */
    private suspend fun restartAfterUpdate(): Boolean = restartBridge(BRIDGE_RESTARTING_MESSAGE, false)

    suspend fun restartAfterBoot(): Boolean = restartBridge("Starting Advanced Mode after the restart…", true)

    private suspend fun restartBridge(
        message: String,
        freshDiscovery: Boolean,
        failMessage: String = if (freshDiscovery) BRIDGE_NOT_RUNNING_MESSAGE else BRIDGE_UPDATED_RESTART_MESSAGE,
    ): Boolean {
        BridgeController.markStarting(message)
        _pairingStatus.value = PairingStatus.CONNECTING_STREAM
        _statusMessage.value = message
        var job: Job? = null
        var overLoopback = false
        // ponytail: one overall cap rather than per-stage ones; wireless debugging off or no network
        // fails well inside it, a healthy spawn takes a few seconds.
        try {
            withTimeoutOrNull(if (freshDiscovery) 30_000L else RESTART_AFTER_UPDATE_TIMEOUT_MS) {
                if (freshDiscovery) {
                    expectedPairingHost = null
                    synchronized(flowLock) { triedConnectPorts.clear() }
                }
                // The loopback port needs no Wi-Fi and no mDNS, so it goes first when a proven shell just
                // found adbd listening there (a stale bridge before an update replaced it).
                val loopback = vouchedLoopbackPort()
                overLoopback = loopback != null
                val port = loopback ?: (if (freshDiscovery) null else _discoveredConnectPort.value?.takeIf { it > 0 }) ?: run {
                    refreshConnectServiceDiscovery()
                    awaitVerifiedConnectPort()
                }
                if (port != null) {
                    job = connectShellStream(if (loopback != null) LOOPBACK else _discoveredIp.value, port)
                    job?.join()
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (job?.isActive == true) streamClient?.stop()
                job?.cancelAndJoin()
            }
        }
        if (BridgeController.state.value == BridgeState.RUNNING) return true
        // A spawn cut off by the cap may still bind its port; adopt it rather than call it failed.
        if (adoptLateSpawn(BridgeController::detectExistingBridge)) return true
        // adbd's plain-TCP port answered but could not be checked, and wireless debugging did not answer:
        // flagged, so the switch can say why (Wi-Fi, or "Start from a computer") instead of only failing.
        // Set either way, so a flag left from an earlier attempt never decides this one.
        _loopbackUnconfirmed.value = !overLoopback && loopbackPort() != null
        BridgeController.markStopped(failMessage)
        return false
    }

    /**
     * True while adbd listens on its plain-TCP port ([WIFI_FREE_PORT] from this app's switch or a
     * computer's `adb tcpip`); gone after a restart. With a bridge running it asks the bridge, so a port
     * another app holds does not count; with none, the port answering is all that can be told, and a
     * start over it then waits for a check only a bridge or a computer can make ([startOverLoopback]).
     */
    suspend fun wifiFreePortOpen(): Boolean {
        val port = loopbackPort() ?: return false.also { _loopbackUnconfirmed.value = false }
        if (BridgeController.state.value != BridgeState.RUNNING) return true
        return (LoopbackVouch.covers(port) || BridgeController.vouchLoopback(port)).also { _loopbackUnconfirmed.value = !it }
    }

    /**
     * The port in `service.adb.tcp.port` when something answers on it at the loopback, or null. That
     * something is not necessarily adbd: an app that bound the port before adbd's tcpip switch answers
     * in its place, and adbd retries the bind every second, so the app can take KeySnap's connection,
     * then let adbd have the port and pass adbd's AUTH challenge to KeySnap's key. Connect only to
     * [vouchedLoopbackPort].
     */
    private suspend fun loopbackPort(): Int? = withContext(Dispatchers.IO) {
        adbdTcpPort()?.takeIf { port ->
            runCatching {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(LOOPBACK, port), 500) }
                true
            }.getOrDefault(false)
        }
    }

    /** [loopbackPort] when a proven shell found adbd alone listening there just now ([loopbackVouched]), else null. */
    private suspend fun vouchedLoopbackPort(): Int? = loopbackPort()?.takeIf { loopbackVouched(it) }

    /**
     * A proven shell's check ([LoopbackVouch]). With a bridge running only its answer now counts: a no
     * clears every earlier check, and one that does not answer may have died with the adbd it checked.
     * With none, an earlier check still fresh, or the computer's, which the lines "Start from a
     * computer" shows ([computerVouchCommand]) leave in [COMPUTER_VOUCH_PROPERTY] for two minutes.
     */
    private suspend fun loopbackVouched(port: Int): Boolean =
        if (BridgeController.state.value == BridgeState.RUNNING) {
            BridgeController.vouchLoopback(port)
        } else {
            withContext(Dispatchers.IO) { LoopbackVouch.coversNow(port) }
        }

    /**
     * Starts the bridge over the loopback port when adbd listens there and none is running. "Start
     * from a computer" polls this. Only once a proven shell found adbd alone on the port, which with no
     * bridge running only the computer's lines do ([loopbackVouched]): otherwise it refuses and says so.
     */
    suspend fun startOverLoopback(): Boolean {
        if (BridgeController.state.value == BridgeState.RUNNING) return false
        val port = loopbackPort() ?: return false
        if (!loopbackVouched(port)) {
            _loopbackUnconfirmed.value = true
            return false
        }
        connectShellStream(LOOPBACK, port).join()
        return BridgeController.state.value == BridgeState.RUNNING
    }

    /**
     * "Keep running without Wi-Fi". On with a bridge running over wireless debugging, it is
     * restarted at once: adbd's switch to TCP ends it anyway, so do it now rather than at some
     * later spawn. Off only stops KeySnap opening the port; adbd keeps listening until the phone
     * restarts, because switching it back (`adb usb`) also turns wireless debugging off on ColorOS.
     */
    fun setKeepWithoutWifi(enabled: Boolean) {
        val context = appContext ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(PREF_KEEP_WITHOUT_WIFI, enabled).apply()
        _keepWithoutWifi.value = enabled
        if (!enabled || BridgeController.state.value != BridgeState.RUNNING) return
        managerScope.launch {
            if (loopbackPort() == null) restartBridge(KEEP_WITHOUT_WIFI_MESSAGE, true)
        }
    }

    /**
     * Asks adbd over the wireless transport at [ip]:[port] to listen on [WIFI_FREE_PORT] too, as
     * `adb tcpip` does. adbd restarts and that ends a running bridge, so this runs before a spawn and
     * waits for the old bridge to stop answering. True once the loopback port answers.
     */
    private suspend fun openWifiFreePort(context: Context, ip: String, port: Int): Boolean {
        val manager = LibAdbConnectionManager.get(context)
        // adbd restarts: until a proven shell checks its new listener, no earlier check stands.
        LoopbackVouch.clear(android.os.SystemClock.elapsedRealtime() / 1000)
        val asked = runCatching {
            check(manager.connectAllowed(ip, port))
            manager.openStream("tcpip:$WIFI_FREE_PORT").use { it.openInputStream().bufferedReader().readLine() }
            true
        }.onFailure { Log.w(TAG, "Could not switch adbd to TCP: ${adbFailureSummary(it)}") }.getOrDefault(false)
        runCatching { manager.disconnect() }
        if (!asked) return false
        repeat(20) {
            if (loopbackPort() != null) {
                BridgeController.awaitGone()
                return true
            }
            delay(500)
        }
        return false
    }

    fun isAdvancedModeWanted(context: Context? = appContext): Boolean {
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return false
        return prefs.getBoolean(PREF_ADVANCED_ENABLED, prefs.getBoolean(PREF_ADVANCED_ENABLED_LEGACY, false))
    }

    fun refreshAutostartPermission() {
        _autostartPermissionHeld.value = appContext?.let(AdvancedAutostart::hasPermission) == true
    }

    suspend fun cancelPendingStart() {
        val pending = streamJob
        if (pending?.isActive == true) {
            streamClient?.stop()
            pending.cancelAndJoin()
        }
    }

    /** The wizard's Try again: [cancelPendingStart] leaves the status alone, so a failed one stayed red. */
    fun resetPairingStatus() {
        if (BridgeController.state.value != BridgeState.RUNNING) _pairingStatus.value = PairingStatus.IDLE
    }

    /** Takes down "Waiting for ADB pairing", e.g. once the wizard switches to starting from a computer. */
    fun cancelPairingNotification() {
        appContext?.getSystemService(NotificationManager::class.java)?.cancel(PairingNotificationReceiver.NOTIFICATION_ID)
    }

    suspend fun setAdvancedAutostartEnabled(enabled: Boolean): Boolean {
        val context = appContext ?: return false
        _advancedAutostartEnabled.value = enabled
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(AdvancedAutostart.PREF_ENABLED, enabled).commit()
        if (!enabled) {
            AdvancedAutostart.cancelJobs(context)
            AdvancedAutostart.clearFailure(context)
            if (AdvancedAutostart.ownsWifiDebugging(context)) {
                // Restoring wireless debugging can terminate adbd's bridge child. Stop cleanly first.
                return BridgeController.stop().also {
                    if (it || BridgeController.state.value == BridgeState.STOPPED) persistAdvancedModeWanted(false)
                }
            }
        }
        return AdvancedAutostart.syncSecureSettingsGrant(context)
    }

    private fun ownAddresses(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }.toSet()
    }.getOrDefault(emptySet())

    /** Checks the existing pairing with an authenticated session, without a spawn or settings write.
     * Android does not reliably refresh its paired-key expiry for wireless TLS connections.
     */
    suspend fun touchPairing(): Boolean = transportLock.withLock {
        val context = appContext ?: return@withLock false
        if (pairingAttemptInProgress || streamJob?.isActive == true) return@withLock false
        // adbd's plain-TCP listener needs no Wi-Fi, but only once the running bridge (or a computer) found adbd alone on it.
        val loopback = loopbackPort()?.takeIf { loopbackVouched(it) }
        val port = loopback ?: run {
            expectedPairingHost = null
            synchronized(flowLock) { triedConnectPorts.clear() }
            refreshConnectServiceDiscovery()
            awaitVerifiedConnectPort()
        } ?: return@withLock false
        val client = AdbStreamClient(context)
        var acknowledged = false
        try {
            // A successful connect can precede adbd registering the authenticated transport.
            // Wait for a harmless response before closing it, so the daily touch is a real session.
            val marker = "KEYSNAP_PAIRING_TOUCH"
            val completed = client.runCommand(
                host = if (loopback != null) LOOPBACK else _discoveredIp.value,
                connectPort = port,
                command = { "echo $marker" },
                onLine = { if (it == marker) acknowledged = true },
                completeWhen = { it == marker },
            )
            // Spawn callers accept a lost marker after probing their bridge; this caller must not.
            completed && acknowledged
        } finally {
            client.stop()
        }
    }

    fun setAutoAssistantEnabled(enabled: Boolean) {
        _autoAssistantEnabled.value = enabled
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(PREF_AUTO_ASSISTANT, enabled)?.apply()
    }

    /**
     * Called by KeyMapperAccessibilityService or UI when screen scanner or notification
     * detects pairing credentials from Developer Options Wireless Debugging dialog.
     */
    fun onCredentialsDetectedFromScreen(ip: String?, port: Int?, code: String?) {
        val normalizedCode = code?.takeIf { it.matches(Regex("\\d{6}")) } ?: return
        synchronized(flowLock) {
            if (pairingAttemptInProgress && normalizedCode == activePairingCode) {
                Log.d(TAG, "Ignoring duplicate accessibility credentials for active pairing flow")
                return
            }

            val normalizedIp = ip?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
            expectedPairingHost = normalizedIp
            if (normalizedIp != null) _discoveredIp.value = normalizedIp
            activePairingCode = normalizedCode
            _discoveredPairingCode.value = normalizedCode

            // A pairing dialog refresh invalidates its previous ephemeral port. The accessibility
            // hierarchy can briefly expose stale text, so only a subsequent mDNS resolution may
            // supply the port used by this new flow.
            _discoveredPairingPort.value = null
            awaitingFreshPairingPort = true
            pairingAttemptInProgress = true
            pairingFlowGeneration++
        }

        Log.d(TAG, "🎯 New pairing code captured; invalidated cached pairing port and waiting for mDNS")
        _pairingStatus.value = PairingStatus.CREDENTIALS_CAPTURED
        _statusMessage.value = "Pairing code detected; waiting for a fresh mDNS port."
        if (_autoAssistantEnabled.value) restartMdnsDiscovery()
    }

    
    fun isSearchingMdnsAndScreen(): Boolean {
        return _pairingStatus.value == PairingStatus.SEARCHING_MDNS_AND_SCREEN
    }

    /** Set by the user's "Open settings and start pairing" tap; one tap of each kind per start. */
    @Volatile
    private var pairTapArmedUntil = 0L
    @Volatile
    private var wirelessRowTapArmedUntil = 0L
    @Volatile
    private var setupArmedUntil = 0L

    fun armPairWithCodeTap() {
        val until = android.os.SystemClock.elapsedRealtime() + PAIR_TAP_WINDOW_MS
        pairTapArmedUntil = until
        wirelessRowTapArmedUntil = until
        setupArmedUntil = until
    }
    fun disarmPairWithCodeTap() {
        pairTapArmedUntil = 0L
        wirelessRowTapArmedUntil = 0L
        setupArmedUntil = 0L
    }

    private fun setupInProgress() = android.os.SystemClock.elapsedRealtime() < setupArmedUntil

    /** One tap on the "Wireless debugging" row in Developer options, opening its screen. */
    fun takeWirelessRowTap(): Boolean = synchronized(flowLock) {
        val now = android.os.SystemClock.elapsedRealtime()
        (isSearchingMdnsAndScreen() && now < wirelessRowTapArmedUntil).also { if (it) wirelessRowTapArmedUntil = 0L }
    }

    /** Consumes the single tap: a later screen change, a Back, or a reopened dialog never taps again. */
    fun takePairWithCodeTap(): Boolean = synchronized(flowLock) {
        val now = android.os.SystemClock.elapsedRealtime()
        (isSearchingMdnsAndScreen() && now < pairTapArmedUntil).also { if (it) pairTapArmedUntil = 0L }
    }

    /** Uses an existing pairing first; false means wireless debugging is off or the pairing is gone. */
    suspend fun connectWithExistingPairing(): Boolean = restartBridge("Connecting with the existing pairing…", true)

    fun startSearchingMdns() {
        _pairingStatus.value = PairingStatus.SEARCHING_MDNS_AND_SCREEN
        _statusMessage.value = "Scanning for pairing code and port... (open Developer Options)"
        startMdnsDiscovery()
    }

    private fun startMdnsDiscovery() {
        if (isNsdScanning) return
        val ctx = appContext ?: return
        try {
            nsdManager = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
            val pairingListener = createNsdDiscoveryListener("_adb-tls-pairing._tcp") { serviceInfo ->
                val port = serviceInfo.port
                val host = serviceInfo.host?.hostAddress
                Log.d(TAG, "mDNS discovered a pairing service on port $port")
                val expected = expectedPairingHost
                if (host.isNullOrBlank() || (expected != null && host != expected) ||
                    (expected == null && !isOwnAddress(host, ownAddresses()))) {
                    if (!host.isNullOrBlank()) {
                        Log.d(TAG, "Ignoring a pairing service from an unexpected host")
                    }
                } else {
                    if (expected == null) expectedPairingHost = host
                    _discoveredIp.value = host
                    if (port > 0) {
                        val shouldStart = synchronized(flowLock) {
                            if (!awaitingFreshPairingPort || !pairingAttemptInProgress) {
                                false
                            } else {
                                awaitingFreshPairingPort = false
                                _discoveredPairingPort.value = port
                                true
                            }
                        }
                        if (shouldStart) maybeStartPairing()
                    }
                }
            }
            val connectListener = createNsdDiscoveryListener("_adb-tls-connect._tcp") { serviceInfo ->
                val port = serviceInfo.port
                val host = serviceInfo.host?.hostAddress
                Log.d(TAG, "mDNS resolved a connect service on port $port")
                val expected = expectedPairingHost

                if ((expected != null && host != expected) || (expected == null && !isOwnAddress(host, ownAddresses()))) {
                    // A second wireless-debugging-enabled device (or an emulator) on the same LAN
                    // advertises its own connect port; without this check its port would get
                    // paired with a different device's IP and every connection would refuse.
                    Log.d(TAG, "Ignoring a connect service from an unexpected host")
                } else if (port > 0) {
                    if (!host.isNullOrBlank()) _discoveredIp.value = host
                    val isFirst = synchronized(flowLock) {
                        connectPortCandidates.add(port) && connectPortCandidates.size == 1
                    }
                    lastConnectServiceResolutionAtMillis = android.os.SystemClock.elapsedRealtime()
                    if (isFirst) saveConnectPort(port)
                }
            }
            discoveryListeners += pairingListener
            discoveryListeners += connectListener
            nsdManager?.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairingListener)
            nsdManager?.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, connectListener)
            isNsdScanning = true
        } catch (e: Exception) {
            Log.w(TAG, "NsdManager discovery notice: ${e.message}")
        }
    }

    /**
     * A new browse, so the pairing service of the dialog open now is reported after the code. NSD
     * reports a service once per browse, and the browse started with "Pair with code" usually
     * resolved the dialog's port before the code existed, when it had to be dropped.
     */
    private fun restartMdnsDiscovery() {
        stopMdnsDiscovery()
        startMdnsDiscovery()
    }

    private fun stopMdnsDiscovery() {
        val manager = nsdManager
        discoveryListeners.forEach { listener ->
            runCatching { manager?.stopServiceDiscovery(listener) }
        }
        discoveryListeners.clear()
        isNsdScanning = false
    }

    /** Re-query mDNS because ADB's TLS connect endpoint changes after pairing. */
    private fun refreshConnectServiceDiscovery() {
        stopMdnsDiscovery()
        _discoveredConnectPort.value = null
        synchronized(flowLock) { connectPortCandidates.clear() }
        lastConnectServiceResolutionAtMillis = 0L
        startMdnsDiscovery()
    }

    private fun createNsdDiscoveryListener(serviceType: String, onResolved: (NsdServiceInfo) -> Unit): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD discovery started: $regType")
            }
            override fun onServiceFound(service: NsdServiceInfo) {
                try {
                    nsdManager?.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                            Log.w(TAG, "NSD resolve failed for $serviceType: $errorCode")
                        }
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) = onResolved(serviceInfo)
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "resolveService error", e)
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(type: String) {
                Log.d(TAG, "NSD discovery stopped: $type")
            }
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                Log.w(TAG, "NSD start failed for $type: $errorCode")
                runCatching { nsdManager?.stopServiceDiscovery(this) }
            }
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) {
                Log.w(TAG, "NSD stop failed for $type: $errorCode")
            }
        }
    }

    fun startPairAndConnect(
        ip: String = "127.0.0.1",
        pairingPort: Int,
        @Suppress("UNUSED_PARAMETER") connectPort: Int,
        pairingCode: String,
    ) {
        val generation = synchronized(flowLock) {
            if (activePairingCode != pairingCode) activePairingCode = pairingCode
            pairingAttemptInProgress = true
            // A port that refused during an earlier flow may well be the live one now.
            triedConnectPorts.clear()
            pairingFlowGeneration
        }
        pairingFlowJob?.cancel()
        pairingFlowJob = managerScope.launch {
            _pairingStatus.value = PairingStatus.PAIRING_IN_PROGRESS
            _statusMessage.value = "Pairing with wireless ADB..."

            val client = pairingClient ?: AdbPairingClient(appContext ?: return@launch)
            when (val result = client.pair(ip, pairingPort, pairingCode)) {
                is AdbPairingClient.PairingResult.Success -> {
                    if (!isCurrentPairingFlow(generation, pairingCode)) return@launch
                    appContext?.let { context ->
                        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                            .cancel(PairingNotificationReceiver.NOTIFICATION_ID)
                        if (setupInProgress()) {
                            // Started from the wizard, so the user is in Settings: bring them back now
                            // and let the wizard show "connecting" while the bridge starts.
                            disarmPairWithCodeTap()
                            returnToApp(context)
                        }
                    }
                    _pairingStatus.value = PairingStatus.PAIRED_SUCCESS
                    _statusMessage.value = result.message
                    saveIp(ip)

                    // The two endpoints advertised before pairing may already be stale.
                    // Start a new browse cycle and accept only a connection port resolved after it.
                    refreshConnectServiceDiscovery()
                    delay(600)
                    if (!isCurrentPairingFlow(generation, pairingCode)) return@launch
                    _pairingStatus.value = PairingStatus.CONNECTING_STREAM
                    _statusMessage.value = "Starting Advanced Mode (optimized getevent stream)..."
                    val finalConnectPort = awaitVerifiedConnectPort()
                    if (finalConnectPort == null) {
                        finishPairingFlow(generation, pairingCode)
                        _pairingStatus.value = PairingStatus.ERROR
                        _statusMessage.value = "ADB connect service not found. Keep Wireless Debugging on and try again."
                        appContext?.let {
                            showPairingNotification(it, it.getString(R.string.notif_pairing_no_port))
                        }
                        return@launch
                    }
                    connectShellStream(ip, finalConnectPort, generation, pairingCode)
                }

                is AdbPairingClient.PairingResult.Error -> {
                    finishPairingFlow(generation, pairingCode)
                    _pairingStatus.value = PairingStatus.ERROR
                    _statusMessage.value = result.error
                    appContext?.let {
                        showPairingNotification(it, it.getString(R.string.notif_pairing_failed))
                    }
                }
            }
        }
    }

    /**
     * Spawns the detached System Bridge over the authorized ADB shell.
     *
     * The ADB connection is only a launcher: once the bridge is running as its own session
     * leader, this stream is closed and the bridge keeps detecting keys and executing actions
     * even after the app process is killed. Nothing about Advanced Mode depends on this connection
     * staying open.
     */
    fun connectShellStream(
        ip: String = "127.0.0.1",
        port: Int,
        pairingGeneration: Long? = null,
        pairingCode: String? = null,
    ): Job {
        val endpoint = ip to port
        val running = streamJob
        if (running != null && running.isActive && activeStreamEndpoint == endpoint) {
            Log.d(TAG, "Ignoring a duplicate bridge spawn request")
            return running
        }

        streamJob?.cancel()
        activeStreamEndpoint = endpoint
        return managerScope.launch { transportLock.withLock {
            val context = appContext ?: return@withLock

            // Short-lived: it protects the setup coroutine while the app may be backgrounded.
            // It is not a keep-alive for Advanced Mode, which now outlives the app entirely.
            WirelessAdbHelperService.start(context)
            try {
                var started: Pair<String, Int>? = null
                var adbConnected = false
                synchronized(flowLock) { triedConnectPorts.clear() }
                val client = streamClient ?: AdbStreamClient(context)
                suspend fun spawn(host: String, at: Int): Boolean {
                    _pairingStatus.value = PairingStatus.CONNECTING_STREAM
                    _statusMessage.value = "ADB connected; starting the detached bridge..."
                    return BridgeController.start { command, onLine ->
                        client.runCommand(
                            host = host,
                            connectPort = at,
                            command = command,
                            onLine = onLine,
                            completeWhen = { line -> line.contains(BridgeProtocol.SPAWN_MARKER) },
                        ).also { if (it) adbConnected = true }
                    }.also { if (it) started = host to at }
                }
                // adbd's plain-TCP listener only when a proven shell just found adbd alone on it
                // ([LoopbackVouch]); then no other port is tried. A bridge spawned over either transport
                // outlives wireless debugging going off once adbd listens on TCP: the transport is
                // closed right after the spawn anyway.
                val loopback = vouchedLoopbackPort()
                if (loopback != null) {
                    spawn(LOOPBACK, loopback)
                } else {
                    // The switch restarts adbd, its TLS listener on a new port: browse for that one.
                    val switched = _keepWithoutWifi.value && loopbackPort() == null && openWifiFreePort(context, ip, port)
                    spawnOnConnectPorts(
                        first = if (switched) null else port,
                        untried = ::untriedConnectPort,
                        rebrowse = {
                            refreshConnectServiceDiscovery()
                            awaitVerifiedConnectPort()
                        },
                        maxRebrowses = MAX_CONNECT_RETRIES + if (switched) 1 else 0,
                    ) { at ->
                        synchronized(flowLock) { triedConnectPorts.add(at) }
                        saveConnectPort(at)
                        spawn(ip, at).also { if (!it) Log.w(TAG, "Bridge spawn failed on port $at; trying the next resolved ADB port") }
                    }
                }

                if (pairingGeneration != null && pairingCode != null) {
                    finishPairingFlow(pairingGeneration, pairingCode)
                }
                val endpoint = started
                if (endpoint != null) {
                    activeStreamEndpoint = endpoint
                    _pairingStatus.value = PairingStatus.ADVANCED_MODE_RUNNING
                    _statusMessage.value = BridgeController.statusMessage.value
                    persistAdvancedModeWanted(true)
                    if (adbConnected) AdvancedAutostart.recordTouch(context)
                    AdvancedAutostart.syncSecureSettingsGrant(context)
                    // adbd on TCP (the switch, or a computer's `adb tcpip`): the new bridge checks who
                    // holds that port, so another app on it shows as such instead of as "Active".
                    wifiFreePortOpen()
                } else {
                    if (loopback == null && loopbackPort() != null) _loopbackUnconfirmed.value = true
                    activeStreamEndpoint = null
                    _pairingStatus.value = PairingStatus.ERROR
                    _statusMessage.value = BridgeController.statusMessage.value
                }
            } finally {
                // The ADB stream has done its only job; drop it so nothing ties the bridge to
                // this app process.
                streamClient?.stop()
                WirelessAdbHelperService.stop(context)
            }
        } }.also { streamJob = it }
    }

    /**
     * The TLS connect port is ephemeral. Never reuse a persisted port after pairing;
     * wait for the current `_adb-tls-connect._tcp` mDNS advertisement instead.
     */
    private suspend fun awaitVerifiedConnectPort(): Int? {
        val deadline = android.os.SystemClock.elapsedRealtime() + 8_000L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val age = android.os.SystemClock.elapsedRealtime() - lastConnectServiceResolutionAtMillis
            if (age in 0..15_000L) untriedConnectPort()?.let { return it }
            delay(200)
        }
        return null
    }

    /** The first freshly advertised connect port that has not already refused a connection. */
    private fun untriedConnectPort(): Int? = synchronized(flowLock) {
        connectPortCandidates.firstOrNull { it !in triedConnectPorts }
    }

    private fun isCurrentPairingFlow(generation: Long, code: String): Boolean =
        synchronized(flowLock) {
            pairingAttemptInProgress && pairingFlowGeneration == generation && activePairingCode == code
        }

    private fun finishPairingFlow(generation: Long, code: String) {
        synchronized(flowLock) {
            if (pairingFlowGeneration == generation && activePairingCode == code) {
                pairingAttemptInProgress = false
                awaitingFreshPairingPort = false
                activePairingCode = null
            }
        }
    }

    fun stopAdvancedMode() {
        appContext?.let(AdvancedAutostart::cancelJobs)
        val pendingStart = streamJob
        streamJob?.cancel()
        streamJob = null
        streamClient?.stop()
        activeStreamEndpoint = null
        expectedPairingHost = null
        synchronized(flowLock) {
            pairingFlowGeneration++
            pairingFlowJob?.cancel()
            pairingFlowJob = null
            pairingAttemptInProgress = false
            awaitingFreshPairingPort = false
            activePairingCode = null
        }
        managerScope.launch {
            pendingStart?.cancelAndJoin()
            // A bridge that still answers is still on: saving "not wanted" or showing IDLE would
            // disagree with what is running. stop() has already said "still running, try again".
            if (BridgeController.stop()) {
                persistAdvancedModeWanted(false)
                _pairingStatus.value = PairingStatus.IDLE
                appContext?.let(AdvancedAutostart::clearFailure)
            } else if (BridgeController.state.value == BridgeState.STOPPED) {
                persistAdvancedModeWanted(false)
                _pairingStatus.value = PairingStatus.IDLE
            }
            _statusMessage.value = BridgeController.statusMessage.value
        }
    }

    /**
     * Records whether the user wants Advanced Mode, which is separate from whether it is running:
     * a bridge dies on reboot, so on the next launch the app probes for a live bridge first and
     * only re-runs the ADB flow when the user asks for it.
     */
    private fun persistAdvancedModeWanted(wanted: Boolean) {
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(PREF_ADVANCED_ENABLED, wanted)?.apply()
    }

    private fun saveConnectPort(port: Int) {
        _discoveredConnectPort.value = port
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putInt(PREF_SAVED_CONNECT_PORT, port)?.apply()
    }

    private fun saveIp(ip: String) {
        _discoveredIp.value = ip
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putString(PREF_SAVED_IP, ip)?.apply()
    }

    fun onCredentialsFromNotification(code: String, port: Int?) {
        if (!code.matches(Regex("\\d{6}"))) {
            _statusMessage.value = "Pairing code must be 6 digits."
            return
        }
        synchronized(flowLock) {
            if (pairingAttemptInProgress && code == activePairingCode) return
            expectedPairingHost = null
            activePairingCode = code
            _discoveredPairingCode.value = code
            _discoveredPairingPort.value = null
            awaitingFreshPairingPort = true
            pairingAttemptInProgress = true
            pairingFlowGeneration++
        }
        _pairingStatus.value = PairingStatus.CREDENTIALS_CAPTURED
        _statusMessage.value = "Pairing code received from notification; waiting for a fresh mDNS port."
        restartMdnsDiscovery()
    }

    private fun maybeStartPairing() {
        val pairingPort: Int
        val code: String
        val generation: Long
        synchronized(flowLock) {
            pairingPort = _discoveredPairingPort.value ?: return
            code = activePairingCode ?: return
            if (awaitingFreshPairingPort) return
            generation = pairingFlowGeneration
        }
        if (pairingFlowJob?.isActive == true) return
        startPairAndConnect(
            ip = _discoveredIp.value,
            pairingPort = pairingPort,
            connectPort = _discoveredConnectPort.value ?: -1,
            pairingCode = code,
        )
        Log.d(TAG, "Started pairing flow $generation using fresh mDNS port $pairingPort")
    }

    /**
     * Android lets an app with a bound Accessibility service start its activity from the background.
     * Where that is blocked anyway, a tap on a notification brings the user back.
     */
    private fun returnToApp(context: Context) {
        if (MainActivity.isResumed) return
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        managerScope.launch {
            // ColorOS can take a few seconds to bring the task forward; only a real miss gets a notification.
            repeat(10) {
                delay(500)
                if (MainActivity.isResumed) return@launch
            }
            // Called at pairing, before the bridge answers; the notification says
            // "Advanced Mode is on", so it waits until that is true.
            val outcome = withTimeoutOrNull(60_000L) {
                pairingStatus.first { it == PairingStatus.ADVANCED_MODE_RUNNING || it == PairingStatus.ERROR }
            }
            if (outcome != PairingStatus.ADVANCED_MODE_RUNNING || MainActivity.isResumed) return@launch
            val open = PendingIntent.getActivity(context, RETURN_NOTIFICATION_ID, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = NotificationCompat.Builder(context, PAIRING_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(context.getString(R.string.notif_return_title))
                .setContentText(context.getString(R.string.notif_return_body))
                .setContentIntent(open).setAutoCancel(true).build()
            try { context.getSystemService(NotificationManager::class.java).notify(RETURN_NOTIFICATION_ID, notification) }
            catch (_: SecurityException) { /* Notifications denied; the user returns by hand. */ }
        }
    }

    fun ensurePairingNotificationChannel(context: Context) {
        val channel = NotificationChannel(
            PAIRING_CHANNEL_ID,
            context.getString(R.string.notif_channel_pairing),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_pairing_description)
            enableVibration(true)
            setShowBadge(true)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun showPairingNotification(context: Context, message: String? = null) {
        val body = message ?: context.getString(R.string.notif_pairing_default)
        ensurePairingNotificationChannel(context)
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val remoteInput = RemoteInput.Builder(PairingNotificationReceiver.KEY_PAIRING_INPUT)
            .setLabel(context.getString(R.string.notif_pairing_input_label))
            .build()
        val intent = Intent(context, PairingNotificationReceiver::class.java).apply {
            action = PairingNotificationReceiver.ACTION_SUBMIT_PAIRING_CODE
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val action = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            context.getString(R.string.notif_pairing_enter_code),
            pendingIntent
        ).addRemoteInput(remoteInput).build()
        val notification = NotificationCompat.Builder(context, PAIRING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.notif_pairing_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .addAction(action)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .build()
        notificationManager.notify(PairingNotificationReceiver.NOTIFICATION_ID, notification)
    }

}
