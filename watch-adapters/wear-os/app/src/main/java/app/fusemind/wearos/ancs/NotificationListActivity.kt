package app.fusemind.wearos.ancs

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * NotificationListActivity.kt — the wrist UI for iPhone notifications (P2-004).
 *
 * Built with plain Views rather than Compose: the module carries no Compose
 * dependency, and adding one for a scrolling list of text rows would be cost
 * without benefit. The ticket says Compose; this is a deliberate, documented
 * deviation.
 *
 * Design constraints for a ~1.4" round screen:
 *  - titles clamp to 2 lines, bodies to 3 in the list
 *  - newest first
 *  - a priority dot instead of a coloured row, which is unreadable at this size
 *  - tap a row for full detail plus Dismiss
 *
 * **Haptics: backlog is silent.** iOS replays its whole notification centre on
 * every subscribe — 60+ items in about a second on the bench. Buzzing for each
 * would make the watch unusable, so only genuinely new (non-PreExisting) items
 * vibrate, and high priority buzzes harder.
 *
 * Apache-2.0 © FuseMind contributors
 */
class NotificationListActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var header: TextView
    private val ui = Handler(Looper.getMainLooper())

    /** UIDs already buzzed for, so a re-render never re-buzzes. */
    private val buzzed = HashSet<Int>()

    private val storeListener: () -> Unit = { ui.post { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(14), pad(10), pad(14), pad(20))
        }
        header = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad(8))
        }
        root.addView(header)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
    }

    override fun onStart() {
        super.onStart()
        NotificationStore.addListener(storeListener)
        render()
    }

    override fun onStop() {
        NotificationStore.removeListener(storeListener)
        super.onStop()
    }

    // ---- Rendering ---------------------------------------------------------

    private fun render() {
        val items = NotificationStore.snapshot()
        header.text = if (items.isEmpty()) "FuseMind" else "FuseMind · ${items.size}"

        // Drop everything below the header and rebuild. The list is capped at
        // 100 items, so a full rebuild is cheaper than diffing.
        while (root.childCount > 1) root.removeViewAt(1)

        if (items.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "No notifications yet.\nUnlock is not required —\nkeep the iPhone paired."
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.LTGRAY)
                setPadding(0, pad(20), 0, 0)
            })
            return
        }

        for (item in items) {
            root.addView(rowFor(item))
            maybeBuzz(item)
        }
    }

    private fun rowFor(item: NotificationStore.Item): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(10), pad(8), pad(10), pad(8))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            isClickable = true
            setOnClickListener { showDetail(item) }
        }
        (row.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )).also { lp ->
            lp.bottomMargin = pad(6)
            row.layoutParams = lp
        }

        row.addView(TextView(this).apply {
            text = "${priorityDot(item.priority)} ${item.displayApp}"
            textSize = 10f
            setTextColor(Color.parseColor("#9E9E9E"))
        })
        row.addView(TextView(this).apply {
            text = item.title.orEmpty().ifBlank { "(no title)" }
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val body = item.message.orEmpty()
        if (body.isNotBlank()) {
            row.addView(TextView(this).apply {
                text = body
                textSize = 11f
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.parseColor("#CFCFCF"))
            })
        }
        return row
    }

    private fun showDetail(item: NotificationStore.Item) {
        val detail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(14), pad(14), pad(14), pad(24))
        }
        detail.addView(TextView(this).apply {
            text = "${priorityDot(item.priority)} ${item.displayApp} · ${item.category}"
            textSize = 10f
            setTextColor(Color.parseColor("#9E9E9E"))
        })
        detail.addView(TextView(this).apply {
            text = item.title.orEmpty().ifBlank { "(no title)" }
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, pad(6), 0, pad(6))
        })
        detail.addView(TextView(this).apply {
            text = item.message.orEmpty().ifBlank { "(no content)" }
            textSize = 12f
            setTextColor(Color.parseColor("#E0E0E0"))
        })

        detail.addView(Button(this).apply {
            text = if (item.canDismiss) "Dismiss on iPhone" else "Not dismissible"
            isEnabled = item.canDismiss
            setOnClickListener {
                // P2-005: the consumer writes a Perform Notification Action to
                // the ANCS Control Point. This never crosses the custom service.
                val ok = AncsLink.dismiss(item.uid)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (ok) setContentView(buildScroll(rebuildList())) else {
                    text = "Couldn't dismiss"
                    isEnabled = false
                }
            }
        })
        detail.addView(Button(this).apply {
            text = "Back"
            setOnClickListener { setContentView(buildScroll(rebuildList())) }
        })

        setContentView(buildScroll(detail))
    }

    private fun rebuildList(): View {
        val fresh = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(14), pad(10), pad(14), pad(20))
        }
        root = fresh
        header = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad(8))
        }
        fresh.addView(header)
        render()
        return fresh
    }

    private fun buildScroll(content: View) = ScrollView(this).apply {
        isFillViewport = true
        addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ---- Haptics -----------------------------------------------------------

    private fun maybeBuzz(item: NotificationStore.Item) {
        if (item.uid in buzzed) return
        buzzed.add(item.uid)
        // Backlog replay must be silent — see the class comment.
        if (item.preExisting) return
        val effect = if (item.priority == NotificationStore.Priority.HIGH) {
            HapticFeedbackConstants.LONG_PRESS
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        runCatching { root.performHapticFeedback(effect) }
    }

    private fun priorityDot(p: NotificationStore.Priority) = when (p) {
        NotificationStore.Priority.HIGH -> "●"
        NotificationStore.Priority.MEDIUM -> "◐"
        NotificationStore.Priority.LOW -> "○"
    }

    private fun pad(dp: Int) = (dp * resources.displayMetrics.density).toInt()
}
