package app.minemaps.nav

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.minemaps.engine.routing.RoadAlertKind
import app.minemaps.engine.routing.TurnDirection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MirroredNavInfo(
    val instruction: String,
    val distanceText: String,
    val etaText: String,
    val direction: TurnDirection,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

data class MirroredAlertNotice(
    val kind: RoadAlertKind,
    val label: String,
    val detail: String,
    val reportedAtMs: Long = System.currentTimeMillis(),
)

data class GoogleMapsTrip(
    val id: Long,
    val info: MirroredNavInfo,
    val following: Boolean? = null, // null until the offer is answered
)

object GoogleMapsMirror {
    const val GMAPS_PACKAGE = "com.google.android.apps.maps"
    private val currentTrip = MutableStateFlow<GoogleMapsTrip?>(null)
    val trip = currentTrip.asStateFlow()
    val latestAlertNotice = MutableStateFlow<MirroredAlertNotice?>(null)

    private val lock = Any()
    private var activeKey: String? = null
    private var lastTrip: GoogleMapsTrip? = null
    private var nextTripId = 0L
    private var exitAction: PendingIntent? = null
    private var handoffUntil = 0L

    /** Stops an accepted trip and invokes its Google Maps exit action, if available. */
    fun dismissAndExitGoogleMaps() {
        val pending = synchronized(lock) {
            handoffUntil = 0L
            val current = lastTrip?.takeIf { it.following == true } ?: return
            val stopped = current.copy(following = false)
            lastTrip = stopped
            if (currentTrip.value != null) currentTrip.value = stopped
            exitAction.also { exitAction = null }
        }
        if (pending != null) runCatching { pending.send() }
    }

    internal fun expectHandoff() {
        synchronized(lock) {
            // shortcut: the launch intent has no trip ID; only associate the immediate navigation update.
            handoffUntil = SystemClock.elapsedRealtime() + 30_000L
        }
    }

    internal fun answerOffer(id: Long, follow: Boolean, manual: Boolean = false): Boolean = synchronized(lock) {
        val current = currentTrip.value ?: return false
        if (current.id != id || current.following == true || (current.following != null && !manual)) return false
        val answered = current.copy(following = follow)
        lastTrip = answered
        currentTrip.value = answered
        true
    }

    internal fun onNotificationUpdated(info: MirroredNavInfo, exit: PendingIntent?, key: String? = null) {
        synchronized(lock) {
            val previous = lastTrip?.takeIf { key == activeKey }
            val handedOff = handoffUntil > SystemClock.elapsedRealtime()
            handoffUntil = 0L
            val updated = GoogleMapsTrip(previous?.id ?: ++nextTripId, info, if (handedOff) true else previous?.following)
            activeKey = key
            exitAction = exit
            lastTrip = updated
            currentTrip.value = updated
        }
    }

    internal fun onNotificationCleared(key: String? = null) {
        synchronized(lock) {
            if (key != null && key != activeKey) return
            activeKey = null
            exitAction = null
            lastTrip = null
            currentTrip.value = null
        }
    }

    internal fun onListenerDisconnected() {
        synchronized(lock) {
            exitAction = null
            currentTrip.value = null
        }
    }

    fun isListenerEnabled(context: Context): Boolean = runCatching {
        val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        val cn = ComponentName(context, GoogleMapsNotificationService::class.java).flattenToString()
        flat.split(':').any { it.equals(cn, ignoreCase = true) }
    }.getOrDefault(false)

    fun listenerSettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private val NON_NAV_PATTERNS = listOf(
        "driving with google maps",
        "connected to android auto",
        "running in android auto",
        "android auto",
        "maps is running",
        "sharing location",
        "location sharing",
        "downloading offline",
        "updating offline",
        "conduciendo con google maps",
    )

    /** Returns true when a notification's text is a generic Android Auto / background status rather than active turn-by-turn directions. */
    fun isNonNavigationNotice(title: String?, text: String?, subText: String?, bigText: String? = null): Boolean {
        val combined = listOfNotNull(title, text, subText, bigText).joinToString(" ").lowercase().trim()
        if (combined.isEmpty()) return true
        return NON_NAV_PATTERNS.any { it in combined }
    }

    /** Extracts navigation text from a Google Maps notification (title, text, subText) into a structured [MirroredNavInfo]. */
    fun parseFields(title: String?, text: String?, subText: String?, bigText: String? = null): MirroredNavInfo? {
        val rawTitle = title?.trim().orEmpty()
        val rawText = (bigText?.takeIf { it.isNotBlank() } ?: text)?.trim().orEmpty()
        val rawSub = subText?.trim().orEmpty()
        if (rawTitle.isBlank() && rawText.isBlank()) return null
        if (isNonNavigationNotice(rawTitle, rawText, rawSub, bigText)) return null

        // Google Maps typically puts either the distance ("250 m") or the maneuver in title, and the street/instruction in text.
        val distRegex = Regex("""^\d+(?:[.,]\d+)?\s*(?:m|km|ft|mi|yd)\b""", RegexOption.IGNORE_CASE)
        val distance: String
        val instruction: String
        when {
            distRegex.containsMatchIn(rawTitle) && rawText.isNotBlank() -> {
                distance = rawTitle
                instruction = rawText.replace('\n', ' ')
            }
            distRegex.containsMatchIn(rawText) && rawTitle.isNotBlank() -> {
                val m = distRegex.find(rawText)!!
                distance = m.value
                val rest = rawText.removePrefix(m.value).trimStart(' ', '-', '\u00b7', '\u2022', ',')
                instruction = if (rest.isNotBlank()) "$rawTitle \u00b7 $rest" else rawTitle
            }
            rawTitle.isNotBlank() && rawText.isNotBlank() -> {
                distance = ""
                instruction = "$rawTitle \u2013 ${rawText.replace('\n', ' ')}"
            }
            else -> {
                distance = ""
                instruction = rawTitle.ifBlank { rawText }.replace('\n', ' ')
            }
        }
        val dir = inferDirection("$rawTitle $rawText")
        return MirroredNavInfo(
            instruction = instruction.take(140),
            distanceText = distance.take(32),
            etaText = rawSub.take(64),
            direction = dir,
        )
    }

    fun inferDirection(s: String): TurnDirection {
        val lower = s.lowercase()
        return when {
            "u-turn" in lower || "uturn" in lower || "make a u" in lower -> TurnDirection.U_TURN
            "roundabout" in lower || "rotary" in lower -> TurnDirection.ROUNDABOUT
            "sharp left" in lower -> TurnDirection.SHARP_LEFT
            "slight left" in lower || "keep left" in lower -> TurnDirection.SLIGHT_LEFT
            "left" in lower -> TurnDirection.LEFT
            "sharp right" in lower -> TurnDirection.SHARP_RIGHT
            "slight right" in lower || "keep right" in lower -> TurnDirection.SLIGHT_RIGHT
            "right" in lower -> TurnDirection.RIGHT
            "arrive" in lower || "destination" in lower -> TurnDirection.ARRIVE
            else -> TurnDirection.STRAIGHT
        }
    }

    /** Detects mobile speed camera, police/radar, crash, construction, or hazard alerts inside Google Maps notifications. */
    fun parseAlertNotice(title: String?, text: String?, subText: String?, bigText: String? = null): MirroredAlertNotice? {
        val combined = listOfNotNull(title, text, subText, bigText).joinToString(" ").trim()
        val lower = combined.lowercase()
        if (lower.isEmpty()) return null
        val isRadar = listOf("speed camera", "mobile speed", "speed trap", "radar", "cámara de velocidad", "camara de velocidad", "control de velocidad", "radars").any { it in lower }
        val isHazard = listOf("crash", "accident", "accidente", "roadworks", "construction", "obras", "hazard", "peligro", "stalled vehicle", "vehículo detenido", "lane closure", "carril cortado", "object on road").any { it in lower }
        if (!isRadar && !isHazard) return null
        val kind = if (isRadar) RoadAlertKind.SPEED_CAMERA else RoadAlertKind.HAZARD
        val label = if (isRadar) "Mobile Speed Camera (Google Maps)" else "Road Alert (Google Maps)"
        return MirroredAlertNotice(kind, label, combined.replace('\n', ' ').take(120))
    }
}

class GoogleMapsNotificationService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        refreshFromActive()
    }

    override fun onListenerDisconnected() {
        GoogleMapsMirror.onListenerDisconnected()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName != GoogleMapsMirror.GMAPS_PACKAGE) return
        updateFrom(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == GoogleMapsMirror.GMAPS_PACKAGE) {
            GoogleMapsMirror.onNotificationCleared(sbn.key)
        }
    }

    private fun refreshFromActive() {
        runCatching {
            refreshFromNotifications(activeNotifications)
        }
    }

    internal fun refreshFromNotifications(notifications: Array<StatusBarNotification>?) {
        val gmaps = notifications?.filter { it.packageName == GoogleMapsMirror.GMAPS_PACKAGE }.orEmpty()
        var foundActiveNav = false
        for (sbn in gmaps) {
            if (!foundActiveNav) {
                if (updateFrom(sbn)) foundActiveNav = true
            } else {
                parseAlertOnly(sbn)
            }
        }
        if (!foundActiveNav) {
            GoogleMapsMirror.onNotificationCleared()
        }
    }

    private fun parseAlertOnly(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.extras ?: return
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val sub = ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        GoogleMapsMirror.parseAlertNotice(title, text, sub, big)?.let {
            GoogleMapsMirror.latestAlertNotice.value = it
        }
    }

    private fun updateFrom(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false
        val ex = n.extras ?: return false
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val sub = ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        GoogleMapsMirror.parseAlertNotice(title, text, sub, big)?.let {
            GoogleMapsMirror.latestAlertNotice.value = it
        }
        if (!sbn.isOngoing || !isNavigationCategory(n)) {
            GoogleMapsMirror.onNotificationCleared(sbn.key)
            return false
        }
        val info = GoogleMapsMirror.parseFields(title, text, sub, big)
        if (info == null) {
            GoogleMapsMirror.onNotificationCleared(sbn.key)
            return false
        }
        val exitIntent = extractExitIntent(n)
        GoogleMapsMirror.onNotificationUpdated(info, exitIntent, sbn.key)
        return true
    }

    @SuppressLint("InlinedApi")
    private fun isNavigationCategory(n: Notification): Boolean =
        n.category == Notification.CATEGORY_NAVIGATION

    private fun extractExitIntent(n: Notification): android.app.PendingIntent? =
        n.actions?.firstOrNull { a ->
            val label = a.title?.toString()?.trim()?.lowercase().orEmpty()
            EXIT_ACTION_REGEX.containsMatchIn(label)
        }?.actionIntent

    private companion object {
        private val EXIT_ACTION_REGEX = Regex(
            """\b(?:exit|cancel|close|salir|cerrar|detener|quitter|arrêter|arreter|fermer|beenden|esci|sair)\b|^stop\b""",
        )
    }
}
