package app.fusemind.wearos.ancs

/**
 * AncsLink.kt — process-wide handle on the running [AncsConsumer].
 *
 * The consumer lives in [AncsForegroundService]; the UI lives in an Activity.
 * Rather than bind the service for one call, the service publishes its consumer
 * here and the UI asks through this narrow surface. Only actions the UI is
 * allowed to perform are exposed — the UI can never reach into the GATT layer.
 *
 * Deliberately not a place to read notifications from: that is
 * [NotificationStore]'s job. This is actions only.
 *
 * Apache-2.0 © FuseMind contributors
 */
object AncsLink {

    @Volatile
    private var consumer: AncsConsumer? = null

    /** Called by [AncsForegroundService] as it starts/stops. */
    fun attach(c: AncsConsumer?) { consumer = c }

    /** True when a consumer is running (not necessarily connected). */
    val isActive: Boolean get() = consumer != null

    /**
     * Dismiss a notification on the iPhone (P2-005).
     * @return false if the link is down or the notification is not dismissible.
     */
    fun dismiss(uid: Int): Boolean = consumer?.dismiss(uid) ?: false
}
