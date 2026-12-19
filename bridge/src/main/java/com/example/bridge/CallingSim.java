package com.example.bridge;

import android.os.IBinder;
import java.lang.reflect.Method;

/**
 * set_calling_sim: the default SIM for outgoing calls, from the shell UID (MODIFY_PHONE_STATE),
 * through the subscription service's binder ({@code isub}). {@code setDefaultVoiceSubId} is what
 * the SIM settings page calls: on Android 14+ it updates its own state, Settings.Global, the
 * broadcast and Telecom's chosen outgoing account in one go. Never {@code service call isub <code>}
 * (the codes move every release) and never a direct {@code multi_sim_voice_call} write (it skips
 * the broadcast and Telecom). Methods are found by name, since their shapes vary by version.
 *
 * <p>The choice is a slot ("1", "2") or "ask", never a stored subId: subIds change when SIMs are
 * swapped. Success is reported only when {@code getDefaultVoiceSubId} reads back the target.
 */
final class CallingSim {

    static final String ASK = "ask";
    /** SubscriptionManager.INVALID_SUBSCRIPTION_ID: no default, so the phone asks every time. */
    static final int INVALID_SUB = -1;

    private CallingSim() {
    }

    static boolean apply(String sim) {
        Integer slot = slot(sim);
        if (slot == null) {
            BridgeLog.w("set_calling_sim: unknown choice");
            return false;
        }
        String label = slot < 0 ? ASK : "slot " + (slot + 1);
        try {
            Object isub = service("isub", "com.android.internal.telephony.ISub");
            int target = INVALID_SUB;
            if (slot >= 0) {
                target = firstSubId(call(isub, "getSubId", slot));
                if (target < 0) {
                    BridgeLog.w("set_calling_sim: no active SIM in " + label);
                    return false;
                }
            }
            try {
                call(isub, "setDefaultVoiceSubId", target);
            } catch (Throwable t) {
                if (slot >= 0) throw t;
                return askThroughTelecom(t);
            }
            Object readBack = call(isub, "getDefaultVoiceSubId");
            boolean ok = readBack instanceof Integer && confirmed(target, (Integer) readBack);
            BridgeLog.i("set_calling_sim: " + label + (ok ? " set" : " not confirmed by readback"));
            return ok;
        } catch (Throwable t) {
            BridgeLog.w("set_calling_sim: " + label + " failed (" + name(t) + ")");
            return false;
        }
    }

    /** "1" → slot 0, "2" → slot 1, "ask" → -1; null for anything else (fail, never guess). */
    static Integer slot(String sim) {
        if ("1".equals(sim)) return 0;
        if ("2".equals(sim)) return 1;
        if (ASK.equals(sim)) return -1;
        return null;
    }

    /**
     * The first usable subId in {@code ISub.getSubId}'s answer: int[] on most versions, int on
     * Android 14+. -1 when the slot has none (old versions answer negative dummies for an empty slot).
     */
    static int firstSubId(Object result) {
        if (result instanceof Integer) return usable((Integer) result) ? (Integer) result : INVALID_SUB;
        if (result instanceof int[]) {
            for (int id : (int[]) result) if (usable(id)) return id;
        }
        return INVALID_SUB;
    }

    /** Whether the readback is what was asked for; for "ask" any "no default" value counts. */
    static boolean confirmed(int target, int readBack) {
        return target < 0 ? readBack < 0 : target == readBack;
    }

    /** Excludes INVALID (-1) and DEFAULT_SUBSCRIPTION_ID (Integer.MAX_VALUE), which is never a real SIM. */
    private static boolean usable(int id) {
        return id >= 0 && id < Integer.MAX_VALUE - 1;
    }

    /** "Ask" fallback when isub refused -1: clear Telecom's chosen outgoing account, then read it back. */
    private static boolean askThroughTelecom(Throwable first) {
        try {
            Object telecom = service("telecom", "com.android.internal.telecom.ITelecomService");
            call(telecom, "setUserSelectedOutgoingPhoneAccount", (Object) null);
            Method get = method(telecom, "getUserSelectedOutgoingPhoneAccount", -1);
            Object handle = get.getParameterTypes().length == 0 ? get.invoke(telecom) : get.invoke(telecom, "com.android.shell");
            boolean ok = handle == null;
            BridgeLog.i("set_calling_sim: ask via telecom after isub " + name(first) + (ok ? " set" : " not confirmed by readback"));
            return ok;
        } catch (Throwable t) {
            BridgeLog.w("set_calling_sim: ask failed (isub " + name(first) + ", telecom " + name(t) + ")");
            return false;
        }
    }

    static Object call(Object target, String name, Object... args) throws Exception {
        return method(target, name, args.length).invoke(target, args);
    }

    /** The public method [name] taking [count] parameters (any count when -1); throws when there is none. */
    static Method method(Object target, String name, int count) throws NoSuchMethodException {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(name) && (count < 0 || m.getParameterTypes().length == count)) return m;
        }
        throw new NoSuchMethodException(name);
    }

    static Object service(String name, String iface) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (binder == null) throw new IllegalStateException("no " + name + " service");
        Object service = Class.forName(iface + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
        if (service == null) throw new IllegalStateException("no " + name + " service");
        return service;
    }

    static String name(Throwable t) {
        Throwable cause = t.getCause() != null ? t.getCause() : t;
        return cause.getClass().getSimpleName();
    }
}
