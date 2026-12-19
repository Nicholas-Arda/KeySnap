package com.example.bridge;

import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import java.lang.reflect.Method;

/**
 * Opens the default assistant the way a long-press of Home does, by asking the voice
 * interaction service for a session. The VOICE_COMMAND / ASSIST intents now land in the plain
 * Google app instead of the Gemini overlay. Hidden API, plain reflection; shell UID only.
 */
final class AssistantLauncher {
    // SHOW_WITH_ASSIST | SHOW_WITH_SCREENSHOT | SHOW_SOURCE_ASSIST_GESTURE
    static final int FLAGS = 7;
    static final String EXTRA_INVOCATION_TIME_MS = "invocation_time_ms";
    static final String EXTRA_OMNI_ENTRY_POINT = "omni.entry_point";
    static final int OMNI_ENTRY_POINT_CIRCLE_TO_SEARCH = 1;
    private static final String ATTRIBUTION_TAG = "keysnap";

    interface CircleToSearchExtras {
        void putLong(String key, long value);
        void putInt(String key, int value);
    }

    private AssistantLauncher() {
    }

    static boolean show() {
        try {
            return showWithBundle(new Bundle(), "Assistant");
        } catch (Throwable t) {
            BridgeLog.w("Assistant session unavailable: " + t.getClass().getName());
            return false;
        }
    }

    static boolean showCircleToSearch() {
        try {
            Bundle bundle = new Bundle();
            populateCircleToSearchExtras(new CircleToSearchExtras() {
                @Override public void putLong(String key, long value) { bundle.putLong(key, value); }
                @Override public void putInt(String key, int value) { bundle.putInt(key, value); }
            }, SystemClock.elapsedRealtime());
            return showWithBundle(bundle, "Circle to Search");
        } catch (Throwable t) {
            BridgeLog.w("Circle to Search session unavailable: " + t.getClass().getName());
            return false;
        }
    }

    static void populateCircleToSearchExtras(CircleToSearchExtras out, long elapsedRealtimeMs) {
        out.putLong(EXTRA_INVOCATION_TIME_MS, elapsedRealtimeMs);
        out.putInt(EXTRA_OMNI_ENTRY_POINT, OMNI_ENTRY_POINT_CIRCLE_TO_SEARCH);
    }

    private static boolean showWithBundle(Bundle bundle, String label) {
        try {
            // Read the current role at execution time, including while the app is dead. Never
            // invoke either KeySnap install's session: its assistant gesture would run a script.
            String active = ConstraintEvaluator.shell("settings", "get", "secure", "voice_interaction_service").trim();
            if (!canShow(active)) return false;
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "voiceinteraction");
            Object service = Class.forName("com.android.internal.app.IVoiceInteractionManagerService$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            return invokeShowSession(service, bundle, FLAGS);
        } catch (Throwable t) {
            BridgeLog.w(label + " session unavailable: " + t.getClass().getName());
        }
        return false;
    }

    static boolean invokeShowSession(Object service, Object bundle, int flags) throws Exception {
        for (Method m : service.getClass().getMethods()) {
            if (!m.getName().equals("showSessionFromSession")) {
                continue;
            }
            // Android 14+ takes an attribution tag as a fourth parameter.
            Object result = m.getParameterTypes().length == 4
                    ? m.invoke(service, null, bundle, flags, ATTRIBUTION_TAG)
                    : m.invoke(service, null, bundle, flags);
            return Boolean.TRUE.equals(result);
        }
        return false;
    }

    static boolean canShow(String component) {
        if (component == null) return false;
        int slash = component.indexOf('/');
        return slash > 0 && slash < component.length() - 1
                && !component.substring(slash + 1).equals("com.example.assistant.KeySnapVoiceService");
    }
}
