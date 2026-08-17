package app.fusemind.wearos.ancs

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.ArrayDeque

/**
 * GattQueue.kt — serializes Android GATT operations, one in flight at a time.
 *
 * **Why this exists.** Android's BluetoothGatt allows exactly ONE operation in
 * flight. Issue a second before the first calls back and it is silently dropped
 * — no exception, no error code, just nothing. That is precisely what broke the
 * ANCS feasibility spike: the Get-Notification-Attributes write collided with
 * descriptor writes and the attributes never arrived. See ADR-002 and
 * docs/issues/phase-2-notifications.md.
 *
 * Every GATT call (MTU request, service discovery, descriptor write,
 * characteristic write) must go through here, and the corresponding callback
 * must call [operationComplete].
 *
 * A watchdog releases the queue if a callback never arrives, so one lost
 * response cannot wedge the consumer forever — a real risk over BLE.
 *
 * Confined to a single Handler thread, so no locking is required.
 *
 * Apache-2.0 © FuseMind contributors
 */
class GattQueue(
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val timeoutMs: Long = OPERATION_TIMEOUT_MS,
    private val onTimeout: (String) -> Unit = {}
) {
    private val tag = "FuseMindAncs"

    /** One queued unit of work. [run] returns false if the call failed to start. */
    private data class Op(val name: String, val run: () -> Boolean)

    private val pending = ArrayDeque<Op>()
    private var inFlight: Op? = null

    private val watchdog = Runnable {
        val op = inFlight
        if (op != null) {
            Log.w(tag, "GATT op '${op.name}' timed out after ${timeoutMs}ms; releasing queue")
            inFlight = null
            onTimeout(op.name)
            drain()
        }
    }

    /**
     * Enqueue a GATT operation. [run] should perform exactly one BluetoothGatt
     * call and return its boolean result.
     */
    fun enqueue(name: String, run: () -> Boolean) {
        handler.post {
            pending.addLast(Op(name, run))
            drain()
        }
    }

    /**
     * Signal that the in-flight operation finished (call from its GATT callback).
     * Safe to call spuriously — an unmatched completion is ignored.
     */
    fun operationComplete() {
        handler.post {
            if (inFlight == null) return@post
            handler.removeCallbacks(watchdog)
            inFlight = null
            drain()
        }
    }

    /** Drop everything; used on disconnect so a new session starts clean. */
    fun clear() {
        handler.post {
            handler.removeCallbacks(watchdog)
            pending.clear()
            inFlight = null
        }
    }

    private fun drain() {
        if (inFlight != null) return
        val next = pending.pollFirst() ?: return
        inFlight = next

        val started = try {
            next.run()
        } catch (e: SecurityException) {
            // BLUETOOTH_CONNECT revoked mid-session. Not fatal to the queue.
            Log.w(tag, "GATT op '${next.name}' denied: missing permission")
            false
        } catch (e: IllegalStateException) {
            Log.w(tag, "GATT op '${next.name}' failed: ${e.javaClass.simpleName}")
            false
        }

        if (!started) {
            // The call never dispatched, so no callback is coming. Move on
            // rather than waiting out the full watchdog.
            Log.w(tag, "GATT op '${next.name}' did not start; skipping")
            inFlight = null
            drain()
            return
        }
        handler.postDelayed(watchdog, timeoutMs)
    }

    companion object {
        /**
         * Generous enough for a Control Point round-trip over a busy link, short
         * enough that a wedged queue recovers while the user is still looking at
         * the watch.
         */
        const val OPERATION_TIMEOUT_MS = 8_000L
    }
}
