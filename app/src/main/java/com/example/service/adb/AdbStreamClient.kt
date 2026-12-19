package com.example.service.adb

import android.content.Context
import android.util.Log
import com.example.bridge.BridgeAuth
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.concurrent.thread

/** Transport messages and Throwable.toString can contain a device address or an echoed payload. */
internal fun adbFailureSummary(error: Throwable): String = generateSequence(error) { it.cause }
    .take(8).map { it.javaClass.simpleName }.distinct().joinToString(" > ")

/** A system property as this app reads it; null when unset or unreadable. */
internal fun systemProperty(name: String): String? = runCatching {
    ProcessBuilder("getprop", name).start().inputStream.bufferedReader().use { it.readText() }.trim()
}.getOrNull()?.takeIf { it.isNotEmpty() }

/**
 * adbd's plain-TCP port (`adb tcpip`, the Wi-Fi-free switch), read the way adbd reads it; readable by
 * apps (checked on ColorOS 17). Null when it has none, or none KeySnap can read: then KeySnap never
 * connects to the loopback, and every other endpoint is safe in any mode ([connectAllowed]).
 */
internal fun adbdTcpPort(): Int? =
    (systemProperty("service.adb.tcp.port") ?: systemProperty("persist.adb.tcp.port"))?.toIntOrNull()?.takeIf { it > 0 }

private const val LOOPBACK_HOST = "127.0.0.1"

/**
 * Every ADB connection goes through here. Before TLS, libadb signs whatever AUTH challenge the other
 * end sends with KeySnap's trusted key, and plain ADB cannot tell who that other end is: an app
 * answering in adbd's place could pass adbd's own challenge through and log in to adbd as KeySnap.
 * - The loopback (adbd's plain-TCP listener, the Wi-Fi-free port) is reached only while a proven
 *   shell has just found that adbd owns it ([LoopbackVouch]). An app that bound the port before adbd
 *   could otherwise take KeySnap's connection, let adbd have the port (it retries every second) and
 *   relay its challenge.
 * - Every other endpoint is reached through [stlsOnlyRelay], which ends a connection that does not
 *   open with STLS. libadb ignores AUTH once in TLS, so a fake `_adb-tls-connect` record gets no
 *   signature, whether or not adbd also listens on plain TCP.
 */
internal fun AbsAdbConnectionManager.connectAllowed(host: String, port: Int): Boolean {
    if (host == LOOPBACK_HOST) {
        if (!LoopbackVouch.coversNow(port)) {
            Log.w("AdbStreamClient", "Not connecting to loopback port $port: no proven shell found adbd listening there")
            return false
        }
        return connect(host, port)
    }
    // The relay listens until libadb's connect returns: a port it let go of could be bound by another
    // app, and libadb would then reach that app with plain ADB and sign its AUTH challenge.
    return stlsOnlyRelay(host, port)?.use { connect(LOOPBACK_HOST, it.localPort) } ?: false
}

/** An ADB message header's command field for STLS, adbd's first answer on its TLS port. */
private const val A_STLS = 0x534c5453

/** True when [header], an ADB message's first 24 bytes, is STLS: its command and the magic complement. */
internal fun isStlsHeader(header: ByteArray): Boolean {
    if (header.size < 24) return false
    val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    return fields.getInt(0) == A_STLS && fields.getInt(20) == A_STLS.inv()
}

/**
 * Connects to [host]:[port] and returns a loopback listener of this process for libadb to connect to
 * in its place; null when [host] cannot be reached. The endpoint's first message is passed on only
 * when it is STLS, otherwise both ends close, so no AUTH challenge from there ever reaches libadb's
 * signer. One connection: the first to arrive takes it. The caller closes the listener once libadb's
 * connect has returned, never before: while it listens no other app can bind its port, so a stranger
 * that takes the one connection first only makes this attempt fail.
 */
internal fun stlsOnlyRelay(host: String, port: Int, timeoutMs: Int = 15_000): ServerSocket? {
    val target = runCatching { Socket().apply { connect(InetSocketAddress(host, port), timeoutMs) } }.getOrNull() ?: return null
    val server = runCatching { ServerSocket(0, 1, InetAddress.getByName(LOOPBACK_HOST)) }.getOrElse {
        target.close()
        return null
    }
    server.soTimeout = timeoutMs
    thread(isDaemon = true, name = "adb-stls-relay") {
        val client = runCatching { server.accept() }.getOrNull()
        val closeBoth = {
            runCatching { client?.close() }
            runCatching { target.close() }
        }
        if (client == null) {
            closeBoth()
            return@thread
        }
        thread(isDaemon = true, name = "adb-stls-relay-up") {
            runCatching { client.getInputStream().copyTo(target.getOutputStream()) }
            closeBoth()
        }
        runCatching {
            val input = target.getInputStream()
            val header = ByteArray(24)
            DataInputStream(input).readFully(header)
            if (isStlsHeader(header)) {
                client.getOutputStream().write(header)
                input.copyTo(client.getOutputStream())
            } else {
                Log.w("AdbStreamClient", "Endpoint on port $port did not open with STLS; closed before libadb saw it")
            }
        }
        closeBoth()
    }
    return server
}

/** The uids a listener KeySnap signs on may have: adbd (shell, 2000) or root (`adb root`). Apps are 10000 and up. */
private val ADBD_UIDS = setOf("0", "2000")

private fun hex4(port: Int) = Integer.toHexString(port).uppercase(Locale.ROOT).padStart(4, '0')

/** A `/proc/net/tcp{,6}` line of a socket listening on TCP [port] (state 0A), as an extended regex. */
private fun listenerPattern(port: Int) = ":${hex4(port)} [0-9A-F]+:[0-9A-F]{4} 0A "

/**
 * Prints every socket listening on TCP [port], IPv4 and IPv6, as `/proc/net/tcp` lines (state 0A).
 * For a proven shell only: apps cannot read `/proc/net` (checked on ColorOS 17).
 */
internal fun listenerCheckCommand(port: Int): String =
    "grep -hE '${listenerPattern(port)}' /proc/net/tcp /proc/net/tcp6"

/** Set by the computer's check ([computerVouchCommand]) to `port:seconds`: the port, and the phone's boot clock then. */
internal const val COMPUTER_VOUCH_PROPERTY = "debug.keysnap.loopback"

/** How long a computer's check stands, counted from the check: the time to go from the computer back to the phone. */
internal const val COMPUTER_VOUCH_SECONDS = 120L

/**
 * The lines "Start from a computer" has the user paste: one command per line, so they run the same in
 * PowerShell, cmd and macOS/Linux shells (nothing in the quotes any of them expands). They clear an
 * earlier check, switch adbd to TCP on [port] as `adb tcpip` always did, then, as the phone's shell,
 * check what no app can see ([listenerCheckCommand]) and set [COMPUTER_VOUCH_PROPERTY] only when at
 * least one socket listens on [port] and every one is adbd's. No app can set a `debug.` property.
 * `wait-for-disconnect` keeps the check off the adbd that `tcpip` restarts: without it the shell could
 * open on the old adbd and die with it ("error: closed", seen on the owner's phone 2026-12-01).
 * ponytail: an adbd that restarts before the computer reaches that line leaves it waiting; Ctrl+C and
 * running the lines again gets past it. `sleep 3` gives the new adbd time to bind the port.
 */
internal fun computerVouchCommand(port: Int): String {
    val listener = listenerPattern(port)
    val adbd = listener + "[0-9A-F:]+ [0-9A-F:]+ [0-9A-F]+ +(${ADBD_UIDS.joinToString("|")}) "
    val files = "/proc/net/tcp /proc/net/tcp6"
    return listOf(
        "adb shell setprop $COMPUTER_VOUCH_PROPERTY 0",
        "adb tcpip $port",
        "adb wait-for-disconnect",
        "adb wait-for-device shell \"sleep 3; " +
            "if grep -hE '$listener' $files | grep -vqE '$adbd'; then echo 'KeySnap: another app holds port $port. Restart the phone, then try again.'; " +
            "elif grep -qE '$adbd' $files; then sed 's/[.].*//;s/^/$port:/' /proc/uptime | xargs setprop $COMPUTER_VOUCH_PROPERTY && echo 'KeySnap: port $port checked. Go back to the phone.'; " +
            "else echo 'KeySnap: port $port is not open yet. Run these lines again.'; fi\"",
    ).joinToString("\n")
}

/**
 * How many seconds before [bootSeconds] a computer's check found adbd alone on [port], as [property]
 * ([COMPUTER_VOUCH_PROPERTY]) says, when that is at most [COMPUTER_VOUCH_SECONDS] and the check came
 * later than [after]; all on the phone's boot clock (`/proc/uptime`,
 * [android.os.SystemClock.elapsedRealtime]). Null for anything else: unset, garbled, another port.
 */
internal fun computerVouchAge(property: String?, port: Int, bootSeconds: Long, after: Long = Long.MIN_VALUE): Long? {
    val (vouched, at) = property?.split(':')?.takeIf { it.size == 2 } ?: return null
    val stamp = at.toLongOrNull() ?: return null
    return (bootSeconds - stamp).takeIf { vouched.toIntOrNull() == port && stamp > after && it in 0..COMPUTER_VOUCH_SECONDS }
}

/**
 * True when [lines], the output of [listenerCheckCommand], name at least one listener on [port] and
 * nothing but adbd's. Fields: `sl local rem st tx:rx tr:when retrnsmt uid …`. Any other line (an
 * unreadable file's error) reads as no: KeySnap then stays off the loopback.
 */
internal fun adbdOwnsListener(lines: List<String>, port: Int): Boolean {
    val rows = lines.filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
    return rows.isNotEmpty() && rows.all {
        it.size > 7 && it[1].endsWith(":${hex4(port)}") && it[3] == "0A" && it[7] in ADBD_UIDS
    }
}

/**
 * The plain-TCP port a proven shell last found adbd alone listening on, and when. KeySnap connects to
 * the loopback only within [FRESH_NANOS] of that check: an app can take the port only while adbd does
 * not hold it, so only after adbd's next start. Within that window only KeySnap's own `tcpip:` switch
 * restarts adbd on purpose, and it [clear]s this first, as does a bridge that stops answering (adbd
 * restarted under it); an adbd crash in those seconds is what is left.
 * A computer's check ([coveredByComputer]) is read from its property on every use, never copied, and
 * stands up to [COMPUTER_VOUCH_SECONDS] from the check itself, so there anything else that restarts
 * adbd in that time (USB debugging switched off and on) is left too, unless a running bridge finds the
 * port not adbd's alone or stops answering, and [clear]s it.
 */
internal object LoopbackVouch {
    private const val FRESH_NANOS = 20_000_000_000L

    /** Port, and when its check was made ([System.nanoTime]). */
    @Volatile
    private var last: Pair<Int, Long>? = null

    /** Boot-clock second from which no earlier check stands ([clear]): a computer's check from before it is refused. */
    @Volatile
    private var clearedAt = Long.MIN_VALUE

    fun record(port: Int, at: Long = System.nanoTime()) {
        last = port to at
    }

    /** adbd restarts (KeySnap's switch, or under a bridge that stopped answering), or a proven shell found the port not adbd's alone: no earlier check stands. */
    fun clear(bootSeconds: Long) {
        last = null
        clearedAt = bootSeconds
    }

    fun covers(port: Int, now: Long = System.nanoTime()): Boolean =
        last?.let { (vouched, at) -> vouched == port && now - at in 0..FRESH_NANOS } == true

    /**
     * True when [property], the computer's check as read just now, vouches for [port] at [bootSeconds]
     * ([computerVouchAge]) and was made after the last [clear]. Never copied: the lines' first
     * `setprop … 0` ends it at once, and nothing stretches it past [COMPUTER_VOUCH_SECONDS].
     * ponytail: the last [clear] is remembered in memory only; persist it (with the boot count) if a
     * process death between KeySnap's own adbd restart and a squatter's bind ever matters.
     */
    fun coveredByComputer(port: Int, property: String?, bootSeconds: Long): Boolean =
        computerVouchAge(property, port, bootSeconds, after = clearedAt) != null

    /** [covers], or the computer's check as its property reads now. Runs `getprop`: keep it off the main thread. */
    fun coversNow(port: Int): Boolean = covers(port) ||
        coveredByComputer(port, systemProperty(COMPUTER_VOUCH_PROPERTY), android.os.SystemClock.elapsedRealtime() / 1000)
}

/** Set over the endpoint and read back here; see [openAfterShellProof]. */
internal const val SHELL_PROOF_PROPERTY = "debug.keysnap.proof"

/**
 * Opens `shell:`[command] only on an endpoint that proved it is this phone's own shell: asked to set
 * [SHELL_PROOF_PROPERTY] to a fresh nonce, it did, as [readProperty] sees here. No app can set a
 * property, so one answering in adbd's place (a fake `_adb-tls-connect` record, a port taken before
 * adbd's) gets that request and nothing else, never the spawn command and the bridge token in it.
 * [command] is built only then, so whatever it commits to (a new token) waits for a proven shell.
 * Null, with nothing more sent, when the proof fails or [command] gives null.
 */
internal suspend fun <S : java.io.Closeable> openAfterShellProof(
    command: () -> String?,
    open: (String) -> S,
    readProperty: () -> String?,
    nonce: String = BridgeAuth.newNonce(),
    attempts: Int = 30,
    intervalMs: Long = 100,
): S? {
    // The proof's stream stays open while this polls: closing it at once could end the shell before setprop runs.
    val proven = open("shell:setprop $SHELL_PROOF_PROPERTY $nonce").use {
        var seen = false
        for (attempt in 0 until attempts) {
            if (readProperty() == nonce) {
                seen = true
                break
            }
            delay(intervalMs)
        }
        seen
    }
    return if (proven) command()?.let { open("shell:$it") } else null
}

class AdbStreamClient(private val context: Context) {

    companion object {
        private const val TAG = "AdbStreamClient"
    }

    private val sessionLock = Any()
    private var activeStream: AdbStream? = null
    private var sessionGeneration = 0L

    suspend fun startShellStream(
        host: String = "127.0.0.1",
        connectPort: Int,
        command: String = "getevent -l",
        onLineReceived: (String) -> Unit,
        onConnected: () -> Unit = {},
        onError: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val session = beginSession()
        var stream: AdbStream? = null
        try {
            // [host] is left out of every log line in this class: WirelessAdbManager passes the
            // device's real address on the user's network, which this project keeps out of logs in
            // every build type. Port and failure types stay, so the diagnostics this
            // class exists for are unaffected.
            Log.d(TAG, "Connecting with libadb on port $connectPort")
            val manager = LibAdbConnectionManager.get(context)
            if (!manager.connectAllowed(host, connectPort)) {
                error("ADB connection was rejected by the daemon")
            }
            if (!isCurrentSession(session)) return@withContext

            stream = openAfterShellProof({ command }, manager::openStream, { systemProperty(SHELL_PROOF_PROPERTY) })
                ?: error("The endpoint did not prove it is this phone's shell")
            if (!installStream(session, stream)) return@withContext
            onConnected()

            readLines(stream.openInputStream(), session, onLineReceived)
        } catch (cancelled: CancellationException) {
            Log.d(TAG, "ADB stream session $session cancelled")
            throw cancelled
        } catch (error: Exception) {
            if (isCurrentSession(session) && currentCoroutineContext().isActive) {
                var cause: Throwable? = error
                while (cause != null && cause !is java.net.ConnectException) {
                    cause = cause.cause
                }
                val detail = cause?.message ?: error.localizedMessage ?: error.message ?: error.javaClass.simpleName
                Log.e(TAG, "ADB shell stream failed: ${adbFailureSummary(error)}")
                onError("ADB Stream Error: $detail")
            }
        } finally {
            runCatching { stream?.close() }
            clearSession(session)
        }
    }

    /**
     * Runs one short-lived shell command and returns once [completeWhen] matches a line or
     * [timeoutMs] elapses, closing the stream either way.
     *
     * A detached spawn deliberately leaves `adb` with nothing more to send: the child holds no
     * standard stream, so the shell never reports EOF and [startShellStream] would block forever.
     * Completing on a marker line and then closing is what lets the app drop the ADB connection
     * while the spawned bridge keeps running. [command] is built only once the endpoint proved it is
     * this phone's shell ([openAfterShellProof]).
     */
    suspend fun runCommand(
        host: String,
        connectPort: Int,
        command: () -> String?,
        timeoutMs: Long = 20_000,
        onLine: (String) -> Unit = {},
        completeWhen: (String) -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val session = beginSession()
        var stream: AdbStream? = null
        var ran = false
        try {
            Log.d(TAG, "Running one-shot command on port $connectPort")
            val manager = LibAdbConnectionManager.get(context)
            if (!manager.connectAllowed(host, connectPort)) {
                error("ADB connection was rejected by the daemon")
            }
            if (!isCurrentSession(session)) return@withContext false

            stream = openAfterShellProof(command, manager::openStream, { systemProperty(SHELL_PROOF_PROPERTY) })
            if (stream == null) {
                Log.w(TAG, "The endpoint on port $connectPort did not prove it is this phone's shell; nothing sent")
                return@withContext false
            }
            if (!installStream(session, stream)) return@withContext false

            val completed = withTimeoutOrNull(timeoutMs) {
                readUntil(stream.openInputStream(), session, onLine, completeWhen)
            }
            // A timeout is not a failure here: the marker may be lost when the shell's stdout is
            // taken over by the detached child. The caller confirms success by probing the bridge.
            ran = completed ?: true
            ran
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "ADB one-shot command failed: ${adbFailureSummary(error)}")
            false
        } finally {
            runCatching { stream?.close() }
            // A failed run leaves nothing connected: libadb's connect() refuses while it still is, so an
            // endpoint that failed the proof would otherwise make the next port fail as well.
            if (!ran && isCurrentSession(session)) runCatching { LibAdbConnectionManager.get(context).disconnect() }
            clearSession(session)
        }
    }

    private fun readUntil(
        input: InputStream,
        session: Long,
        onLine: (String) -> Unit,
        completeWhen: (String) -> Boolean,
    ): Boolean {
        val bytes = ByteArray(8192)
        val lineBuffer = StringBuilder()
        while (isCurrentSession(session)) {
            val count = input.read(bytes)
            if (count < 0) return true
            lineBuffer.append(String(bytes, 0, count, Charsets.UTF_8))
            var newline = lineBuffer.indexOf('\n')
            while (newline >= 0) {
                val line = lineBuffer.substring(0, newline).trim()
                lineBuffer.delete(0, newline + 1)
                if (line.isNotEmpty()) {
                    onLine(line)
                    if (completeWhen(line)) return true
                }
                newline = lineBuffer.indexOf('\n')
            }
        }
        return false
    }

    fun stop() {
        val streamToClose = synchronized(sessionLock) {
            sessionGeneration++
            activeStream.also { activeStream = null }
        }
        runCatching { streamToClose?.close() }
        runCatching { LibAdbConnectionManager.get(context).disconnect() }
    }

    private fun readLines(
        input: InputStream,
        session: Long,
        onLineReceived: (String) -> Unit,
    ) {
        val bytes = ByteArray(8192)
        val lineBuffer = StringBuilder()
        while (isCurrentSession(session)) {
            val count = input.read(bytes)
            if (count < 0) break
            lineBuffer.append(String(bytes, 0, count, Charsets.UTF_8))
            var newline = lineBuffer.indexOf('\n')
            while (newline >= 0) {
                val line = lineBuffer.substring(0, newline).trim()
                lineBuffer.delete(0, newline + 1)
                if (line.isNotEmpty()) onLineReceived(line)
                newline = lineBuffer.indexOf('\n')
            }
        }
    }

    private fun beginSession(): Long {
        val oldStream: AdbStream?
        val session: Long
        synchronized(sessionLock) {
            oldStream = activeStream
            activeStream = null
            session = ++sessionGeneration
        }
        runCatching { oldStream?.close() }
        return session
    }

    private fun installStream(session: Long, stream: AdbStream): Boolean = synchronized(sessionLock) {
        if (sessionGeneration != session) {
            runCatching { stream.close() }
            false
        } else {
            activeStream = stream
            true
        }
    }

    private fun isCurrentSession(session: Long): Boolean = synchronized(sessionLock) {
        sessionGeneration == session
    }

    private fun clearSession(session: Long) {
        synchronized(sessionLock) {
            if (sessionGeneration == session) activeStream = null
        }
    }
}
