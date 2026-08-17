package app.fusemind.wearos.ancs

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * AncsConsumer.kt — the production ANCS Notification Consumer (P2-001, P2-002, P2-005).
 *
 * The watch acts as GATT **client** to the iPhone's ANCS GATT **server**, which
 * is the reverse of the FuseMind custom service. See ADR-002. This component
 * owns its own connection and lifecycle and does not touch the Phase-1 GATT
 * server; the two links were measured running concurrently without interfering.
 *
 * Everything the bench sessions taught us is encoded here:
 *
 * - **All GATT ops go through [GattQueue].** Android allows one in flight; a
 *   second is silently dropped. This is what broke the spike.
 * - **Dedupe by UID.** The spike's retry re-fetched attributes for UIDs that had
 *   already completed, which would double-render and double-bill /classify.
 * - **PreExisting events are backlog, not arrivals.** iOS replays its whole
 *   notification centre on every subscribe (60+ in ~1s on the bench). They are
 *   stored, but marked so the UI can stay silent.
 * - **Reconnect with backoff.** iOS hangs up on its own — a
 *   `status=19` (GATT_CONN_TERMINATE_PEER_USER) was observed in the field.
 * - **Never log notification content.** Titles and bodies carry OTPs, 2FA codes
 *   and bank messages. Only UID, category and app identifier may be logged.
 *
 * Apache-2.0 © FuseMind contributors
 */
@SuppressLint("MissingPermission") // Callers gate on BLUETOOTH_CONNECT; ops are try/caught.
class AncsConsumer(
    private val context: Context,
    private val onStateChange: (State) -> Unit = {},
    private val onNotification: (NotificationStore.Item) -> Unit = {}
) {
    private val tag = "FuseMindAncs"

    enum class State { IDLE, CONNECTING, CONNECTED, SUBSCRIBED, DISCONNECTED, NO_IPHONE }

    // Own thread so GATT callbacks never touch the UI thread.
    private val thread = HandlerThread("ancs-consumer").apply { start() }
    private val handler = Handler(thread.looper)
    private val queue = GattQueue(handler, onTimeout = { op ->
        Log.w(tag, "op '$op' timed out; continuing")
    })

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private var gatt: BluetoothGatt? = null
    private var controlPoint: BluetoothGattCharacteristic? = null
    private val assembler = Ancs.DataSourceAssembler()

    /** UIDs whose attributes we have requested — the dedupe guard. */
    private val requested = HashSet<Int>()
    /** rawUid bytes per UID, needed to echo back on the Control Point. */
    private val rawUids = HashMap<Int, ByteArray>()
    /** Whether each UID arrived as backlog, so the UI can suppress haptics. */
    private val preExisting = HashMap<Int, Boolean>()

    private var state = State.IDLE
        set(value) {
            if (field == value) return
            field = value
            Log.i(tag, "state -> $value")
            runCatching { onStateChange(value) }
        }

    private var running = false
    private var retryAttempt = 0
    private var reconnectScheduled = false

    /** True while a disconnect callback we caused ourselves is expected. */
    private var suppressDisconnect = false

    /** Marks the link stable, so backoff resets only after it has held. */
    private val stableRunnable = Runnable {
        if (retryAttempt != 0) Log.i(tag, "link stable; backoff reset")
        retryAttempt = 0
    }

    /**
     * Liveness supervisor. Every [WATCHDOG_INTERVAL_MS], if we are running but
     * not SUBSCRIBED, force a fresh connection attempt.
     *
     * This exists because "silently dead" has been the recurring failure mode of
     * this whole subsystem: the Activity-only spike doze-suspended with no
     * disconnect event; the iOS adapter reported connected against a torn-down
     * server; and a self-initiated teardown was observed leaving the consumer
     * idle with no reconnect queued. Each had a different root cause and the
     * same symptom — no notifications, no error.
     *
     * Rather than trust every internal path to schedule its own recovery, this
     * guarantees the invariant from the outside: running implies eventually
     * subscribed. It is cheap (one check a minute) and it is the difference
     * between a link that survives a night unattended and one that does not.
     */
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            if (state != State.SUBSCRIBED) {
                Log.w(tag, "watchdog: state=$state, not subscribed — forcing reconnect")
                reconnectScheduled = false
                teardown()
                connect()
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    // ---- Lifecycle ---------------------------------------------------------

    /**
     * Watches the adapter turning off/on.
     *
     * Necessary because disabling Bluetooth invalidates the GATT client at the
     * stack level **without reliably delivering onConnectionStateChange**. Found
     * on hardware: after a `svc bluetooth disable/enable` cycle the consumer sat
     * silently dead — process alive, service foregrounded, link gone, and no
     * reconnect ever attempted. Without this receiver the consumer never
     * recovers from a Bluetooth restart.
     */
    private val adapterStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> handler.post {
                    Log.i(tag, "bluetooth off; dropping link")
                    state = State.DISCONNECTED
                    teardown()
                }
                BluetoothAdapter.STATE_ON -> handler.post {
                    if (!running) return@post
                    Log.i(tag, "bluetooth on; reconnecting")
                    retryAttempt = 0      // a fresh adapter deserves a fast retry
                    teardown()
                    connect()
                }
            }
        }
    }
    private var receiverRegistered = false

    /** Start consuming. Idempotent — a second call while running is a no-op. */
    fun start() {
        handler.post {
            if (running) {
                Log.d(tag, "already running; start() is a no-op")
                return@post
            }
            running = true
            retryAttempt = 0
            registerAdapterReceiver()
            connect()
            handler.removeCallbacks(watchdogRunnable)
            handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
        }
    }

    /** Stop and release everything. Safe to call when not running. */
    fun stop() {
        handler.post {
            running = false
            handler.removeCallbacks(watchdogRunnable)
            handler.removeCallbacks(stableRunnable)
            unregisterAdapterReceiver()
            teardown()
            state = State.IDLE
        }
    }

    private fun registerAdapterReceiver() {
        if (receiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                context,
                adapterStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }.onFailure { Log.w(tag, "could not register adapter receiver: ${it.javaClass.simpleName}") }
    }

    private fun unregisterAdapterReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(adapterStateReceiver) }
        receiverRegistered = false
    }

    private fun connect() {
        if (!running) return
        // Guard against a second connect racing the first. Without this a
        // reconnect timer firing next to a live session produces a storm.
        if (gatt != null) {
            Log.d(tag, "connect() ignored; a GATT client already exists")
            return
        }

        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(tag, "Bluetooth off/unavailable; will retry")
            scheduleReconnect()
            return
        }

        val iphone = findBondedIPhone(adapter)
        if (iphone == null) {
            // Not an error state we can fix by retrying fast — the user has to
            // pair the iPhone in system Bluetooth settings first.
            Log.w(tag, "no bonded iPhone found; pair in system Bluetooth settings")
            state = State.NO_IPHONE
            scheduleReconnect()
            return
        }

        state = State.CONNECTING
        Log.i(tag, "connecting to bonded iPhone as GATT client")
        gatt = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                iphone.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                iphone.connectGatt(context, false, callback)
            }
        } catch (e: SecurityException) {
            Log.w(tag, "connectGatt denied: missing BLUETOOTH_CONNECT")
            null
        }

        if (gatt == null) scheduleReconnect()
    }

    /**
     * Find the bonded iPhone.
     *
     * ANCS requires an encrypted/bonded link, so an unbonded device is useless
     * here. We prefer a device that actually advertises the ANCS-bearing Apple
     * profile, but bond state plus device type is the reliable signal on Wear OS.
     */
    private fun findBondedIPhone(adapter: BluetoothAdapter): BluetoothDevice? {
        val bonded = try {
            adapter.bondedDevices ?: emptySet()
        } catch (e: SecurityException) {
            Log.w(tag, "cannot read bonded devices: missing BLUETOOTH_CONNECT")
            return null
        }
        // An iPhone bonds as DUAL (BR/EDR + LE). Name matching is a weak signal
        // but the only one available without connecting to every bonded device.
        return bonded.firstOrNull { device ->
            val name = try { device.name } catch (e: SecurityException) { null }
            name?.contains("iPhone", ignoreCase = true) == true
        } ?: bonded.firstOrNull { it.type == BluetoothDevice.DEVICE_TYPE_DUAL }
    }

    private fun teardown() {
        // Our own disconnect() below fires onConnectionStateChange(DISCONNECTED).
        // Without this flag that callback schedules yet another reconnect, and
        // each reconnect's teardown triggers the next — an endless ~1/second
        // connect/subscribe/drop storm, observed on hardware.
        if (gatt != null) suppressDisconnect = true
        queue.clear()
        assembler.reset()
        requested.clear()
        rawUids.clear()
        preExisting.clear()
        // Cleared too, or these maps grow without bound across reconnects —
        // and iOS replays the whole backlog on every subscribe.
        categories.clear()
        dismissible.clear()
        controlPoint = null
        gatt?.let { g ->
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
        gatt = null
    }

    /**
     * Reconnect with exponential backoff.
     *
     * iOS terminates the link on its own schedule (`status=19` observed), so a
     * consumer that does not reconnect goes permanently silent — which is exactly
     * how the spike failed in the field.
     */
    private fun scheduleReconnect() {
        if (!running || reconnectScheduled) return
        reconnectScheduled = true

        val delay = BACKOFF_MS[retryAttempt.coerceAtMost(BACKOFF_MS.size - 1)]
        retryAttempt++
        Log.i(tag, "reconnect in ${delay}ms (attempt $retryAttempt)")

        handler.postDelayed({
            reconnectScheduled = false
            if (!running) return@postDelayed
            teardown()
            connect()
        }, delay)
    }

    // ---- GATT callbacks ----------------------------------------------------

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(tag, "connected (status=$status)")
                    state = State.CONNECTED
                    assembler.reset()
                    // Reset backoff only once the link has proven STABLE. Doing
                    // it on every connect meant a flapping link kept retrying at
                    // the 1s floor forever instead of backing off.
                    handler.postDelayed(stableRunnable, STABLE_AFTER_MS)
                    // MTU first: bigger MTU means fewer Data Source fragments.
                    queue.enqueue("requestMtu") { g.requestMtu(PREFERRED_MTU) }
                    queue.enqueue("discoverServices") { g.discoverServices() }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    handler.removeCallbacks(stableRunnable)
                    queue.clear()
                    if (suppressDisconnect) {
                        // We caused this by tearing down; the reconnect is
                        // already in flight. Scheduling another here is what
                        // produced the storm.
                        suppressDisconnect = false
                        Log.d(tag, "ignoring self-initiated disconnect")
                        return
                    }
                    // status 19 = GATT_CONN_TERMINATE_PEER_USER (iOS hung up),
                    // 8 = link supervision timeout (out of range), 0 = local.
                    Log.i(tag, "disconnected (status=$status)")
                    state = State.DISCONNECTED
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(tag, "MTU=$mtu (status=$status)")
            queue.operationComplete()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            queue.operationComplete()
            val service = g.getService(Ancs.SERVICE)
            if (service == null) {
                // iOS did not expose ANCS: usually notification sharing is off
                // for this accessory, or the bond is not trusted.
                Log.w(tag, "ANCS service not present — check 'Share System Notifications' on iPhone")
                scheduleReconnect()
                return
            }
            Log.i(tag, "ANCS service found; subscribing")
            controlPoint = service.getCharacteristic(Ancs.CONTROL_POINT)

            service.getCharacteristic(Ancs.NOTIFICATION_SOURCE)?.let { subscribe(g, it) }
            service.getCharacteristic(Ancs.DATA_SOURCE)?.let { subscribe(g, it) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (d.characteristic?.uuid == Ancs.DATA_SOURCE && status == BluetoothGatt.GATT_SUCCESS) {
                state = State.SUBSCRIBED
            }
            queue.operationComplete()
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(tag, "control point write failed status=$status")
            }
            queue.operationComplete()
        }

        // Android 13+ delivers the value as a parameter.
        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) = handleNotify(c.uuid, value)

        @Deprecated("Pre-API-33 path; Android calls this on older releases.")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            handleNotify(c.uuid, c.value ?: return)
        }
    }

    private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        queue.enqueue("subscribe:${shortName(c.uuid.toString())}") {
            if (!g.setCharacteristicNotification(c, true)) return@enqueue false
            val cccd = c.getDescriptor(Ancs.CCCD) ?: return@enqueue false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }
        }
    }

    // ---- Notification handling ---------------------------------------------

    private fun handleNotify(uuid: java.util.UUID, value: ByteArray) {
        when (uuid) {
            Ancs.NOTIFICATION_SOURCE -> handleSourceEvent(value)
            Ancs.DATA_SOURCE -> handleDataSource(value)
        }
    }

    private fun handleSourceEvent(value: ByteArray) {
        val event = Ancs.parseSource(value)
        if (event == null) {
            Log.w(tag, "unparseable Notification Source payload (${value.size} bytes)")
            return
        }
        // Safe to log: metadata only, no content.
        Log.i(tag, "source: $event")

        when (event.eventId) {
            Ancs.EVENT_REMOVED -> {
                // Dismissed on the iPhone — drop it from the wrist too.
                requested.remove(event.uid)
                rawUids.remove(event.uid)
                preExisting.remove(event.uid)
                NotificationStore.remove(event.uid)
            }
            Ancs.EVENT_ADDED, Ancs.EVENT_MODIFIED -> {
                rawUids[event.uid] = event.rawUid
                preExisting[event.uid] = event.isPreExisting
                // Category and dismissibility only ever arrive on the Source
                // event — the Data Source reply does not carry them, so they
                // must be recorded here or they are lost.
                categories[event.uid] = Ancs.categoryName(event.categoryId)
                dismissible[event.uid] = event.canDismiss

                // Dedupe: only fetch attributes once per UID. Modified events
                // legitimately re-fetch, since the content changed.
                val alreadyHave = event.uid in requested
                if (alreadyHave && event.eventId == Ancs.EVENT_ADDED) {
                    Log.d(tag, "uid=${event.uid} already requested; skipping duplicate fetch")
                    return
                }
                requested.add(event.uid)
                fetchAttributes(event)
            }
        }
    }

    private fun fetchAttributes(event: Ancs.SourceEvent) {
        val cp = controlPoint
        val g = gatt
        if (cp == null || g == null) {
            Log.w(tag, "no control point; cannot fetch uid=${event.uid}")
            requested.remove(event.uid)
            return
        }
        val command = Ancs.buildGetAttributes(event.rawUid)
        queue.enqueue("getAttributes:${event.uid}") {
            writeCharacteristic(g, cp, command)
        }
    }

    private fun handleDataSource(packet: ByteArray) {
        val attrs = try {
            assembler.feed(packet)
        } catch (e: Exception) {
            // A malformed/desynced stream must not kill the consumer.
            Log.w(tag, "data source parse error: ${e.javaClass.simpleName}; resetting")
            assembler.reset()
            null
        } ?: return

        if (attrs.uid < 0) {
            Log.w(tag, "discarded unexpected data source response")
            return
        }

        val item = NotificationStore.Item(
            uid = attrs.uid,
            category = categoryFor(attrs.uid),
            appIdentifier = attrs.appIdentifier,
            title = attrs.title,
            message = attrs.message,
            canDismiss = dismissible.getOrDefault(attrs.uid, false),
            preExisting = preExisting.getOrDefault(attrs.uid, false),
            receivedAt = System.currentTimeMillis()
        )
        // NOTE: deliberately logs no title/message.
        Log.i(tag, "attributes for uid=${attrs.uid} app=${attrs.appIdentifier}")

        NotificationStore.upsert(item)
        runCatching { onNotification(item) }
    }

    /** Categories and dismissibility, remembered from the Source event. */
    private val categories = HashMap<Int, String>()
    private val dismissible = HashMap<Int, Boolean>()

    private fun categoryFor(uid: Int) = categories[uid] ?: "Other"

    // ---- P2-005: dismiss ---------------------------------------------------

    /**
     * Dismiss a notification on the iPhone (Perform Notification Action →
     * negative). Does not cross the FuseMind custom service; `F0000002` is
     * reserved and unused.
     *
     * @return false if the notification is not dismissible or the link is down.
     */
    fun dismiss(uid: Int): Boolean {
        val raw = rawUids[uid] ?: return false
        val cp = controlPoint ?: return false
        val g = gatt ?: return false
        if (dismissible[uid] != true) {
            Log.i(tag, "uid=$uid advertises no negative action; not dismissible")
            return false
        }
        val command = Ancs.buildPerformAction(raw, Ancs.ACTION_NEGATIVE)
        queue.enqueue("dismiss:$uid") { writeCharacteristic(g, cp, command) }
        // Optimistically clear locally; a Removed event will confirm.
        NotificationStore.remove(uid)
        return true
    }

    // ---- Helpers -----------------------------------------------------------

    private fun writeCharacteristic(
        g: BluetoothGatt, c: BluetoothGattCharacteristic, data: ByteArray
    ): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.value = data
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                g.writeCharacteristic(c)
            }
        }
    } catch (e: SecurityException) {
        Log.w(tag, "write denied: missing BLUETOOTH_CONNECT")
        false
    }

    private fun shortName(uuid: String) = when {
        uuid.startsWith("9fbf120d", true) -> "NotificationSource"
        uuid.startsWith("22eac6e9", true) -> "DataSource"
        uuid.startsWith("69d1d8f3", true) -> "ControlPoint"
        else -> uuid.take(8)
    }

    companion object {
        /** ANCS Data Source replies fragment; a large MTU means fewer packets. */
        const val PREFERRED_MTU = 517

        /** Backoff schedule. Fast at first (a transient drop), then patient. */
        val BACKOFF_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 20_000, 30_000)

        /**
         * How long a link must hold before backoff resets. Shorter than this and
         * a flapping link resets to the 1s floor on every cycle and hammers the
         * iPhone instead of backing away.
         */
        const val STABLE_AFTER_MS = 30_000L

        /**
         * Liveness check interval. Long enough that a normal backoff sequence
         * completes without interference, short enough that a wedged consumer
         * recovers within a minute rather than staying dead until someone looks.
         */
        const val WATCHDOG_INTERVAL_MS = 60_000L
    }
}
