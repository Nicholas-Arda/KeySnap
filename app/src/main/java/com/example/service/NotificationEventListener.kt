package com.example.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import android.util.Log
import com.example.data.ScriptConstraintCatalog
import com.example.data.ScriptRepository

/**
 * Notification access serves the "Notification received" and "Notification waiting" conditions
 * and the "Reply to notification", "Toggle shuffle" and "Toggle repeat" actions. "Notification waiting" looks only at which app posted
 * each notification in the shade and whether it is ongoing or silent, never at its content. If already granted, CapsuleActionStateReader also uses it to read media playback
 * state through MediaSessionManager, without reading media metadata. A notification's text
 * is read only for an app some condition names,
 * matched in memory and dropped; [NotificationMatches] keeps the time and system key of a match,
 * nothing of its content.
 * Nothing here may log a title, text, sender, chat or reply.
 */
class NotificationEventListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
        HardwareKeyTriggerCoordinator.reevaluateAutomations()
    }

    override fun onListenerDisconnected() {
        instance = null
        HardwareKeyTriggerCoordinator.reevaluateAutomations()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        onShadeChanged(this)
        val notification = sbn.notification ?: return
        // Ongoing (media, progress) and group summaries re-post constantly and carry no message.
        if (sbn.isOngoing || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        onPosted(this, sbn.packageName, sbn.key) {
            val extras = notification.extras
            NotificationContent(
                titlesOf(notification),
                listOfNotNull(
                    extras.getCharSequence(Notification.EXTRA_TEXT),
                    extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
                ).joinToString("\n"),
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        onShadeChanged(this)
    }

    companion object {
        private const val TAG = "NotificationListener"

        /** "Notification waiting" is a state: re-check it whenever the shade changes, if anything uses it. */
        private fun onShadeChanged(context: Context) {
            val used = ScriptRepository.getInstance(context).scripts.value
                .any { script -> script.constraints.any { it.type == ScriptConstraintCatalog.NOTIFICATION_WAITING } }
            if (used) HardwareKeyTriggerCoordinator.reevaluateAutomations()
        }

        /** Null while notification access is off or the listener is unbound: the state can't be read. */
        /**
         * The shade as last read. ColorOS unbinds the listener now and then; reading that as "nothing
         * waiting" would end the If (and undo its settings) while the notification is still there.
         * onListenerConnected re-evaluates with a fresh read.
         */
        @Volatile private var lastShade: List<WaitingNotification>? = null

        internal fun waiting(context: Context, params: Map<String, String>): Boolean? {
            if (!isAccessGranted(context)) return null
            val listener = instance ?: return lastShade?.let { NotificationWaiting.matches(params, it, context.packageName) }
            val active = runCatching { listener.activeNotifications }.getOrNull() ?: return null
            val ranking = runCatching { listener.currentRanking }.getOrNull()
            val shade = active
                // A group summary repeats its children.
                .filter { (it.notification?.flags ?: 0) and Notification.FLAG_GROUP_SUMMARY == 0 }
                .map { sbn ->
                    val r = Ranking()
                    val silent = ranking?.getRanking(sbn.key, r) == true && r.importance < NotificationManager.IMPORTANCE_DEFAULT
                    WaitingNotification(sbn.packageName, sbn.isOngoing, silent)
                }
            lastShade = shade
            return NotificationWaiting.matches(params, shade, context.packageName)
        }

        /** Null while notification access is off or the system has unbound the listener. */
        @Volatile private var instance: NotificationEventListener? = null

        internal fun isConnected(): Boolean = instance != null

        /** Clears what the user could swipe away; ongoing ones stay. False when access is off. */
        fun dismissAll(): Boolean {
            val listener = instance ?: return false
            return runCatching { listener.cancelAllNotifications() }.isSuccess
        }

        /**
         * Sends `text` through a chat notification's own Reply button, like replying from the
         * shade. False when access is off, no notification from `packageName` has a Reply
         * button, or no chat is chosen: a named chat must match exactly, and an empty one means
         * only the notification that started this run ([TRIGGER_NOTIFICATION_PARAM]). Never logs
         * the text, the chat or the app.
         */
        fun reply(context: Context, params: Map<String, String>): Boolean {
            val listener = instance ?: return false
            val packageName = params["packageName"]?.trim().orEmpty()
            val text = params["text"].orEmpty()
            if (packageName.isEmpty() || text.isBlank()) return false
            val active = try {
                listener.activeNotifications.orEmpty()
            } catch (_: SecurityException) {
                return false
            }
            val candidates = active.filter { it.packageName == packageName }.mapNotNull { sbn ->
                val action = replyActionOf(sbn.notification) ?: return@mapNotNull null
                ReplyCandidate(sbn.key, titlesOf(sbn.notification), sbn.postTime, action)
            }
            val target = pickReplyTarget(candidates, params["chat"], params[TRIGGER_NOTIFICATION_PARAM]) ?: return false
            return send(context, target.action, text)
        }

        /**
         * Chat titles currently showing for [packageName]. In memory only: nothing is stored or logged.
         * Ongoing rows and group summaries are not chats.
         */
        fun visibleChatTitles(packageName: String): List<String> {
            if (packageName.isEmpty()) return emptyList()
            val listener = instance ?: return emptyList()
            val active = try {
                listener.activeNotifications ?: return emptyList()
            } catch (_: SecurityException) {
                return emptyList()
            }
            return active.asSequence()
                .filter { it.packageName == packageName && !it.isOngoing }
                .mapNotNull { it.notification }
                .filter { it.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                .flatMap { titlesOf(it).asSequence() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()
        }

        /** The chat a notification is from, as both a condition's contact and a reply's chat match it. */
        private fun titlesOf(notification: Notification): List<String> =
            listOfNotNull(
                notification.extras.getCharSequence(Notification.EXTRA_TITLE),
                notification.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE),
            ).map { it.toString() }

        private fun replyActionOf(notification: Notification): Notification.Action? =
            (notification.actions.orEmpty().toList() + Notification.WearableExtender(notification).actions)
                .firstOrNull { action -> action.remoteInputs?.any { it.allowFreeFormInput } == true }

        private fun send(context: Context, action: Notification.Action, text: String): Boolean {
            val inputs = action.remoteInputs ?: return false
            val pendingIntent = action.actionIntent ?: return false
            val fillIn = Intent()
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
            RemoteInput.addResultsToIntent(inputs, fillIn, results)
            return try {
                pendingIntent.send(context, 0, fillIn)
                true
            } catch (_: PendingIntent.CanceledException) {
                Log.w(TAG, "Reply target was cancelled before sending")
                false
            }
        }

        /**
         * Presses the playing app's own shuffle or repeat button ([MediaCustomActions]). Reads
         * only play state and custom actions, never metadata, and logs nothing. False when
         * access is off or no session offers the button.
         */
        fun sendMediaCustomAction(context: Context, type: String): Boolean {
            val keyword = MediaCustomActions.keywordFor(type) ?: return false
            val sessions = try {
                context.getSystemService(MediaSessionManager::class.java)
                    ?.getActiveSessions(ComponentName(context, NotificationEventListener::class.java))
            } catch (_: SecurityException) {
                null
            } ?: return false
            val (controller, action) = MediaCustomActions.pick(
                sessions.map { it to it.playbackState },
                state = { it.second?.state },
                actions = { it.second?.customActions.orEmpty() },
                id = { it.action },
                name = { it.name },
                keyword = keyword,
            ) ?: return false
            return runCatching { controller.first.transportControls.sendCustomAction(action, action.extras) }.isSuccess
        }

        fun isAccessGranted(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)
                ?.isNotificationListenerAccessGranted(ComponentName(context, NotificationEventListener::class.java)) == true

        /** KeySnap's own toggle; some OEM builds lack this screen, so callers fall back to the list. */
        fun accessSettingsIntent(context: Context): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(context, NotificationEventListener::class.java).flattenToString(),
            )

        fun openAccessSettings(context: Context) {
            try {
                context.startActivity(accessSettingsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }

        /** Split from the callback so the edge behaviour is testable without a StatusBarNotification. */
        internal fun onPosted(context: Context, packageName: String, key: String, readContent: () -> NotificationContent) {
            // KeySnap's own notifications (show_notification, run-failure alerts) never count, or a
            // shortcut that shows one could trigger itself.
            if (packageName == context.packageName) return
            val conditions = ScriptRepository.getInstance(context).scripts.value
                .flatMap { it.constraints }
                .filter { it.type == ScriptConstraintCatalog.NOTIFICATION_RECEIVED }
            if (NotificationMatches.record(conditions, packageName, key, SystemClock.elapsedRealtime(), readContent)) {
                HardwareKeyTriggerCoordinator.reevaluateAutomations()
                // Nothing announces the window closing; without this re-check the condition would
                // still read true at the next match, and that match would not be an edge.
                HardwareKeyTriggerCoordinator.reevaluateAutomationsAfter(NotificationMatches.WINDOW_MS + 50)
            }
        }
    }
}

/** One notification in the shade, reduced to what "Notification waiting" looks at. */
internal data class WaitingNotification(val packageName: String, val ongoing: Boolean, val silent: Boolean)

internal object NotificationWaiting {
    fun matches(params: Map<String, String>, shade: List<WaitingNotification>, ownPackage: String): Boolean {
        val pick = params["apps"] == "pick"
        val packages = list(params["packages"])
        val except = list(params["except"])
        // Absent (older or shared) reads as on: "Any app" would otherwise almost always be true.
        val skipSilent = params["skip_silent"] != "false"
        return shade.any { n ->
            n.packageName != ownPackage &&
                // System notices (charging, USB, "Do Not Disturb is on") would otherwise keep "Any app"
                // true, and the last one is posted by an automation that turns DND on.
                !(skipSilent && (n.ongoing || n.silent || n.packageName in SYSTEM_PACKAGES)) &&
                if (pick) n.packageName in packages else n.packageName !in except
        }
    }

    private val SYSTEM_PACKAGES = setOf("android", "com.android.systemui")

    private fun list(value: String?): Set<String> = value.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
}

/**
 * Picks the media session and custom action for "Toggle shuffle" / "Toggle repeat". Platform
 * MediaController has no shuffle/repeat transport call, so apps expose them as custom actions
 * (Spotify, PLG110: "Toggle shuffle", "Start repeating all tracks"). Playing sessions win over
 * paused ones, which win over the rest; the first that offers a matching action is used.
 */
internal object MediaCustomActions {
    // "shuffl" also matches a "Stop shuffling" label.
    fun keywordFor(type: String): String? = when (type) {
        "media_shuffle" -> "shuffl"
        "media_repeat" -> "repeat"
        else -> null
    }

    fun rank(state: Int?): Int = when (state) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> 0
        PlaybackState.STATE_PAUSED -> 1
        else -> 2
    }

    fun <S, A> pick(
        sessions: List<S>,
        state: (S) -> Int?,
        actions: (S) -> List<A>,
        id: (A) -> String?,
        name: (A) -> CharSequence?,
        keyword: String,
    ): Pair<S, A>? = sessions.sortedBy { rank(state(it)) }.firstNotNullOfOrNull { session ->
        actions(session).firstOrNull {
            id(it)?.contains(keyword, ignoreCase = true) == true || name(it)?.contains(keyword, ignoreCase = true) == true
        }?.let { session to it }
    }
}
