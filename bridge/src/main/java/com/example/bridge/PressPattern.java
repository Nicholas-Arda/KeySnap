package com.example.bridge;

import java.util.Arrays;

/**
 * "Your own pattern": a recorded rhythm on one key, as press and gap durations, and how exact a
 * repeat must be. The one definition both sides use: the app persists, shares and draws it, the
 * bridge config carries it, and {@link PatternTracker} matches it, so a pattern recorded in the app
 * can never match differently in Advanced Mode.
 *
 * <p>Wire form ({@link #encode}): {@code "press,gap,press,...,press;exactness"}, e.g.
 * {@code "90,160,470,190,90;normal"}.
 */
public final class PressPattern {
    public static final int MAX_PRESSES = 10;
    /** Longest press or gap a pattern may hold; a recording keeps nothing longer. */
    public static final long MAX_SPAN_MS = 10_000L;

    public static final String LOOSE = "loose";
    public static final String NORMAL = "normal";
    public static final String EXACT = "exact";
    /**
     * "Multi press": a count, not a rhythm. Never written anywhere ({@link #of} refuses it): the
     * trigger keeps only its count and each side builds the pattern from the key's timing.
     */
    static final String MULTI = "multi";

    /** The counts the "Multi press" press type offers. */
    public static final int MULTI_MIN = 3;
    public static final int MULTI_MAX = 5;

    /** Press, gap, press, ..., press: always an odd count, presses at even indices. */
    private final long[] timings;
    public final String exactness;

    private PressPattern(long[] timings, String exactness) {
        this.timings = timings;
        this.exactness = exactness;
    }

    /** Null when [timings] is not 1..10 presses of 1..[MAX_SPAN_MS] ms, or [exactness] is not a level. */
    public static PressPattern of(long[] timings, String exactness) {
        if (timings == null || timings.length % 2 == 0 || timings.length > MAX_PRESSES * 2 - 1) return null;
        if (!LOOSE.equals(exactness) && !NORMAL.equals(exactness) && !EXACT.equals(exactness)) return null;
        for (long t : timings) {
            if (t < 1 || t > MAX_SPAN_MS) return null;
        }
        return new PressPattern(timings.clone(), exactness);
    }

    /** From recorded downs and ups (same clock, ups[i] after downs[i]); null when that is no pattern. */
    /**
     * "Multi press" (and Double press, as two): [presses] quick presses, rhythm ignored. Each press is
     * shorter than the long-press threshold and each pause within the double-press window, the same
     * edges PressTimingMachine uses, so {@link PatternTracker} matches it like any pattern. Built per
     * key from its timing; null when [presses] is not 2..{@link #MAX_PRESSES}.
     */
    public static PressPattern multi(int presses, long doubleWindowMs, long longThresholdMs) {
        if (presses < 2 || presses > MAX_PRESSES) return null;
        long[] timings = new long[presses * 2 - 1];
        for (int i = 0; i < timings.length; i++) {
            timings[i] = i % 2 == 0 ? Math.max(1, longThresholdMs - 1) : Math.max(1, doubleWindowMs);
        }
        return new PressPattern(timings, MULTI);
    }

    /** A {@link #multi} count, not a recorded rhythm. */
    public boolean isMulti() {
        return MULTI.equals(exactness);
    }

    public static PressPattern fromPresses(long[] downs, long[] ups, String exactness) {
        if (downs == null || ups == null || downs.length != ups.length || downs.length == 0) return null;
        long[] timings = new long[downs.length * 2 - 1];
        for (int i = 0; i < downs.length; i++) {
            timings[i * 2] = Math.max(1, Math.min(MAX_SPAN_MS, ups[i] - downs[i]));
            if (i > 0) timings[i * 2 - 1] = Math.max(1, Math.min(MAX_SPAN_MS, downs[i] - ups[i - 1]));
        }
        return of(timings, exactness);
    }

    public static PressPattern parse(String encoded) {
        if (encoded == null) return null;
        int split = encoded.indexOf(';');
        if (split <= 0) return null;
        String[] parts = encoded.substring(0, split).split(",");
        if (parts.length > MAX_PRESSES * 2 - 1) return null;
        long[] timings = new long[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) timings[i] = Long.parseLong(parts[i].trim());
        } catch (NumberFormatException e) {
            return null;
        }
        return of(timings, encoded.substring(split + 1).trim());
    }

    public String encode() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < timings.length; i++) {
            if (i > 0) out.append(',');
            out.append(timings[i]);
        }
        return out.append(';').append(exactness).toString();
    }

    public PressPattern withExactness(String level) {
        PressPattern changed = of(timings, level);
        return changed == null ? this : changed;
    }

    public long[] timings() {
        return timings.clone();
    }

    public int presses() {
        return (timings.length + 1) / 2;
    }

    public long press(int i) {
        return timings[i * 2];
    }

    /** The pause after press [i], before press i + 1. */
    public long gap(int i) {
        return timings[i * 2 + 1];
    }

    /** First down to last up. */
    public long totalMs() {
        long sum = 0;
        for (long t : timings) sum += t;
        return sum;
    }

    // ---- How far a repeat may stray ----

    /** Half-width of the band around [ms]: a share of it, never under a floor, so a quick tap still has room. */
    public static long slack(long ms, String exactness) {
        double ratio;
        long floor;
        if (LOOSE.equals(exactness)) {
            ratio = .6;
            floor = 180;
        } else if (EXACT.equals(exactness)) {
            ratio = .25;
            floor = 70;
        } else {
            ratio = .4;
            floor = 120;
        }
        return Math.max(floor, Math.round(ms * ratio));
    }

    // A multi press keeps its limits as its timings: any press up to the long-press threshold, any
    // pause up to the double-press window.

    public long pressMin(int i) {
        return isMulti() ? 0 : Math.max(0, press(i) - slack(press(i), exactness));
    }

    public long pressMax(int i) {
        return isMulti() ? press(i) : press(i) + slack(press(i), exactness);
    }

    public long gapMin(int i) {
        return isMulti() ? 0 : Math.max(0, gap(i) - slack(gap(i), exactness));
    }

    public long gapMax(int i) {
        return isMulti() ? gap(i) : gap(i) + slack(gap(i), exactness);
    }

    public boolean pressFits(int i, long ms) {
        return ms >= pressMin(i) && ms <= pressMax(i);
    }

    public boolean gapFits(int i, long ms) {
        return ms >= gapMin(i) && ms <= gapMax(i);
    }

    /** Whether a whole repeat, as recorded downs and ups, matches. */
    public boolean matches(long[] downs, long[] ups) {
        if (downs.length != presses() || ups.length != presses()) return false;
        for (int i = 0; i < downs.length; i++) {
            if (!pressFits(i, ups[i] - downs[i])) return false;
            if (i > 0 && !gapFits(i - 1, downs[i] - ups[i - 1])) return false;
        }
        return true;
    }

    /**
     * Whether one run of presses could match both this and [other]: the same count, and every press
     * and every pause inside both bands. The matcher then fires both, so the editor warns.
     */
    public boolean confusableWith(PressPattern other) {
        if (other == null || other.presses() != presses()) return false;
        for (int i = 0; i < presses(); i++) {
            if (Math.max(pressMin(i), other.pressMin(i)) > Math.min(pressMax(i), other.pressMax(i))) return false;
            if (i > 0 && Math.max(gapMin(i - 1), other.gapMin(i - 1)) > Math.min(gapMax(i - 1), other.gapMax(i - 1))) return false;
        }
        return true;
    }

    // ---- Against the three built-in press types ----

    /**
     * The built-in press type this pattern is no different from, or null. One press is a Single or
     * a Long press; two quick taps within the double-press window are a Double press. The editor
     * refuses such a pattern ("Same as Double press").
     */
    public String sameAs(long doubleWindowMs, long longThresholdMs) {
        if (presses() == 1) return press(0) >= longThresholdMs ? BridgeConfig.PRESS_LONG : BridgeConfig.PRESS_SINGLE;
        if (presses() == 2 && press(0) < longThresholdMs && press(1) < longThresholdMs && gap(0) <= doubleWindowMs) {
            return BridgeConfig.PRESS_DOUBLE;
        }
        return null;
    }

    /**
     * How long after its release a single press on the same key now waits: until this pattern's
     * second press can no longer start (council rule, 2026-12-03), not the whole pattern. Zero
     * when a quick tap can never be this pattern's first press.
     */
    public long singlePressWaitMs(long longThresholdMs) {
        if (presses() < 2 || pressMin(0) >= longThresholdMs) return 0;
        return gapMax(0);
    }

    /**
     * How long after its second release a double press on the same key now waits: until this
     * pattern's third press can no longer start (PatternTracker holds it while the pattern lives).
     * Zero when a double press can never be how this pattern starts, or the pattern ends there.
     */
    public long doublePressWaitMs(long doubleWindowMs, long longThresholdMs) {
        if (presses() < 3 || pressMin(0) >= longThresholdMs || pressMin(1) >= longThresholdMs || gapMin(0) > doubleWindowMs) return 0;
        return gapMax(1);
    }

    /**
     * How long a key held down on the same key now takes to count as a long press: until the press
     * can no longer be this pattern's first one (it fires just after). The key's own threshold when
     * this pattern's first press never lasts that long.
     */
    public long longPressWaitMs(long longThresholdMs) {
        return Math.max(longThresholdMs, pressMax(0));
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof PressPattern)) return false;
        PressPattern p = (PressPattern) o;
        return Arrays.equals(timings, p.timings) && exactness.equals(p.exactness);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(timings) + exactness.hashCode();
    }

    @Override
    public String toString() {
        return encode();
    }
}
