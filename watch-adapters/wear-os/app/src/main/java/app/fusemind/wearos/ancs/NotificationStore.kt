package app.fusemind.wearos.ancs

/**
 * NotificationStore.kt — the watch's in-memory view of the iPhone's notifications.
 *
 * Deliberately **in-memory only**. Notification bodies are the most sensitive
 * data this product handles (one bench session captured OTPs, 2FA codes and bank
 * messages), so nothing is persisted to disk and nothing outlives the process.
 * See the hard rule in docs/issues/phase-2-notifications.md.
 *
 * Thread-safe: written from the GATT callback thread, read from the UI thread.
 *
 * Apache-2.0 © FuseMind contributors
 */
object NotificationStore {

    /** Priority assigned by the agent, or by the local heuristic fallback. */
    enum class Priority { HIGH, MEDIUM, LOW }

    data class Item(
        val uid: Int,
        val category: String,
        val appIdentifier: String?,
        val title: String?,
        val message: String?,
        val canDismiss: Boolean,
        val preExisting: Boolean,
        val receivedAt: Long,
        val priority: Priority = Priority.MEDIUM
    ) {
        /** App name for display: "com.google.Gmail" -> "Gmail". */
        val displayApp: String
            get() = appIdentifier?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
                ?: "Unknown"
    }

    private val items = LinkedHashMap<Int, Item>()
    private val listeners = mutableListOf<() -> Unit>()

    /**
     * Cap on retained notifications. The iPhone replays its entire backlog on
     * every subscribe — 60+ arrived in about one second on the bench — and a
     * watch has neither the screen nor the memory to justify keeping them all.
     */
    private const val MAX_ITEMS = 100

    @Synchronized
    fun upsert(item: Item) {
        items[item.uid] = item
        while (items.size > MAX_ITEMS) {
            val oldest = items.keys.firstOrNull() ?: break
            items.remove(oldest)
        }
        notifyListeners()
    }

    /** Update priority in place, leaving content untouched. */
    @Synchronized
    fun setPriority(uid: Int, priority: Priority) {
        val existing = items[uid] ?: return
        if (existing.priority == priority) return
        items[uid] = existing.copy(priority = priority)
        notifyListeners()
    }

    @Synchronized
    fun remove(uid: Int) {
        if (items.remove(uid) != null) notifyListeners()
    }

    @Synchronized
    fun clear() {
        if (items.isEmpty()) return
        items.clear()
        notifyListeners()
    }

    @Synchronized
    fun get(uid: Int): Item? = items[uid]

    /** Newest first — the order the watch UI renders. */
    @Synchronized
    fun snapshot(): List<Item> = items.values.sortedByDescending { it.receivedAt }

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun addListener(listener: () -> Unit) { listeners.add(listener) }

    @Synchronized
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    private fun notifyListeners() {
        // Copy first: a listener may remove itself while being invoked.
        for (l in listeners.toList()) {
            runCatching { l() }
        }
    }
}
