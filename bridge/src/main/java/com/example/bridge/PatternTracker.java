package com.example.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Press resolution for a key that has a "Your own pattern" or "Multi press" shortcut (a multi press
 * is a count-only {@link PressPattern#multi}: N presses each shorter than the long-press threshold,
 * each pause within the double-press window, so it waits and fires like any pattern). Keys without one keep
 * {@link PressTimingMachine} / KeyPressScheduler unchanged. Used directly by both the app
 * (KeyGestureFeed) and the detached bridge (BridgeMain), like {@link ChordTracker}, so the two can
 * never resolve one press sequence differently. Pure: the caller passes event times and calls
 * {@link #onTimer} at the returned deadline; gestures come back as data, never as callbacks.
 *
 * <p>On such a key every press of a sequence is kept. A built-in gesture is complete as before
 * (Single on a short release, Double on a second down within the window, Long once held past the
 * threshold), but it fires only when no pattern that could still extend the sequence is alive; it
 * then fires the moment the last one dies. So a single press waits only until the pattern's second
 * press can no longer start, a double press only until its third can no longer start. A complete
 * pattern fires on its last release, before any built-in gesture of the same sequence. A sequence
 * that dies with nothing complete fires nothing and reports its presses as {@link Result#dropped}.
 *
 * <p>A press that starts while the sequence could still go on joins it, even sooner than a pattern
 * allows: two presses that close are never a Single press. And a press that starts right after a
 * sequence died (within the longest pause any pattern on the key allows) belongs to that failed try:
 * it runs nothing and is dropped too, so the last hold of a missed "tap · tap · hold" is never a Long
 * press (KeySnap 1.4.1, the 2026-12-07 shoot).
 * Patterns are single-key; chords never reach this.
 */
public final class PatternTracker {

    public static final long NONE = Long.MAX_VALUE;
    public static final String PRESS_PATTERN = BridgeConfig.PRESS_PATTERN;

    /** What one key resolves against; captured at a sequence's first down. */
    public static final class Setup {
        public final boolean hasDouble;
        public final long doubleWindowMs;
        public final long longThresholdMs;
        public final List<PressPattern> patterns;

        public Setup(boolean hasDouble, long doubleWindowMs, long longThresholdMs, List<PressPattern> patterns) {
            this.hasDouble = hasDouble;
            this.doubleWindowMs = doubleWindowMs;
            this.longThresholdMs = longThresholdMs;
            this.patterns = patterns;
        }
    }

    /**
     * A resolved gesture: one of the BridgeConfig.PRESS_* types; [pattern] only for PATTERN and
     * MULTI_PRESS (a {@link PressPattern#multi}, whose presses() is the count).
     */
    public static final class Gesture {
        public final String pressType;
        public final PressPattern pattern;

        Gesture(String pressType, PressPattern pattern) {
            this.pressType = pressType;
            this.pattern = pattern;
        }

        static Gesture of(PressPattern pattern) {
            return new Gesture(pattern.isMulti() ? BridgeConfig.PRESS_MULTI : PRESS_PATTERN, pattern);
        }

        @Override
        public String toString() {
            return pattern == null ? pressType : pressType + "(" + pattern + ")";
        }
    }

    public static final class Result {
        public final List<Gesture> fired;
        /** The press during which a Long press fired was released (or it fired after release): "Only while held" ends. */
        public final boolean longReleased;
        /** Call {@link #onTimer} at this time, or {@link #NONE}. */
        public final long deadline;
        /** No sequence is in progress on this key any more. */
        public final boolean idle;
        /** Presses of a sequence that ended with nothing fired: each is owed the key's own job (KeyPassThrough). */
        public final int dropped;

        Result(List<Gesture> fired, boolean longReleased, long deadline, boolean idle, int dropped) {
            this.fired = fired;
            this.longReleased = longReleased;
            this.deadline = deadline;
            this.idle = idle;
            this.dropped = dropped;
        }
    }

    private static final int LIVE = 0, DEAD = 1, COMPLETE = 2;

    private static final class Seq {
        final Setup setup;
        final long[] downs = new long[PressPattern.MAX_PRESSES + 1];
        final long[] ups = new long[PressPattern.MAX_PRESSES + 1];
        int count;
        /** Something fired while a press was down: swallow until it is up. */
        boolean consumed;
        boolean longFired;
        /** Ended with nothing: a press that starts within {@link #tailEnd} joins it and is dropped. */
        boolean dead;
        long lastT = Long.MIN_VALUE;

        Seq(Setup setup) {
            this.setup = setup;
        }

        boolean held() {
            return count > 0 && ups[count - 1] < 0;
        }
    }

    private final Map<Integer, Seq> seqs = new HashMap<>();
    /** Per call: set when a Long press ends with this event or step. */
    private boolean longReleased;
    /** Per call: presses of sequences that ended with nothing fired. */
    private int dropped;

    public synchronized Result onEvent(int key, boolean down, long t, Setup setup) {
        List<Gesture> fired = new ArrayList<>();
        longReleased = false;
        dropped = 0;
        advance(key, t, fired);
        Seq s = seqs.get(key);
        if (down) {
            if (s != null && s.held()) return result(key, fired); // A second source's copy.
            if (s != null && s.dead) {
                if (t <= tailEnd(s)) {
                    // Part of the try that just failed: swallowed and given back, never a fresh press.
                    s.count = 1;
                    s.downs[0] = t;
                    s.ups[0] = -1;
                    dropped++;
                    s.lastT = t;
                    return result(key, fired);
                }
                seqs.remove(key);
                s = null;
            }
            if (s != null && !continues(s, t)) {
                flush(key, s, t, fired);
                s = null;
            }
            if (s == null) {
                s = new Seq(setup);
                seqs.put(key, s);
            }
            if (s.count >= PressPattern.MAX_PRESSES + 1) return result(key, fired);
            s.downs[s.count] = t;
            s.ups[s.count] = -1;
            s.count++;
            evaluate(key, s, t, fired);
        } else {
            if (s == null || !s.held()) return result(key, fired);
            s.ups[s.count - 1] = t;
            if (s.dead) {
                s.lastT = t;
            } else if (s.consumed) {
                longReleased = s.longFired;
                seqs.remove(key);
            } else {
                evaluate(key, s, t, fired);
            }
        }
        return result(key, fired);
    }

    public synchronized Result onTimer(int key, long t) {
        List<Gesture> fired = new ArrayList<>();
        longReleased = false;
        dropped = 0;
        Seq s = seqs.get(key);
        if (s != null && t >= s.lastT) advance(key, t, fired);
        return result(key, fired);
    }

    public synchronized boolean isHeld(int key) {
        Seq s = seqs.get(key);
        return s != null && s.held();
    }

    /** Drops a key's sequence, e.g. when it joined a chord. Mirrors PressTimingMachine.cancel. */
    public synchronized void cancel(int key) {
        seqs.remove(key);
    }

    public synchronized void reset() {
        seqs.clear();
    }

    private Result result(int key, List<Gesture> fired) {
        Seq s = seqs.get(key);
        long next = s == null ? NONE : deadline(s, s.lastT);
        return new Result(Collections.unmodifiableList(fired), longReleased, next, s == null, dropped);
    }

    /** Runs every step that fell due before [t], in order. */
    private void advance(int key, long t, List<Gesture> fired) {
        Seq s = seqs.get(key);
        while (s != null) {
            long due = deadline(s, s.lastT);
            if (due == NONE || due > t) return;
            evaluate(key, s, due, fired);
            s = seqs.get(key);
        }
    }

    private void evaluate(int key, Seq s, long t, List<Gesture> fired) {
        s.lastT = t;
        if (s.dead) {
            if (!s.held() && t > tailEnd(s)) seqs.remove(key);
            return;
        }
        if (s.consumed) return;
        List<PressPattern> complete = new ArrayList<>();
        boolean live = false;
        for (PressPattern p : s.setup.patterns) {
            int status = status(p, s, t);
            if (status == COMPLETE) complete.add(p);
            if (status == LIVE) live = true;
        }
        if (!complete.isEmpty() && !live) {
            for (PressPattern p : complete) fired.add(Gesture.of(p));
            seqs.remove(key);
            return;
        }
        String builtin = builtin(s, t);
        if (builtin != null) {
            boolean blocked = live || !complete.isEmpty()
                    || (BridgeConfig.PRESS_SINGLE.equals(builtin) && secondPressPending(s, t));
            if (!blocked) fire(key, s, builtin, fired);
            return;
        }
        // Nothing complete. Only a first press still held can become a built-in gesture.
        if (!live && complete.isEmpty() && !(s.count == 1 && s.held())) {
            dropped += s.count;
            s.dead = true;
        }
    }

    private void fire(int key, Seq s, String pressType, List<Gesture> fired) {
        fired.add(new Gesture(pressType, null));
        boolean isLong = BridgeConfig.PRESS_LONG.equals(pressType);
        if (s.held()) {
            s.consumed = true;
            s.longFired = isLong;
        } else {
            if (isLong) longReleased = true;
            seqs.remove(key);
        }
    }

    /** A new down at [t] cannot continue [s]: what is complete fires as if the sequence had timed out. */
    private void flush(int key, Seq s, long t, List<Gesture> fired) {
        List<PressPattern> complete = new ArrayList<>();
        for (PressPattern p : s.setup.patterns) {
            if (status(p, s, t) == COMPLETE) complete.add(p);
        }
        if (!complete.isEmpty()) {
            for (PressPattern p : complete) fired.add(Gesture.of(p));
            seqs.remove(key);
            return;
        }
        String builtin = builtin(s, t);
        if (builtin != null) fire(key, s, builtin, fired);
        else dropped += s.count;
        seqs.remove(key);
    }

    private static boolean continues(Seq s, long t) {
        if (s.consumed) return false;
        if (secondPressPending(s, t)) return true;
        int c = s.count;
        // Still on time for a longer pattern, even if sooner than it allows: the press joins this try.
        for (PressPattern p : s.setup.patterns) {
            if (c < p.presses() && status(p, s, t) == LIVE) return true;
        }
        return false;
    }

    /**
     * A down at [t] would be a second press, so a released quick first press is not a Single press yet:
     * within the double-press window when the key has one, and within any pattern's first pause
     * ({@link PressPattern#singlePressWaitMs}) whether or not this tap fit that pattern's first press.
     */
    private static boolean secondPressPending(Seq s, long t) {
        if (s.count != 1 || s.held() || s.ups[0] - s.downs[0] >= s.setup.longThresholdMs) return false;
        long gap = t - s.ups[0];
        if (s.setup.hasDouble && gap <= s.setup.doubleWindowMs) return true;
        for (PressPattern p : s.setup.patterns) {
            long wait = p.singlePressWaitMs(s.setup.longThresholdMs);
            if (wait > 0 && gap <= wait) return true;
        }
        return false;
    }

    /** Until when a down still belongs to dead [s]: its last release plus the longest pause any of its patterns allows. */
    private static long tailEnd(Seq s) {
        long tail = s.setup.hasDouble ? s.setup.doubleWindowMs : 0;
        for (PressPattern p : s.setup.patterns) {
            for (int i = 0; i < p.presses() - 1; i++) tail = Math.max(tail, p.gapMax(i));
        }
        return s.ups[s.count - 1] + tail;
    }

    /** The built-in gesture [s] is at [t], or null. Same rules as PressTimingMachine. */
    private static String builtin(Seq s, long t) {
        if (s.count == 1) {
            long held = (s.held() ? t : s.ups[0]) - s.downs[0];
            if (held >= s.setup.longThresholdMs) return BridgeConfig.PRESS_LONG;
            return s.held() ? null : BridgeConfig.PRESS_SINGLE;
        }
        if (s.count == 2 && s.setup.hasDouble
                && s.ups[0] - s.downs[0] < s.setup.longThresholdMs
                && s.downs[1] - s.ups[0] <= s.setup.doubleWindowMs) {
            return BridgeConfig.PRESS_DOUBLE;
        }
        return null;
    }

    private static int status(PressPattern p, Seq s, long t) {
        int c = s.count;
        if (c > p.presses()) return DEAD;
        for (int i = 0; i < c; i++) {
            if (i > 0 && !p.gapFits(i - 1, s.downs[i] - s.ups[i - 1])) return DEAD;
            if (s.ups[i] >= 0) {
                if (!p.pressFits(i, s.ups[i] - s.downs[i])) return DEAD;
            } else if (t - s.downs[i] > p.pressMax(i)) {
                return DEAD;
            }
        }
        if (s.held()) return LIVE;
        if (c == p.presses()) return COMPLETE;
        return t - s.ups[c - 1] > p.gapMax(c - 1) ? DEAD : LIVE;
    }

    /** The next moment [s] can change without an event, after [t]. */
    private static long deadline(Seq s, long t) {
        if (s.dead) return s.held() ? NONE : later(NONE, tailEnd(s) + 1, t);
        if (s.consumed) return NONE;
        long next = NONE;
        int c = s.count;
        int last = c - 1;
        for (PressPattern p : s.setup.patterns) {
            if (status(p, s, t) != LIVE) continue;
            next = later(next, s.held() ? s.downs[last] + p.pressMax(last) + 1 : s.ups[last] + p.gapMax(last) + 1, t);
        }
        if (c == 1 && s.held()) next = later(next, s.downs[0] + s.setup.longThresholdMs, t);
        if (s.count == 1 && !s.held() && s.ups[0] - s.downs[0] < s.setup.longThresholdMs) {
            if (s.setup.hasDouble) next = later(next, s.ups[0] + s.setup.doubleWindowMs + 1, t);
            for (PressPattern p : s.setup.patterns) {
                long wait = p.singlePressWaitMs(s.setup.longThresholdMs);
                if (wait > 0) next = later(next, s.ups[0] + wait + 1, t);
            }
        }
        return next;
    }

    /** The earlier of [next] and [at], counting [at] only when it is still ahead of [t]. */
    private static long later(long next, long at, long t) {
        return at > t ? Math.min(next, at) : next;
    }
}
