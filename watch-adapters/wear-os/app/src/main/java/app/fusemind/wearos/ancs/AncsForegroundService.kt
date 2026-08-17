package app.fusemind.wearos.ancs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * AncsForegroundService.kt — hosts the ANCS consumer for its whole lifetime.
 *
 * **Why a foreground service is mandatory.** The feasibility spike was
 * Activity-only. The moment the watch screen slept, its Activity stopped, the
 * process dropped to cached, and Wear OS doze suspended the BLE callbacks —
 * ANCS delivery stopped **silently, with no disconnect event**, and every
 * notification sent during that window was lost. On the same watch under the
 * same conditions, the Phase-1 GATT server survived because it lives in a
 * foreground service. See docs/issues/phase-2-notifications.md.
 *
 * Kept separate from FuseMindForegroundService on purpose: ADR-002 requires the
 * ANCS link to own its lifecycle independently of the custom FuseMind service,
 * so either can drop without taking the other down.
 *
 * Apache-2.0 © FuseMind contributors
 */
class AncsForegroundService : Service() {

    private val tag = "FuseMindAncs"

    private var consumer: AncsConsumer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastState: AncsConsumer.State = AncsConsumer.State.IDLE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("Starting…"))
        acquireWakeLock()

        consumer = AncsConsumer(
            context = applicationContext,
            onStateChange = { state ->
                lastState = state
                updateNotification(describe(state))
            },
            onNotification = { item ->
                // Priority is assigned here rather than inside the consumer so
                // the BLE path stays free of network concerns.
                Classifier.classify(item)
            }
        ).also {
            AncsLink.attach(it)
            it.start()
        }

        Log.i(tag, "ANCS foreground service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Idempotent: a second start must not create a second consumer.
        consumer?.start()
        // START_STICKY so the OS brings the link back if the process is reaped.
        return START_STICKY
    }

    override fun onDestroy() {
        consumer?.stop()
        AncsLink.attach(null)
        consumer = null
        releaseWakeLock()
        Log.i(tag, "ANCS foreground service stopped")
        super.onDestroy()
    }

    // ---- Ongoing notification ----------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "FuseMind notifications link",
            NotificationManager.IMPORTANCE_LOW  // silent: this is a status row
        ).apply { description = "Keeps the iPhone notification link alive." }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("FuseMind")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, buildNotification(text))
        }
    }

    /** Status text only — never notification content. */
    private fun describe(state: AncsConsumer.State) = when (state) {
        AncsConsumer.State.IDLE -> "Idle"
        AncsConsumer.State.CONNECTING -> "Connecting to iPhone…"
        AncsConsumer.State.CONNECTED -> "Connected, subscribing…"
        AncsConsumer.State.SUBSCRIBED -> "Receiving notifications"
        AncsConsumer.State.DISCONNECTED -> "Reconnecting…"
        AncsConsumer.State.NO_IPHONE -> "Pair your iPhone in Bluetooth settings"
    }

    // ---- WakeLock ----------------------------------------------------------

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FuseMind:ancs").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "fusemind_ancs"
        private const val NOTIF_ID = 2   // 1 belongs to FuseMindForegroundService

        fun start(context: Context) {
            val intent = Intent(context, AncsForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AncsForegroundService::class.java))
        }
    }
}
