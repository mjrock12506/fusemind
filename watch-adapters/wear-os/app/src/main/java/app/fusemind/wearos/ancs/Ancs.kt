package app.fusemind.wearos.ancs

import java.util.UUID

/**
 * Ancs.kt — Apple Notification Center Service protocol constants and parsers.
 *
 * Spec: Apple "ANCS Specification". Every UUID and layout here is fixed by
 * Apple; none of it is ours to change.
 *
 * Roles (see docs/adr/ADR-002-ancs-watch-consumer.md): the **iPhone** is the
 * GATT *server* (Notification Provider) and **this watch** is the GATT *client*
 * (Notification Consumer). That is the reverse of the FuseMind custom service in
 * docs/ble-protocol.md, where the watch is the server. The watch holds both
 * roles at once; they are independent.
 *
 * Ported from spikes/ancs-consumer-android (throwaway probe), with the fixes the
 * spike proved were needed: multi-packet Data Source reassembly, and the
 * Perform Notification Action command used for dismissal.
 *
 * Apache-2.0 © FuseMind contributors
 */
object Ancs {

    // ---- Service + characteristics (fixed by Apple) ------------------------

    val SERVICE: UUID             = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val NOTIFICATION_SOURCE: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD") // Notify
    val CONTROL_POINT: UUID       = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9") // Write
    val DATA_SOURCE: UUID         = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB") // Notify

    /** Standard Client Characteristic Configuration Descriptor (subscribe). */
    val CCCD: UUID                = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    // ---- Notification Source: EventID (byte 0) -----------------------------

    const val EVENT_ADDED    = 0
    const val EVENT_MODIFIED = 1
    const val EVENT_REMOVED  = 2

    fun eventName(id: Int) = when (id) {
        EVENT_ADDED -> "Added"; EVENT_MODIFIED -> "Modified"; EVENT_REMOVED -> "Removed"
        else -> "Event$id"
    }

    // ---- Notification Source: EventFlags (byte 1), a bitmask ---------------

    const val FLAG_SILENT          = 0x01
    const val FLAG_IMPORTANT       = 0x02
    /** The notification already existed before we subscribed — a backlog item. */
    const val FLAG_PRE_EXISTING    = 0x04
    const val FLAG_POSITIVE_ACTION = 0x08
    /** The notification can be dismissed (this is what P2-005 acts on). */
    const val FLAG_NEGATIVE_ACTION = 0x10

    // ---- Notification Source: CategoryID (byte 2) --------------------------

    const val CATEGORY_INCOMING_CALL = 1

    fun categoryName(id: Int) = when (id) {
        0 -> "Other"; 1 -> "IncomingCall"; 2 -> "MissedCall"; 3 -> "Voicemail"
        4 -> "Social"; 5 -> "Schedule"; 6 -> "Email"; 7 -> "News"
        8 -> "HealthAndFitness"; 9 -> "BusinessAndFinance"; 10 -> "Location"
        11 -> "Entertainment"; else -> "Category$id"
    }

    // ---- Control Point CommandIDs -----------------------------------------

    const val CMD_GET_NOTIFICATION_ATTRIBUTES = 0x00
    const val CMD_PERFORM_NOTIFICATION_ACTION = 0x02

    /** ActionIDs for CMD_PERFORM_NOTIFICATION_ACTION. */
    const val ACTION_POSITIVE = 0x00
    const val ACTION_NEGATIVE = 0x01   // "clear/dismiss"

    // ---- Attribute IDs -----------------------------------------------------

    const val ATTR_APP_IDENTIFIER = 0x00 // no length parameter
    const val ATTR_TITLE          = 0x01 // needs a 2-byte max length
    const val ATTR_MESSAGE        = 0x03 // needs a 2-byte max length

    /**
     * Max bytes we request per text attribute.
     *
     * Kept modest on purpose: a watch shows a couple of lines, and every extra
     * byte is another Data Source packet to reassemble over BLE. Marketing mail
     * bodies can run to kilobytes.
     */
    const val MAX_ATTR_LEN = 256

    // ---- Notification Source parsing ---------------------------------------

    /** One 8-byte Notification Source tuple. */
    data class SourceEvent(
        val eventId: Int,
        val eventFlags: Int,
        val categoryId: Int,
        val categoryCount: Int,
        val uid: Int,           // 32-bit, little-endian
        val rawUid: ByteArray   // the 4 UID bytes verbatim, to echo to Control Point
    ) {
        val isPreExisting: Boolean get() = eventFlags and FLAG_PRE_EXISTING != 0
        val isImportant:   Boolean get() = eventFlags and FLAG_IMPORTANT != 0
        val isSilent:      Boolean get() = eventFlags and FLAG_SILENT != 0
        val canDismiss:    Boolean get() = eventFlags and FLAG_NEGATIVE_ACTION != 0

        /**
         * Safe to log: carries NO notification content, only routing metadata.
         * Never build a log string that includes title or message — see the hard
         * rule in docs/issues/phase-2-notifications.md.
         */
        override fun toString() =
            "${eventName(eventId)} ${categoryName(categoryId)} uid=$uid " +
            "flags=0x%02X count=$categoryCount".format(eventFlags)

        // data class + ByteArray: equals/hashCode must be by uid, not array identity.
        override fun equals(other: Any?) = other is SourceEvent && other.uid == uid
        override fun hashCode() = uid
    }

    /** Parse the 8-byte Notification Source payload. Returns null if malformed. */
    fun parseSource(b: ByteArray): SourceEvent? {
        if (b.size < 8) return null
        val uid = (b[4].toInt() and 0xFF) or
                  ((b[5].toInt() and 0xFF) shl 8) or
                  ((b[6].toInt() and 0xFF) shl 16) or
                  ((b[7].toInt() and 0xFF) shl 24)
        return SourceEvent(
            eventId       = b[0].toInt() and 0xFF,
            eventFlags    = b[1].toInt() and 0xFF,
            categoryId    = b[2].toInt() and 0xFF,
            categoryCount = b[3].toInt() and 0xFF,
            uid           = uid,
            rawUid        = b.copyOfRange(4, 8)
        )
    }

    // ---- Control Point command builders ------------------------------------

    /**
     * "Get Notification Attributes": asks for AppIdentifier, Title, Message.
     * Layout: 0x00, uid[4 LE], 0x00, 0x01, len[2 LE], 0x03, len[2 LE].
     */
    fun buildGetAttributes(rawUid: ByteArray, maxLen: Int = MAX_ATTR_LEN): ByteArray {
        val lo = (maxLen and 0xFF).toByte()
        val hi = ((maxLen shr 8) and 0xFF).toByte()
        return byteArrayOf(
            CMD_GET_NOTIFICATION_ATTRIBUTES.toByte(),
            rawUid[0], rawUid[1], rawUid[2], rawUid[3],
            ATTR_APP_IDENTIFIER.toByte(),
            ATTR_TITLE.toByte(), lo, hi,
            ATTR_MESSAGE.toByte(), lo, hi
        )
    }

    /**
     * "Perform Notification Action" — how the watch dismisses (P2-005).
     * Layout: 0x02, uid[4 LE], actionId(1).
     *
     * Only valid when the notification advertised the matching action flag; iOS
     * rejects the write otherwise, which is why callers check [SourceEvent.canDismiss].
     */
    fun buildPerformAction(rawUid: ByteArray, actionId: Int = ACTION_NEGATIVE): ByteArray =
        byteArrayOf(
            CMD_PERFORM_NOTIFICATION_ACTION.toByte(),
            rawUid[0], rawUid[1], rawUid[2], rawUid[3],
            actionId.toByte()
        )

    // ---- Data Source reassembly --------------------------------------------

    /** A fully-assembled attribute response for one notification UID. */
    data class Attributes(
        val uid: Int,
        val appIdentifier: String?,
        val title: String?,
        val message: String?
    )

    /**
     * Accumulates Data Source packets until a complete attribute response is
     * available.
     *
     * iOS fragments the reply across multiple notifications whenever the payload
     * exceeds the MTU — a long email body always does. Parsing each packet on its
     * own yields garbage, so we buffer and only parse once every requested
     * attribute is present. This was the single biggest correctness gap in the
     * spike's approach.
     *
     * Not thread-safe by itself; [AncsConsumer] confines it to the GATT callback
     * thread.
     */
    class DataSourceAssembler {
        private val buffer = ArrayList<Byte>(512)

        fun reset() = buffer.clear()

        /**
         * Feed one Data Source packet.
         * @return the parsed [Attributes] once complete, or null if more packets
         *         are still needed.
         */
        fun feed(packet: ByteArray): Attributes? {
            for (b in packet) buffer.add(b)
            val bytes = buffer.toByteArray()
            val parsed = tryParse(bytes) ?: return null
            buffer.clear()
            return parsed
        }

        /**
         * Attempt a full parse. Returns null while the buffer is still short of a
         * complete response — that is the normal "need more packets" path, not an
         * error.
         *
         * Layout: CommandID(1), uid[4], then repeating
         *         {AttrID(1), len[2 LE], value[len]}.
         */
        private fun tryParse(b: ByteArray): Attributes? {
            if (b.size < 5) return null
            if ((b[0].toInt() and 0xFF) != CMD_GET_NOTIFICATION_ATTRIBUTES) {
                // Not an attribute response (or the stream desynced). Drop it
                // rather than accumulating garbage forever.
                return Attributes(uid = -1, appIdentifier = null, title = null, message = null)
            }
            val uid = (b[1].toInt() and 0xFF) or
                      ((b[2].toInt() and 0xFF) shl 8) or
                      ((b[3].toInt() and 0xFF) shl 16) or
                      ((b[4].toInt() and 0xFF) shl 24)

            var app: String? = null
            var title: String? = null
            var message: String? = null
            var seen = 0

            var i = 5
            while (i + 3 <= b.size) {
                val attrId = b[i].toInt() and 0xFF
                val len = (b[i + 1].toInt() and 0xFF) or ((b[i + 2].toInt() and 0xFF) shl 8)
                i += 3
                if (i + len > b.size) return null   // value not fully arrived yet
                val value = String(b, i, len, Charsets.UTF_8)
                i += len
                seen++
                when (attrId) {
                    ATTR_APP_IDENTIFIER -> app = value
                    ATTR_TITLE          -> title = value
                    ATTR_MESSAGE        -> message = value
                }
            }

            // We request exactly three attributes, so the response is complete
            // once three have been decoded.
            if (seen < 3) return null
            return Attributes(uid, app, title, message)
        }
    }
}
