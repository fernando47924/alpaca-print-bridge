package com.alpacabos.printbridge.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.DateUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.alpacabos.printbridge.PrintBridgeService
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.preview.PreviewEntry
import com.alpacabos.printbridge.preview.PreviewRegistry

/**
 * Shows a print preview with navigation through history and reprint
 * capability.
 *
 * Two modes:
 *  - "Latest" mode (no EXTRA_JOB_ID): shows the most recent preview
 *    and auto-refreshes every 2 seconds while the activity is visible.
 *    The user can swipe / tap Next to walk back through history; once
 *    they navigate away from "latest," auto-refresh pauses to avoid
 *    yanking the view back.
 *  - "Specific job" mode (EXTRA_JOB_ID set): pinned to that job and
 *    its neighbors. No auto-refresh — the entry doesn't change.
 *
 * Navigation:
 *  - Tap Previous → older entry
 *  - Tap Next → newer entry
 *  - Swipe left → newer (next)  [thumb sweeps right-to-left = "go forward"]
 *  - Swipe right → older (previous)
 *
 * Reprint:
 *  - Tap "Print Again" → enqueue 1 copy of the current entry's item
 *  - Long-press "Print Again" → quantity dialog → enqueue N copies
 */
class PreviewActivity : Activity() {

    private lateinit var titleText: TextView
    private lateinit var statusText: TextView
    private lateinit var positionText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var previewScroll: ScrollView
    private lateinit var navRow: LinearLayout
    private lateinit var prevButton: Button
    private lateinit var nextButton: Button
    private lateinit var refreshButton: Button
    private lateinit var historyButton: Button
    private lateinit var reprintButton: Button

    /**
     * Snapshot of the entries we're navigating. Captured once on
     * onResume so [PreviewRegistry] mutations during navigation don't
     * confuse the index. Newest-first ordering matches the registry.
     */
    private var snapshot: List<PreviewEntry> = emptyList()

    /** Index into [snapshot]. 0 = latest. */
    private var currentIndex: Int = 0

    /** Whether the user explicitly navigated to a specific entry —
     *  if true, suppress auto-refresh. */
    private var manuallyNavigated: Boolean = false

    /** Whether we were launched with a specific job id (vs "latest"). */
    private var pinnedJobId: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!manuallyNavigated && pinnedJobId == null) {
                // Re-snapshot to pick up new prints; reset to index 0
                // so user always sees the latest.
                refreshSnapshot()
                currentIndex = 0
                showCurrent()
            }
            handler.postDelayed(this, 2_000)
        }
    }

    /** Detects horizontal swipes to navigate prev/next. */
    private lateinit var gestureDetector: GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)

        titleText = findViewById(R.id.titleText)
        statusText = findViewById(R.id.statusText)
        positionText = findViewById(R.id.positionText)
        previewImage = findViewById(R.id.previewImage)
        previewScroll = findViewById(R.id.previewScroll)
        navRow = findViewById(R.id.navRow)
        prevButton = findViewById(R.id.prevButton)
        nextButton = findViewById(R.id.nextButton)
        refreshButton = findViewById(R.id.refreshButton)
        historyButton = findViewById(R.id.historyButton)
        reprintButton = findViewById(R.id.reprintButton)

        pinnedJobId = intent.getStringExtra(EXTRA_JOB_ID)

        prevButton.setOnClickListener { navigate(+1) }   // older = higher index
        nextButton.setOnClickListener { navigate(-1) }   // newer = lower index
        refreshButton.setOnClickListener {
            manuallyNavigated = false
            refreshSnapshot()
            currentIndex = 0
            showCurrent()
        }
        historyButton.setOnClickListener {
            startActivity(android.content.Intent(this, PreviewHistoryActivity::class.java))
        }

        // Tap reprint: 1 copy. Long-press reprint: quantity dialog.
        // Both return Boolean for click handlers — true means "I
        // handled it"; for long-click that suppresses the regular tap.
        reprintButton.setOnClickListener { reprintCurrent(copies = 1) }
        reprintButton.setOnLongClickListener {
            askQuantityAndReprint()
            true
        }

        // Swipe gestures on the scroll view. We attach the listener to
        // the scroll view (not the image) because the image is wrapped
        // and may not extend across the full visible area.
        gestureDetector = GestureDetector(this, SwipeDetector(
            onSwipeLeft = { navigate(-1) },   // swipe left = next (newer-direction not quite, see below)
            onSwipeRight = { navigate(+1) },  // swipe right = previous
        ))
        // Note on swipe semantics: Android conventions vary. We chose
        // "swipe right = older" because it matches the visual mental
        // model of dragging the OLD content INTO view from the right
        // edge. Same as iOS Photos navigation.
        previewScroll.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            // Don't consume — let ScrollView handle vertical scroll.
            false
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSnapshot()
        // Pin to the requested job if we have one; otherwise start at
        // the latest.
        currentIndex = if (pinnedJobId != null) {
            snapshot.indexOfFirst { it.jobId == pinnedJobId }.coerceAtLeast(0)
        } else {
            0
        }
        showCurrent()
        // Auto-refresh only in "latest" mode AND only when user hasn't
        // navigated. Specific-job mode is read-only.
        if (pinnedJobId == null) {
            handler.postDelayed(refreshRunnable, 2_000)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    private fun refreshSnapshot() {
        snapshot = PreviewRegistry.all()
    }

    /** Move [delta] entries through the snapshot. +1 = older, -1 = newer. */
    private fun navigate(delta: Int) {
        if (snapshot.isEmpty()) return
        val newIndex = (currentIndex + delta).coerceIn(0, snapshot.size - 1)
        if (newIndex == currentIndex) return  // already at the boundary
        currentIndex = newIndex
        manuallyNavigated = true
        showCurrent()
    }

    private fun showCurrent() {
        if (snapshot.isEmpty()) {
            previewImage.setImageBitmap(null)
            titleText.text = getString(R.string.preview_title)
            statusText.text = getString(R.string.preview_empty)
            positionText.visibility = View.GONE
            navRow.visibility = View.GONE
            reprintButton.isEnabled = false
            return
        }

        val entry = snapshot[currentIndex]
        previewImage.setImageBitmap(entry.bitmap)
        titleText.text = entry.item.itemName.ifBlank { getString(R.string.preview_title) }

        val ageText = DateUtils.getRelativeTimeSpanString(
            entry.createdMs,
            System.currentTimeMillis(),
            DateUtils.SECOND_IN_MILLIS,
        )
        val price = entry.item.price?.let { "$$it" } ?: ""
        val sku = entry.item.sku?.let { "SKU: $it" } ?: ""
        statusText.text = listOfNotNull(
            entry.tagSize.label,
            entry.templateId,
            price.takeIf { it.isNotBlank() },
            sku.takeIf { it.isNotBlank() },
            ageText.toString(),
        ).joinToString("  •  ")

        // Position indicator + nav row visibility: only meaningful
        // when there's more than one entry to navigate.
        if (snapshot.size > 1) {
            positionText.visibility = View.VISIBLE
            positionText.text = getString(R.string.preview_position, currentIndex + 1, snapshot.size)
            navRow.visibility = View.VISIBLE
            // Disable nav buttons at the boundaries — visual feedback
            // that there's nothing further in that direction.
            prevButton.isEnabled = currentIndex < snapshot.size - 1
            nextButton.isEnabled = currentIndex > 0
        } else {
            positionText.visibility = View.GONE
            navRow.visibility = View.GONE
        }
        reprintButton.isEnabled = true
    }

    private fun reprintCurrent(copies: Int) {
        if (snapshot.isEmpty()) return
        val entry = snapshot[currentIndex]
        val service = PrintBridgeService.instance
        if (service == null) {
            Toast.makeText(this, R.string.preview_reprint_failed, Toast.LENGTH_LONG).show()
            return
        }
        // Dispatch based on whether the original print used the
        // synthetic simple-text template. The discriminator is the
        // template id "__simple-text__" which only the simple-text
        // path uses. Without this branch, reprinting a simple-text
        // entry goes through the regular LabelItem path, which lays
        // out the text using the active template (item name + price +
        // barcode + SKU) — completely different from what the user saw.
        val jobId = if (entry.templateId == SIMPLE_TEXT_TEMPLATE_ID) {
            // The original text is in extra["note"] (matching what
            // printSimpleText put there). Falls back to itemName for
            // older entries that may not have the extra map populated.
            val text = entry.item.extra["note"] ?: entry.item.itemName
            service.printSimpleText(text, entry.tagSize, copies)
        } else {
            service.reprintLabel(entry.item, entry.tagSize, copies)
        }
        if (jobId == null) {
            Toast.makeText(this, R.string.preview_reprint_failed, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, getString(R.string.preview_reprint_queued, copies), Toast.LENGTH_SHORT).show()
    }

    private fun askQuantityAndReprint() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("1")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.preview_reprint_quantity_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { dialog, _ ->
                val n = input.text.toString().toIntOrNull()?.coerceIn(1, 100) ?: 1
                reprintCurrent(copies = n)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.dismiss() }
            .show()
    }

    /**
     * Detects flat horizontal swipes and ignores vertical drags so the
     * containing ScrollView still scrolls normally for tall previews.
     */
    private class SwipeDetector(
        private val onSwipeLeft: () -> Unit,
        private val onSwipeRight: () -> Unit,
    ) : GestureDetector.SimpleOnGestureListener() {

        // 100dp horizontal travel + 40% horizontal-vs-vertical bias
        // before we count it as a swipe. Tuned by feel.
        private val MIN_DISTANCE = 100
        private val MAX_VERTICAL = 200

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float,
        ): Boolean {
            if (e1 == null) return false
            val dx = e2.x - e1.x
            val dy = e2.y - e1.y
            if (Math.abs(dx) < MIN_DISTANCE) return false
            if (Math.abs(dy) > MAX_VERTICAL) return false
            if (dx < 0) onSwipeLeft() else onSwipeRight()
            return true
        }
    }

    companion object {
        const val EXTRA_JOB_ID = "job_id"
        /** Matches the synthetic template id used by
         *  [PrintBridgeService.printSimpleText]. Used as the
         *  discriminator on reprint to route through the right path. */
        const val SIMPLE_TEXT_TEMPLATE_ID = "__simple-text__"
    }
}
