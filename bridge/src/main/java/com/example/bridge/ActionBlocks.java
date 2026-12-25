package com.example.bridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * If / Otherwise and Repeat blocks inside a shortcut's flat action list. A block is a pair of
 * marker actions around its steps ({@code if_begin} [{@code if_else}] {@code if_end},
 * {@code repeat_begin} {@code repeat_end}), so storage, sharing and the bridge config stay one
 * linear list. Shared by the app and the bridge: both validate with {@link #problem} and walk with
 * {@link Walk}, so a key recorded by the app runs the same steps, in the same order, on the bridge.
 *
 * <p>An {@code if_begin} carries its condition in the action's own conditions ("Only if" fields);
 * a {@code repeat_begin} its count in the {@code count} param. Markers never run as actions.
 *
 * <p>A list that is not well formed (a stray marker from an old or damaged store) still walks: a
 * marker that closes nothing, opens a block that never closes, or nests deeper than
 * {@link #MAX_DEPTH}, is skipped as a no-op. Save and import refuse such lists ({@link #problem}).
 * Runs inside Repeats stop at {@link #MAX_RUNS}, whatever the list.
 */
public final class ActionBlocks {
    private ActionBlocks() {}

    public static final String IF_BEGIN = "if_begin";
    public static final String IF_ELSE = "if_else";
    public static final String IF_END = "if_end";
    public static final String REPEAT_BEGIN = "repeat_begin";
    public static final String REPEAT_END = "repeat_end";

    /** Blocks inside blocks, counting the outermost: an If inside a Repeat inside an If is 3. */
    public static final int MAX_DEPTH = 3;
    public static final int MIN_REPEAT = 2;
    public static final int MAX_REPEAT = 20;
    /**
     * The most step runs inside Repeat blocks per trigger, a {@code repeat_previous} counting its
     * count and an If its check: nested Repeats multiply fast (20 x 20 x 20) and would hold the
     * bridge's action queue for minutes. {@link #problem} refuses more; {@link Walk} stops there.
     */
    public static final int MAX_RUNS = 100;

    /** Why {@link #problem} refused a list. */
    public static final String UNBALANCED = "unbalanced";
    public static final String TOO_DEEP = "too_deep";
    public static final String REPEAT_COUNT = "repeat_count";
    public static final String NO_CONDITION = "no_condition";
    public static final String TOO_MANY_RUNS = "too_many_runs";

    public static boolean isMarker(String type) {
        return IF_BEGIN.equals(type) || IF_ELSE.equals(type) || IF_END.equals(type)
                || REPEAT_BEGIN.equals(type) || REPEAT_END.equals(type);
    }

    public static <T> boolean hasMarkers(List<T> actions, Function<T, String> typeOf) {
        for (T action : actions) {
            if (isMarker(typeOf.apply(action))) return true;
        }
        return false;
    }

    /**
     * Null when every block is balanced, at most {@link #MAX_DEPTH} deep, each If has a condition
     * and at most one Otherwise, each Repeat a count of {@link #MIN_REPEAT}..{@link #MAX_REPEAT}, and
     * Repeats run at most {@link #MAX_RUNS} steps ({@link #totalRuns}); otherwise one of
     * {@link #UNBALANCED}, {@link #TOO_DEEP}, {@link #REPEAT_COUNT}, {@link #NO_CONDITION}, {@link #TOO_MANY_RUNS}.
     */
    public static <T> String problem(List<T> actions, Function<T, String> typeOf, Function<T, String> countOf,
            Predicate<T> hasCondition) {
        Deque<String> open = new ArrayDeque<>();
        Deque<Boolean> sawElse = new ArrayDeque<>();
        for (T action : actions) {
            String type = typeOf.apply(action);
            if (IF_BEGIN.equals(type) || REPEAT_BEGIN.equals(type)) {
                if (open.size() >= MAX_DEPTH) return TOO_DEEP;
                if (IF_BEGIN.equals(type) && !hasCondition.test(action)) return NO_CONDITION;
                if (REPEAT_BEGIN.equals(type)) {
                    Integer count = parseInt(countOf.apply(action));
                    if (count == null || count < MIN_REPEAT || count > MAX_REPEAT) return REPEAT_COUNT;
                }
                open.push(type);
                sawElse.push(false);
            } else if (IF_ELSE.equals(type)) {
                if (!IF_BEGIN.equals(open.peek()) || sawElse.peek()) return UNBALANCED;
                sawElse.pop();
                sawElse.push(true);
            } else if (IF_END.equals(type) || REPEAT_END.equals(type)) {
                String opener = IF_END.equals(type) ? IF_BEGIN : REPEAT_BEGIN;
                if (!opener.equals(open.peek())) return UNBALANCED;
                open.pop();
                sawElse.pop();
            }
        }
        if (!open.isEmpty()) return UNBALANCED;
        return totalRuns(actions, typeOf, countOf) > MAX_RUNS ? TOO_MANY_RUNS : null;
    }

    /**
     * The most runs inside Repeat blocks, as {@link #MAX_RUNS} counts them: each step (and each If's
     * check) times its enclosing Repeat counts, a {@code repeat_previous} also times its own count.
     * Both branches of an If count. Steps outside every Repeat are not counted.
     */
    public static <T> int totalRuns(List<T> actions, Function<T, String> typeOf, Function<T, String> countOf) {
        int[] runs = maxRuns(actions, typeOf, countOf);
        long total = 0;
        for (int i = 0; i < actions.size(); i++) {
            String type = typeOf.apply(actions.get(i));
            if (runs[i] <= 1 || (isMarker(type) && !IF_BEGIN.equals(type))) continue;
            total += (long) runs[i] * cost(type, runCount(countOf.apply(actions.get(i))));
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /** What one run of [type] spends of {@link #MAX_RUNS}: a {@code repeat_previous} its [count]. */
    private static int cost(String type, int count) {
        return BridgeConfig.ACTION_REPEAT_PREVIOUS.equals(type) ? Math.max(1, count) : 1;
    }

    /**
     * [actions] without any block: markers go, and so does every step inside a closed block. For a
     * list that may not hold blocks at all (a held press's "When you let go", an automation's "When
     * it ends"): an old store that has them runs the same steps on the app and the bridge.
     */
    public static <T> List<T> outsideBlocks(List<T> actions, Function<T, String> typeOf) {
        List<String> types = typesOf(actions, typeOf);
        int[] depth = depths(types);
        List<T> out = new ArrayList<>(actions.size());
        for (int i = 0; i < actions.size(); i++) {
            if (depth[i] == 0 && !isMarker(types.get(i))) out.add(actions.get(i));
        }
        return out;
    }

    /**
     * True when [decisions] are exactly the If outcomes a walk of this list takes: each If reached
     * gets one and none is left over. A report read from another version of the list (another
     * Repeat count, another If) almost never fits, so the app evaluates its Ifs itself instead.
     */
    public static <T> boolean decisionsFit(List<T> actions, Function<T, String> typeOf, Function<T, String> countOf,
            List<Boolean> decisions) {
        Walk walk = Walk.of(actions, typeOf, countOf);
        int used = 0;
        for (int index = walk.next(); index >= 0; index = walk.next()) {
            if (!walk.isIf(index)) continue;
            if (used >= decisions.size()) return false;
            walk.decide(Boolean.TRUE.equals(decisions.get(used++)));
        }
        return used == decisions.size();
    }

    /**
     * How many blocks enclose each index (0 outside every block). A marker sits at its own block's
     * level: an {@code if_begin}, {@code if_else} and {@code if_end} all read the depth outside it.
     * Stray markers read like steps. For the editor's indent.
     */
    public static int[] depths(List<String> types) {
        Structure s = new Structure(types, null);
        int[] depth = new int[types.size()];
        int level = 0;
        for (int i = 0; i < types.size(); i++) {
            String type = types.get(i);
            boolean matched = s.partner[i] >= 0 || s.elseEnd[i] >= 0;
            if (matched && (IF_END.equals(type) || REPEAT_END.equals(type))) level--;
            depth[i] = matched && IF_ELSE.equals(type) ? level - 1 : level;
            if (matched && (IF_BEGIN.equals(type) || REPEAT_BEGIN.equals(type))) level++;
        }
        return depth;
    }

    /**
     * The most times each index can run: the product of its enclosing Repeat counts (an If may
     * still skip it). The bridge uses it to tell a run that would hold its queue.
     */
    public static <T> int[] maxRuns(List<T> actions, Function<T, String> typeOf, Function<T, String> countOf) {
        List<String> types = typesOf(actions, typeOf);
        Structure s = new Structure(types, countsOf(actions, countOf));
        int[] runs = new int[types.size()];
        int factor = 1;
        Deque<Integer> factors = new ArrayDeque<>();
        for (int i = 0; i < types.size(); i++) {
            String type = types.get(i);
            boolean matched = s.partner[i] >= 0;
            if (matched && REPEAT_END.equals(type)) factor = factors.pop();
            runs[i] = factor;
            if (matched && REPEAT_BEGIN.equals(type)) {
                factors.push(factor);
                factor *= s.count[i];
            }
        }
        return runs;
    }

    /**
     * Walks a list once: {@link #next()} hands out each step to run, in order, repeating Repeat
     * bodies and asking for each If's outcome with {@link #isIf} / {@link #decide}. Not thread safe.
     */
    public static final class Walk {
        private final List<String> types;
        private final Structure s;
        private final int[] remaining;
        private int pc;
        private int pendingIf = -1;
        /** Repeats the walk is inside, and what their runs have spent of {@link #MAX_RUNS}. */
        private int repeatDepth;
        private int spent;
        /** Spent: every step and If inside a Repeat is skipped, and no Repeat goes round again. */
        private boolean capped;

        public Walk(List<String> types, int[] counts) {
            this.types = types;
            this.s = new Structure(types, counts);
            this.remaining = new int[types.size()];
        }

        public static <T> Walk of(List<T> actions, Function<T, String> typeOf, Function<T, String> countOf) {
            return new Walk(typesOf(actions, typeOf), countsOf(actions, countOf));
        }

        /**
         * The next index to act on: a step to run, or an If ({@link #isIf}) whose outcome must be
         * given to {@link #decide} before the next call. -1 once the list is done.
         */
        public int next() {
            if (pendingIf >= 0) throw new IllegalStateException("decide() the If at " + pendingIf + " first");
            while (pc < types.size()) {
                int i = pc;
                String type = types.get(i);
                if (!isMarker(type)) {
                    pc++;
                    if (!spend(cost(type, s.count[i]))) continue;
                    return i;
                }
                if (s.partner[i] < 0 && s.elseEnd[i] < 0) {
                    pc++;
                    continue;
                }
                switch (type) {
                    case IF_BEGIN:
                        if (!spend(1)) {
                            pc = s.partner[i] + 1;
                            break;
                        }
                        pendingIf = i;
                        return i;
                    case IF_ELSE:
                        // Reached from the If's own steps: Otherwise is not for this run.
                        pc = s.elseEnd[i] + 1;
                        break;
                    case REPEAT_BEGIN:
                        remaining[i] = s.count[i];
                        repeatDepth++;
                        pc++;
                        break;
                    case REPEAT_END:
                        int begin = s.partner[i];
                        if (!capped && --remaining[begin] > 0) {
                            pc = begin + 1;
                        } else {
                            remaining[begin] = 0;
                            repeatDepth--;
                            pc = i + 1;
                        }
                        break;
                    default:
                        pc++;
                        break;
                }
            }
            return -1;
        }

        /** Inside a Repeat, takes [cost] of {@link #MAX_RUNS}; false (and capped from then on) when it does not fit. */
        private boolean spend(int cost) {
            if (repeatDepth == 0) return true;
            if (capped || spent + cost > MAX_RUNS) {
                capped = true;
                return false;
            }
            spent += cost;
            return true;
        }

        public boolean isIf(int index) {
            return index == pendingIf;
        }

        /** The If {@link #next()} returned held ([taken]) or not: its own steps, else its Otherwise, run. */
        public void decide(boolean taken) {
            int i = pendingIf;
            if (i < 0) throw new IllegalStateException("no If to decide");
            pendingIf = -1;
            if (taken) pc = i + 1;
            else if (s.elseOf[i] >= 0) pc = s.elseOf[i] + 1;
            else pc = s.partner[i] + 1;
        }
    }

    /** One '1' (taken) or '0' per If decided, in walk order; what the bridge reports for the app to follow. */
    public static String encodeDecisions(List<Boolean> decisions) {
        StringBuilder out = new StringBuilder(decisions.size());
        for (Boolean taken : decisions) out.append(Boolean.TRUE.equals(taken) ? '1' : '0');
        return out.toString();
    }

    /** Null when [field] is absent or not made of '0' and '1' only. */
    public static List<Boolean> decodeDecisions(String field) {
        if (field == null) return null;
        List<Boolean> out = new ArrayList<>(field.length());
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c != '0' && c != '1') return null;
            out.add(c == '1');
        }
        return out;
    }

    /** A Repeat's count as it runs: unreadable is once, anything else within 1..{@link #MAX_REPEAT}. */
    static int runCount(String value) {
        Integer count = parseInt(value);
        if (count == null) return 1;
        return Math.max(1, Math.min(MAX_REPEAT, count));
    }

    private static <T> List<String> typesOf(List<T> actions, Function<T, String> typeOf) {
        List<String> types = new ArrayList<>(actions.size());
        for (T action : actions) types.add(typeOf.apply(action));
        return types;
    }

    private static <T> int[] countsOf(List<T> actions, Function<T, String> countOf) {
        int[] counts = new int[actions.size()];
        for (int i = 0; i < actions.size(); i++) counts[i] = runCount(countOf.apply(actions.get(i)));
        return counts;
    }

    private static Integer parseInt(String value) {
        if (value == null) return null;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Matching markers, the deterministic repair included: a closer pairs only with the innermost
     * open block of its kind on top, a second Otherwise or one outside an If is stray, an opener
     * past {@link #MAX_DEPTH} is stray with its closer and Otherwise, and so is anything left open.
     */
    private static final class Structure {
        /** begin to end and end to begin; -1 for steps and strays. */
        final int[] partner;
        /** if_begin to its Otherwise, or -1. */
        final int[] elseOf;
        /** if_else to its If's end, or -1 (also for a stray Otherwise). */
        final int[] elseEnd;
        final int[] count;

        Structure(List<String> types, int[] counts) {
            int n = types.size();
            partner = new int[n];
            elseOf = new int[n];
            elseEnd = new int[n];
            count = counts != null ? counts : new int[n];
            java.util.Arrays.fill(partner, -1);
            java.util.Arrays.fill(elseOf, -1);
            java.util.Arrays.fill(elseEnd, -1);
            // Each open block: {begin index, 1 when it is too deep to count}.
            Deque<int[]> open = new ArrayDeque<>();
            int depth = 0;
            for (int i = 0; i < n; i++) {
                String type = types.get(i);
                if (IF_BEGIN.equals(type) || REPEAT_BEGIN.equals(type)) {
                    boolean tooDeep = depth >= MAX_DEPTH;
                    open.push(new int[] {i, tooDeep ? 1 : 0});
                    if (!tooDeep) depth++;
                } else if (IF_ELSE.equals(type)) {
                    int[] top = open.peek();
                    if (top != null && top[1] == 0 && IF_BEGIN.equals(types.get(top[0])) && elseOf[top[0]] < 0) {
                        elseOf[top[0]] = i;
                    }
                } else if (IF_END.equals(type) || REPEAT_END.equals(type)) {
                    String opener = IF_END.equals(type) ? IF_BEGIN : REPEAT_BEGIN;
                    int[] top = open.peek();
                    if (top == null || !opener.equals(types.get(top[0]))) continue;
                    open.pop();
                    if (top[1] == 1) continue;
                    depth--;
                    partner[top[0]] = i;
                    partner[i] = top[0];
                    if (elseOf[top[0]] >= 0) elseEnd[elseOf[top[0]]] = i;
                }
            }
            // Left open: stray, Otherwise included.
            for (int[] top : open) elseOf[top[0]] = -1;
        }
    }
}
