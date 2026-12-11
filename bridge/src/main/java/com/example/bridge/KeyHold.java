package com.example.bridge;

/**
 * The HOLD lease ({@link BridgeProtocol#CMD_HOLD}): one key on which no gesture runs until a deadline,
 * at most {@link BridgeProtocol#MAX_HOLD_MS} ahead, so a dead app's hold lapses on its own. Times are
 * the caller's clock (elapsedRealtime in the bridge).
 */
public final class KeyHold {
    private int key;
    private long until;

    /** [ttlMs] of 0 or less ends it. */
    public synchronized void set(int keyCode, long ttlMs, long now) {
        key = keyCode;
        until = ttlMs <= 0 ? 0L : now + Math.min(ttlMs, BridgeProtocol.MAX_HOLD_MS);
    }

    public synchronized boolean holds(int keyCode, long now) {
        return keyCode == key && now < until;
    }
}
