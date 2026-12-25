package com.example.bridge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Loopback control/telemetry socket.
 *
 * <p>The app is the client and the bridge is the server, because only the app-to-bridge file
 * direction is reliable: the app owns its external files dir, so the bridge can read the port
 * and token the app chose, while a bridge-written file there would be shell-owned and unreadable
 * by the app. Binding to 127.0.0.1 keeps the socket off the network, and a challenge–response over
 * the shared token ({@link BridgeAuth}) stops other local apps from driving the bridge without the
 * token ever crossing the socket.
 */
public final class EventServer implements Runnable {

    public interface Listener {
        void onReloadRequested();

        void onShutdownRequested();

        /** Runs one chain now and answers "<ran>	<total>	<actionResults>". */
        String onRunRequested(String payloadJson);

        default String onTestActionRequested(String payloadJson) { return "{}"; }

        /** Presses the Send button of the chat the app just opened; answers one outcome word. */
        String onPressSendRequested(String payloadJson);

        /** The app owns role discovery and its outgoing-invocation guard. */
        default boolean onShowAssistantRequested() { return false; }

        /** "Teach a setting" step; never logs the snapshots. */
        default String onTeachRequested(String step) { return "error"; }

        /** "Launch app shortcut" picker: one app's shortcuts as a JSON array. */
        default String onShortcutsRequested(String packageName) { return "unavailable"; }

        /** No gesture of [keyCode] runs for [ttlMs]; 0 ends it. The app renews it while it records or tests a pattern. */
        default String onHoldRequested(int keyCode, long ttlMs) { return "unsupported"; }

        /** No app trigger subscriber received a physical run; optionally wake display-only UI. */
        default void onFeedbackWakeRequested() { }
    }

    private static final char SEP = '\t';

    /**
     * Connections not yet logged in, at most, and how long each may take from accept to AUTH. Any local
     * app can connect without the token, so this, the line limits of {@link BridgeProtocol#readLine} and
     * catching every Throwable keep it from running the bridge out of threads or memory, which would kill
     * it with Sensitive apps' switches still off.
     */
    private static final int MAX_LOGINS = 8;
    private static final long LOGIN_NANOS = 5_000_000_000L;

    private final int port;
    private final String token;
    private final Listener listener;
    private final List<ClientConnection> clients = new CopyOnWriteArrayList<>();
    private final long startedAtMillis = System.currentTimeMillis();
    private final FeedbackMailbox feedback = new FeedbackMailbox();
    private final Object deliveryLock = new Object();
    // Socket writes and cold-service wakeups must never sit on the action executor.
    private final java.util.concurrent.ExecutorService reports = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "arda-bridge-reports");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running = true;
    private volatile ServerSocket serverSocket;
    private volatile String statusLine = "starting";

    public EventServer(int port, String token, Listener listener) {
        this.port = port;
        this.token = token;
        this.listener = listener;
    }

    public void setStatus(String status) {
        this.statusLine = sanitize(status);
    }

    public void stop() {
        running = false;
        ServerSocket socket = serverSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
                // Closing is what unblocks accept().
            }
        }
        for (ClientConnection client : clients) {
            client.close();
        }
        clients.clear();
        reports.shutdownNow();
    }

    /**
     * Binds before any other subsystem starts. A refused bind means another bridge already owns
     * the port, which is how a second launch detects and defers to the running instance.
     */
    public void bind() throws Exception {
        serverSocket = new ServerSocket(port, 4, InetAddress.getByName(BridgeProtocol.HOST));
        BridgeLog.i("Control socket listening on " + BridgeProtocol.HOST + ":" + port);
    }

    @Override
    public void run() {
        if (serverSocket == null) {
            throw new IllegalStateException("bind() must be called before run()");
        }
        while (running) {
            ClientConnection client = null;
            try {
                Socket socket = serverSocket.accept();
                client = new ClientConnection(socket);
                closeOldestLoginIfFull();
                clients.add(client);
                Thread thread = new Thread(client, "arda-bridge-client");
                thread.setDaemon(true);
                thread.start();
            } catch (Throwable e) {
                if (client != null) {
                    client.close();
                }
                if (running) {
                    BridgeLog.w("Control socket accept failed: " + e);
                }
            }
        }
    }

    public void broadcastKeyEvent(long timestamp, int keyCode, boolean down, boolean mapped, String source) {
        broadcast(BridgeProtocol.MSG_EVENT + SEP + timestamp + SEP + keyCode + SEP
                + (down ? "down" : "up") + SEP + (mapped ? 1 : 0) + SEP + sanitize(source));
    }

    public void broadcastTrigger(long timestamp, int keyCode, String pressType, String scriptId, boolean success,
            String actionResults) {
        broadcastTrigger(timestamp, keyCode, pressType, scriptId, success, actionResults, 0L);
    }

    public void broadcastTrigger(long timestamp, int keyCode, String pressType, String scriptId, boolean success,
            String actionResults, long runId) {
        broadcastTrigger(timestamp, keyCode, pressType, scriptId, success, actionResults, runId, false);
    }

    /** [held]: an "Only while held" press; the app puts back its own share on RELEASE. */
    public void broadcastTrigger(long timestamp, int keyCode, String pressType, String scriptId, boolean success,
            String actionResults, long runId, boolean held) {
        broadcastTrigger(timestamp, keyCode, pressType, scriptId, success, actionResults, runId, held, "", "");
    }

    /** [skipped], [decisions]: see {@link BridgeProtocol#MSG_TRIGGER}. */
    public void broadcastTrigger(long timestamp, int keyCode, String pressType, String scriptId, boolean success,
            String actionResults, long runId, boolean held, String skipped, String decisions) {
        reports.execute(() -> deliverRun(timestamp, keyCode, pressType, scriptId, success, actionResults, runId, false, held,
                skipped, decisions));
    }

    /** Display-only match; it never causes app-side actions or increments the trigger counter. */
    public void broadcastPending(long timestamp, int keyCode, String pressType, String scriptId,
            String actionTypes, long runId) {
        reports.execute(() -> deliverRun(timestamp, keyCode, pressType, scriptId, false, actionTypes, runId, true, false, "", ""));
    }

    private void deliverRun(long timestamp, int keyCode, String pressType, String scriptId, boolean success,
            String actionResults, long runId, boolean pending, boolean held, String skipped, String decisions) {
        String fields = "" + SEP + timestamp + SEP + keyCode + SEP + pressType
                + SEP + sanitize(scriptId) + SEP + (success ? 1 : 0) + SEP + sanitize(actionResults)
                + SEP + runId + SEP + (pending ? 1 : 0) + SEP + (held ? 1 : 0)
                // Sent only when there is something to say, so a plain run's line stays as it was.
                + (skipped.isEmpty() && decisions.isEmpty() ? "" : SEP + sanitize(skipped) + SEP + sanitize(decisions));
        boolean delivered = false;
        synchronized (deliveryLock) {
            feedback.clear();
            for (ClientConnection client : clients) {
                if (client.watching) delivered |= client.send((pending ? BridgeProtocol.MSG_FEEDBACK : BridgeProtocol.MSG_TRIGGER) + fields);
            }
            if (!delivered) {
                feedback.offer(BridgeProtocol.MSG_FEEDBACK + fields, monotonicMillis());
                for (ClientConnection client : clients) {
                    if (client.feedbackOnly && client.send(BridgeProtocol.MSG_FEEDBACK + fields)) {
                        feedback.clear();
                        delivered = true;
                        break;
                    }
                }
            }
        }
        if (!delivered) listener.onFeedbackWakeRequested();
    }

    private static long monotonicMillis() { return System.nanoTime() / 1_000_000L; }

    public void broadcastDevice(String path, String name) {
        broadcast(BridgeProtocol.MSG_DEVICE + SEP + sanitize(path) + SEP + sanitize(name));
    }

    /**
     * RELEASE keyCode: an "Only while held" long press was let go. On the reports queue, after the
     * press's TRIGGER. Not replayed: an app that missed it undoes when the bridge is gone (setAdvancedBridgeActive).
     */
    public void broadcastRelease(int keyCode) {
        String line = BridgeProtocol.MSG_RELEASE + SEP + keyCode;
        try {
            reports.execute(() -> {
                for (ClientConnection client : clients) {
                    if (client.watching) client.send(line);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // Shutting down: nobody left to tell.
        }
    }

    /** Live display only. Do not replay on reconnect or depend on delivery for mode changes. */
    public void broadcastMode(int mode) {
        for (ClientConnection client : clients) {
            if (client.watching) client.send(BridgeProtocol.MSG_MODE + SEP + mode);
        }
    }

    /** Live display only, like {@link #broadcastMode}; off the caller's thread, which may be holding a launch. */
    public void broadcastSensitive(String packageName, boolean steppedAside) {
        sendSensitive(packageName, steppedAside ? BridgeProtocol.SENSITIVE_ASIDE : BridgeProtocol.SENSITIVE_RESTORED);
    }

    /**
     * The bridge is about to turn wireless debugging off and end: the same line with "leaving",
     * after any line still queued, returning once it is flushed or [waitMs] passed.
     */
    public void broadcastSensitiveLeaving(String packageName, long waitMs) {
        java.util.concurrent.Future<?> sent = sendSensitive(packageName, BridgeProtocol.SENSITIVE_LEAVING);
        try {
            if (sent != null) sent.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception late) {
            // Display only: the bridge goes regardless.
        }
    }

    private java.util.concurrent.Future<?> sendSensitive(String packageName, String state) {
        String line = BridgeProtocol.MSG_SENSITIVE + SEP + sanitize(packageName) + SEP + state;
        try {
            return reports.submit(() -> {
                for (ClientConnection client : clients) {
                    if (client.watching) client.send(line);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            return null; // Shutting down: nobody left to tell.
        }
    }

    private void broadcast(String line) {
        for (ClientConnection client : clients) {
            client.send(line);
        }
    }

    /**
     * One connection still logging in goes, not the newcomer, so silent connections renewed every few
     * seconds cannot lock the app out: the oldest that has not yet been sent a CHALLENGE, else the
     * oldest. The app sends HELLO2 the moment it connects and AUTH one round trip later, so a flood of
     * connections that say nothing only pushes out its own, never a login under way.
     */
    private void closeOldestLoginIfFull() {
        int count = 0;
        ClientConnection oldest = null;
        ClientConnection silent = null;
        for (ClientConnection client : clients) {
            if (!client.authenticated) {
                if (oldest == null) oldest = client;
                if (silent == null && !client.challenged) silent = client;
                count++;
            }
        }
        if (count >= MAX_LOGINS) {
            (silent != null ? silent : oldest).close();
        }
    }

    private static String sanitize(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private final class ClientConnection implements Runnable {
        private final Socket socket;
        private volatile BufferedWriter writer;
        private volatile boolean authenticated;
        /** Sent a valid HELLO2 and got its CHALLENGE: a login under way. */
        private volatile boolean challenged;
        private volatile boolean watching;
        private volatile boolean feedbackOnly;

        ClientConnection(Socket socket) {
            this.socket = socket;
        }

        boolean send(String line) {
            BufferedWriter target = writer;
            if (target == null || !authenticated) {
                return false;
            }
            try {
                synchronized (this) {
                    target.write(line);
                    target.write('\n');
                    target.flush();
                }
                return true;
            } catch (Exception e) {
                close();
                return false;
            }
        }

        void close() {
            try {
                socket.close();
            } catch (Exception ignored) {
                // Already closing.
            }
            clients.remove(this);
        }

        @Override
        public void run() {
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(5_000); // Until logged in; a silent connection must not hold a thread.
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), Charset.forName("UTF-8")));
                writer = new BufferedWriter(
                        new OutputStreamWriter(socket.getOutputStream(), Charset.forName("UTF-8")));

                String clientEndpoint = BridgeAuth.endpoint(socket.getInetAddress(), socket.getPort());
                String clientNonce = null;
                String serverNonce = null;
                long loginDeadline = System.nanoTime() + LOGIN_NANOS;
                String line;
                while ((line = authenticated
                        ? BridgeProtocol.readLine(reader, BridgeProtocol.MAX_LINE)
                        : BridgeProtocol.readLine(reader, BridgeProtocol.MAX_LOGIN_LINE, loginDeadline)) != null) {
                    String[] parts = line.split("\t");
                    String command = parts[0];

                    // HELLO2 then AUTH, once each; anything else, including the old HELLO <token>, ends it.
                    if (!authenticated) {
                        if (serverNonce == null && BridgeProtocol.CMD_HELLO2.equals(command) && parts.length >= 2
                                && BridgeAuth.isNonce(parts[1])) {
                            clientNonce = parts[1];
                            serverNonce = BridgeAuth.newNonce();
                            writeDirect(BridgeProtocol.MSG_CHALLENGE + SEP + serverNonce + SEP
                                    + BridgeAuth.proof(token, BridgeAuth.ROLE_SERVER, clientEndpoint, clientNonce, serverNonce));
                            challenged = true;
                        } else if (serverNonce != null && BridgeProtocol.CMD_AUTH.equals(command) && parts.length >= 2
                                && BridgeAuth.matches(BridgeAuth.proof(
                                        token, BridgeAuth.ROLE_CLIENT, clientEndpoint, clientNonce, serverNonce), parts[1])) {
                            authenticated = true;
                            socket.setSoTimeout(0);
                            writeDirect(BridgeProtocol.MSG_OK + SEP + BridgeProtocol.VERSION + SEP
                                    + android.os.Process.myPid() + SEP + startedAtMillis + SEP + statusLine);
                        } else {
                            writeDirect(BridgeProtocol.MSG_ERROR + SEP + "unauthorized");
                            break;
                        }
                        continue;
                    }

                    if (BridgeProtocol.CMD_WATCH.equals(command)
                            || BridgeProtocol.CMD_WATCH_FEEDBACK.equals(command)) {
                        synchronized (deliveryLock) {
                            watching = BridgeProtocol.CMD_WATCH.equals(command);
                            feedbackOnly = !watching;
                            writeDirect(BridgeProtocol.MSG_OK + SEP + "watching");
                            String pending = feedback.peek(monotonicMillis());
                            if (pending != null && send(pending)) feedback.clear();
                        }
                    } else if (BridgeProtocol.CMD_PING.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_PONG + SEP + System.currentTimeMillis()
                                + SEP + statusLine);
                    } else if (BridgeProtocol.CMD_RELOAD.equals(command)) {
                        listener.onReloadRequested();
                        writeDirect(BridgeProtocol.MSG_OK + SEP + "reloaded");
                    } else if (BridgeProtocol.CMD_RUN.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + listener.onRunRequested(parts.length >= 2 ? parts[1] : ""));
                    } else if (BridgeProtocol.CMD_TEST_ACTION.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + listener.onTestActionRequested(parts.length >= 2 ? parts[1] : ""));
                    } else if (BridgeProtocol.CMD_PRESS_SEND.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + listener.onPressSendRequested(parts.length >= 2 ? parts[1] : ""));
                    } else if (BridgeProtocol.CMD_SHOW_ASSISTANT.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + (listener.onShowAssistantRequested() ? "1" : "0"));
                    } else if (BridgeProtocol.CMD_TEACH.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + listener.onTeachRequested(parts.length >= 2 ? parts[1] : ""));
                    } else if (BridgeProtocol.CMD_SHORTCUTS.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_OK + SEP
                                + listener.onShortcutsRequested(parts.length >= 2 ? parts[1] : ""));
                    } else if (BridgeProtocol.CMD_HOLD.equals(command)) {
                        int key = -1;
                        long ttl = 0L;
                        try {
                            if (parts.length >= 3) {
                                key = Integer.parseInt(parts[1]);
                                ttl = Long.parseLong(parts[2]);
                            }
                        } catch (NumberFormatException e) {
                            ttl = 0L;
                        }
                        writeDirect(BridgeProtocol.MSG_OK + SEP + listener.onHoldRequested(key, ttl));
                    } else if (BridgeProtocol.CMD_SHUTDOWN.equals(command)) {
                        writeDirect(BridgeProtocol.MSG_BYE);
                        listener.onShutdownRequested();
                        break;
                    } else {
                        writeDirect(BridgeProtocol.MSG_ERROR + SEP + "unknown-command");
                    }
                }
            } catch (Throwable e) {
                if (running) {
                    BridgeLog.w("Control client ended: " + e.getClass().getSimpleName());
                }
            } finally {
                close();
            }
        }

        private void writeDirect(String line) throws Exception {
            BufferedWriter target = writer;
            if (target == null) {
                return;
            }
            synchronized (this) {
                target.write(line);
                target.write('\n');
                target.flush();
            }
        }
    }
}
