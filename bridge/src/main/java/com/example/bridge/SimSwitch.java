package com.example.bridge;

import java.lang.reflect.Method;
import java.util.List;

/**
 * toggle_sim: turns the SIM in a slot on or off, from the shell UID (MODIFY_PHONE_STATE), through
 * {@code ISub.setUiccApplicationsEnabled}, the call behind the SIM page's switch for a physical SIM.
 * A SIM switched off this way stays in the available list but loses its slot index, so it is found
 * by slot or else by the card in that slot (see {@link #find}). The same call is made for an eSIM
 * (not checked on a device yet); some phones refuse it for a physical SIM.
 *
 * <p>The choice is a slot ("1", "2") and a state ("on", "off", absent or "toggle"). Success is
 * reported only when the subscription reads back the asked state.
 */
final class SimSwitch {

    private SimSwitch() {
    }

    static boolean apply(String sim, String state) {
        Integer slot = CallingSim.slot(sim);
        if (slot == null || slot < 0) {
            BridgeLog.w("toggle_sim: unknown SIM");
            return false;
        }
        String label = "slot " + (slot + 1);
        try {
            Object isub = CallingSim.service("isub", "com.android.internal.telephony.ISub");
            Object info = find(isub, slot);
            if (info == null) {
                BridgeLog.w("toggle_sim: no SIM in " + label);
                return false;
            }
            boolean on = enabled(info);
            boolean target = target(state, on);
            if (target != on) {
                int subId = (Integer) get(info, "getSubscriptionId");
                CallingSim.call(isub, "setUiccApplicationsEnabled", target, subId);
            }
            Object after = find(isub, slot);
            boolean ok = after != null && enabled(after) == target;
            BridgeLog.i("toggle_sim: " + label + (target ? " on" : " off") + (ok ? "" : " not confirmed by readback"));
            return ok;
        } catch (Throwable t) {
            BridgeLog.w("toggle_sim: " + label + " failed (" + CallingSim.name(t) + ")");
            return false;
        }
    }

    /** "on" / "off" as asked; anything else flips [on]. */
    static boolean target(String state, boolean on) {
        if ("on".equals(state)) return true;
        if ("off".equals(state)) return false;
        return !on;
    }

    /**
     * The subscription in [slot], from {@code getAvailableSubscriptionInfoList(callingPackage, ...)}.
     * A switched-off SIM loses its slot index (-1) but keeps its card id, so then it is the one on
     * the card in that slot ({@code ITelephony.getUiccCardsInfo}); its card string is no help, it
     * reads 20 digits where the slot's reads 19 (PLG110 2026-12-05).
     */
    private static Object find(Object isub, int slot) throws Exception {
        List<?> infos = (List<?>) invokeWithPackage(isub, "getAvailableSubscriptionInfoList");
        if (infos == null) return null;
        for (Object info : infos) {
            if ((Integer) get(info, "getSimSlotIndex") == slot) return info;
        }
        Integer card = cardInSlot(slot);
        if (card == null) return null;
        Object match = null;
        for (Object info : infos) {
            if (!card.equals(get(info, "getCardId"))) continue;
            // An eSIM's profiles share one card: the switched-off one is meant.
            if (!enabled(info)) return info;
            if (match == null) match = info;
        }
        return match;
    }

    /** The card id of the card in physical slot [slot], or null when it is empty or there is no answer. */
    private static Integer cardInSlot(int slot) {
        try {
            Object telephony = CallingSim.service("phone", "com.android.internal.telephony.ITelephony");
            List<?> cards = (List<?>) invokeWithPackage(telephony, "getUiccCardsInfo");
            if (cards == null) return null;
            for (Object card : cards) {
                int id = (Integer) get(card, "getCardId");
                // An empty slot reads a negative id (-2 on the PLG110).
                if (id >= 0 && (Integer) get(card, "getPhysicalSlotIndex") == slot) return id;
            }
            return null;
        } catch (Throwable t) {
            BridgeLog.w("toggle_sim: no card info (" + CallingSim.name(t) + ")");
            return null;
        }
    }

    /** [name] with the calling package first and nulls for any later parameter (their shapes vary by version). */
    private static Object invokeWithPackage(Object target, String name) throws Exception {
        Method method = CallingSim.method(target, name, -1);
        Object[] args = new Object[method.getParameterTypes().length];
        if (args.length > 0) args[0] = "com.android.shell";
        return method.invoke(target, args);
    }

    private static Object get(Object target, String getter) throws Exception {
        return target.getClass().getMethod(getter).invoke(target);
    }

    private static boolean enabled(Object info) throws Exception {
        return (Boolean) get(info, "areUiccApplicationsEnabled");
    }
}
