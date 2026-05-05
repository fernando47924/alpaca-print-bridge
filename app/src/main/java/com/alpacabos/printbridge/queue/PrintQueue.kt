package com.alpacabos.printbridge.queue

import android.util.Log
import com.alpacabos.printbridge.label.BitmapLabelRenderer
import com.alpacabos.printbridge.label.LabelRequest
import com.alpacabos.printbridge.label.PrintResult
import com.alpacabos.printbridge.label.RenderDefaults
import com.alpacabos.printbridge.usb.PrinterException
import com.alpacabos.printbridge.usb.Sp310UsbDriver
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background print queue.
 *
 * Why a queue instead of printing inline?
 *   1. The HTTP request handler returns immediately so the AlpacaBOS web
 *      app doesn't block on USB I/O (~150-300ms per label on the SP310).
 *   2. If the printer is offline (out of paper, unplugged), jobs are held
 *      and replayed when the user fixes the issue rather than dropped.
 *   3. Retries are isolated to a single worker thread, eliminating the
 *      need for synchronization on the USB driver.
 *
 * Capacity: the queue is bounded at [MAX_QUEUE_SIZE]. When full, the
 * oldest pending job is dropped — a print job is more "perishable" than
 * most queued work, since a stale price tag is worse than no tag at all.
 */
class PrintQueue(
    private val driver: Sp310UsbDriver,
    private val renderDefaults: () -> RenderDefaults,
    private val context: android.content.Context? = null,
    private val onJobUpdate: (JobStatus) -> Unit = {},
) {

    private val queue = LinkedBlockingDeque<Job>(MAX_QUEUE_SIZE)
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    /** Snapshot of recent job statuses, indexed by jobId. Used by /status endpoint. */
    private val statusMap = mutableMapOf<String, JobStatus>()
    private val statusLock = Any()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread(::workerLoop, "PrintQueue").also {
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "Print queue started")
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    /**
     * Enqueue a print job. Returns the assigned jobId immediately; actual
     * printing happens asynchronously on the worker thread. Status can be
     * polled via [statusOf].
     */
    fun submit(request: LabelRequest): String {
        return enqueueJob(
            Job(
                id = UUID.randomUUID().toString(),
                request = request,
                attempt = 0,
            )
        )
    }

    /**
     * Like [submit] but pins a specific template for this job
     * regardless of what the user's active selection is. Used by
     * simple-text prints which build a synthetic template at runtime.
     */
    fun submitWithTemplate(
        request: LabelRequest,
        template: com.alpacabos.printbridge.label.template.LabelTemplate,
    ): String {
        return enqueueJob(
            Job(
                id = UUID.randomUUID().toString(),
                request = request,
                attempt = 0,
                pinnedTemplate = template,
            )
        )
    }

    private fun enqueueJob(job: Job): String {
        // If the queue is full, drop the oldest pending job.
        if (!queue.offerLast(job)) {
            val dropped = queue.pollFirst()
            if (dropped != null) {
                updateStatus(JobStatus(dropped.id, JobState.DROPPED, "Queue overflow", labelsAttempted = dropped.totalLabels(), labelsPrinted = 0))
            }
            queue.offerLast(job)  // should always succeed now
        }
        updateStatus(JobStatus(job.id, JobState.QUEUED, "Queued", labelsAttempted = job.totalLabels(), labelsPrinted = 0))
        return job.id
    }

    fun statusOf(jobId: String): JobStatus? = synchronized(statusLock) { statusMap[jobId] }

    fun queueDepth(): Int = queue.size

    /**
     * Snapshot of all known jobs (queued, in-progress, and recent
     * history), ordered by lastUpdatedMs DESC so newest activity comes
     * first. The list is a defensive copy — callers can iterate
     * without worrying about concurrent updates.
     *
     * Note: the underlying [statusMap] is bounded at [MAX_STATUS_HISTORY]
     * so this list is also bounded; older done/failed jobs roll off
     * automatically.
     */
    fun listJobs(): List<JobStatus> = synchronized(statusLock) {
        statusMap.values.sortedByDescending { it.lastUpdatedMs }
    }

    /**
     * Cancel a queued job. Behavior depends on current state:
     *   - QUEUED: removed from the BlockingDeque before the worker
     *     picks it up; status set to CANCELLED.
     *   - PRINTING: cannot be cancelled — the USB write is in flight
     *     and interrupting it could leave the printer in an undefined
     *     state. Returns false.
     *   - DONE/FAILED/DROPPED/CANCELLED: no-op for the queue itself,
     *     but we keep the entry in [statusMap] until the user explicitly
     *     deletes it via [removeJob].
     *
     * @return true if the job was successfully cancelled (was in QUEUED
     *   state and removed from the deque); false otherwise.
     */
    fun cancelJob(jobId: String): Boolean {
        val current = synchronized(statusLock) { statusMap[jobId] } ?: return false
        if (current.state != JobState.QUEUED) return false

        // Walk the deque looking for the matching job. iterator().remove()
        // is supported on LinkedBlockingDeque and is the only way to
        // remove a specific entry by id. The deque is already thread-safe
        // internally; we don't need an extra synchronized block.
        var removed = false
        val it = queue.iterator()
        while (it.hasNext()) {
            val job = it.next()
            if (job.id == jobId) {
                it.remove()
                removed = true
                break
            }
        }
        if (removed) {
            updateStatus(JobStatus(
                jobId, JobState.CANCELLED, "Cancelled by user",
                labelsAttempted = current.labelsAttempted, labelsPrinted = 0,
            ))
        }
        return removed
    }

    /**
     * Remove a job entry from the status map entirely. Used when the
     * user wants to clear a DONE/FAILED entry from the history list.
     * Has no effect on jobs currently in the deque (the worker still
     * processes them); cancel them first via [cancelJob].
     */
    fun removeJob(jobId: String): Boolean = synchronized(statusLock) {
        statusMap.remove(jobId) != null
    }

    /**
     * Clear all completed jobs (DONE, FAILED, DROPPED, CANCELLED) from
     * the status history. Active jobs (QUEUED, PRINTING, RETRYING) are
     * preserved so they continue to print.
     *
     * @return number of entries removed.
     */
    fun clearHistory(): Int = synchronized(statusLock) {
        val terminal = setOf(JobState.DONE, JobState.FAILED, JobState.DROPPED, JobState.CANCELLED)
        val toRemove = statusMap.entries.filter { it.value.state in terminal }.map { it.key }
        toRemove.forEach { statusMap.remove(it) }
        toRemove.size
    }

    /**
     * Cancel all queued jobs AND clear history. The currently-printing
     * job (if any) is allowed to complete — interrupting USB mid-write
     * is risky, so we don't try.
     *
     * @return number of jobs affected (cancelled + history-cleared).
     */
    fun clearAll(): Int {
        // Cancel queued jobs first. drainTo extracts all entries
        // atomically; the deque is thread-safe, no extra lock needed.
        val cancelled = mutableListOf<Job>()
        queue.drainTo(cancelled)
        for (job in cancelled) {
            updateStatus(JobStatus(
                job.id, JobState.CANCELLED, "Cancelled (clear all)",
                labelsAttempted = job.totalLabels(), labelsPrinted = 0,
            ))
        }
        val historyCleared = clearHistory()
        return cancelled.size + historyCleared
    }

    private fun updateStatus(s: JobStatus) {
        synchronized(statusLock) {
            statusMap[s.jobId] = s
            // Bound the status map so it doesn't leak across long-running sessions.
            if (statusMap.size > MAX_STATUS_HISTORY) {
                val oldest = statusMap.entries.minByOrNull { it.value.lastUpdatedMs }
                oldest?.let { statusMap.remove(it.key) }
            }
        }
        onJobUpdate(s)
    }

    private fun workerLoop() {
        while (running.get()) {
            val job = try {
                queue.pollFirst(1, TimeUnit.SECONDS) ?: continue
            } catch (_: InterruptedException) {
                if (!running.get()) return
                continue
            }
            processJob(job)
        }
    }

    private fun processJob(job: Job) {
        val totalLabels = job.totalLabels()
        updateStatus(JobStatus(job.id, JobState.PRINTING, "Printing", labelsAttempted = totalLabels, labelsPrinted = 0))

        // If the job has a pinned template (e.g. simple-text path),
        // override the renderDefaults' templateLookup to return that
        // template for the job's tag size. Other sizes still go
        // through the normal lookup, which doesn't matter here since a
        // single job only ever prints at one size.
        val effectiveDefaults = if (job.pinnedTemplate != null) {
            val baseDefaults = renderDefaults()
            baseDefaults.copy(
                templateLookup = { size ->
                    if (size == job.request.tagSize) job.pinnedTemplate
                    else baseDefaults.templateLookup(size)
                },
            )
        } else {
            renderDefaults()
        }

        val tspl = try {
            BitmapLabelRenderer.render(job.request, effectiveDefaults, context)
        } catch (e: Exception) {
            Log.e(TAG, "Render failed for job ${job.id}", e)
            updateStatus(JobStatus(job.id, JobState.FAILED, "Render error: ${e.message}", labelsAttempted = totalLabels, labelsPrinted = 0))
            return
        }

        // Capture a preview bitmap for each label in this job so the
        // user can see what's being printed in the bridge app's preview
        // UI. We do this after TSPL rendering because the print path is
        // the critical one — preview is a side effect, and its failure
        // should never break printing.
        try {
            generatePreviews(job)
        } catch (e: Exception) {
            // Logged but not surfaced — preview generation isn't worth
            // failing a print for.
            Log.w(TAG, "Preview generation failed for ${job.id} (continuing print)", e)
        }

        try {
            ensureConnected(job)
            val ok = driver.write(tspl, timeoutMs = 10_000)
            if (ok) {
                updateStatus(JobStatus(job.id, JobState.DONE, "Printed", labelsAttempted = totalLabels, labelsPrinted = totalLabels))
            } else {
                throw PrinterException("Partial write")
            }
        } catch (e: PrinterException) {
            handleFailure(job, e.message ?: "Printer error")
        } catch (e: Exception) {
            // Unexpected — log full stack trace, mark as failed without retry.
            Log.e(TAG, "Unexpected print error for ${job.id}", e)
            updateStatus(JobStatus(job.id, JobState.FAILED, "Unexpected: ${e.message}", labelsAttempted = totalLabels, labelsPrinted = 0))
        }
    }

    /**
     * Connect on first use (or after a disconnect). The HTTP server may
     * accept jobs before the printer is plugged in, so we don't fail
     * the queue setup itself — only the job that needs the printer.
     */
    private fun ensureConnected(job: Job) {
        if (driver.isConnected()) return
        val device = driver.findPrinter()
            ?: throw PrinterException("No printer detected. Check USB cable and OTG support.")
        if (!driver.hasPermission(device)) {
            throw PrinterException("USB permission not granted. Open the bridge app and tap Allow.")
        }
        if (!driver.connect(device)) {
            throw PrinterException("Failed to open printer.")
        }
    }

    /**
     * Render a preview bitmap for each label in this job and stash
     * them in [PreviewRegistry] so the bridge app's preview UI can
     * show what was printed.
     *
     * Per-label rather than per-job: a single print request can have
     * multiple distinct items (Apple, Banana, Mango...) and each has
     * its own preview. The registry indexes by job_id+label-index, but
     * for now we just index by job_id and store the FIRST label —
     * good enough for "show me what just got printed" without
     * complicating the storage model.
     */
    private fun generatePreviews(job: Job) {
        val defaults = renderDefaults()
        // Pinned template (simple-text path) takes priority over the
        // normal template lookup. Same logic as in processJob above —
        // the preview must reflect what actually got printed, not what
        // a separate active-template lookup would return.
        val template = job.pinnedTemplate
            ?: defaults.templateLookup(job.request.tagSize)
            ?: return  // No template registered for this size — nothing to preview.
        for (item in job.request.labels) {
            val bitmap = com.alpacabos.printbridge.label.BitmapLabelRenderer.renderPreview(
                item = item,
                template = template,
                tagSize = job.request.tagSize,
                context = context,
                defaults = defaults,
            )
            com.alpacabos.printbridge.preview.PreviewRegistry.record(
                jobId = job.id,
                tagSize = job.request.tagSize,
                item = item,
                bitmap = bitmap,
                templateId = template.id,
            )
        }
    }

    private fun handleFailure(job: Job, reason: String) {
        val totalLabels = job.totalLabels()
        if (job.attempt < MAX_RETRIES) {
            // Re-enqueue with backoff. Drop the connection so the next
            // attempt re-opens it (often clears stuck endpoints).
            driver.disconnect()
            val nextAttempt = job.copy(attempt = job.attempt + 1)
            updateStatus(JobStatus(
                job.id, JobState.RETRYING,
                "Retrying (attempt ${nextAttempt.attempt + 1}/${MAX_RETRIES + 1}): $reason",
                labelsAttempted = totalLabels, labelsPrinted = 0,
            ))
            // Backoff: 500ms, 2s, 5s
            val backoffMs = when (job.attempt) { 0 -> 500L; 1 -> 2_000L; else -> 5_000L }
            Thread.sleep(backoffMs)
            queue.offerFirst(nextAttempt)  // jump the queue so this job stays first
        } else {
            updateStatus(JobStatus(
                job.id, JobState.FAILED,
                "Failed after ${MAX_RETRIES + 1} attempts: $reason",
                labelsAttempted = totalLabels, labelsPrinted = 0,
            ))
        }
    }

    /**
     * Convert a finalized status to the API result the HTTP server returns.
     * Used by the synchronous /print endpoint when callers want to wait.
     */
    fun toResult(status: JobStatus): PrintResult = PrintResult(
        jobId = status.jobId,
        ok = status.state == JobState.DONE,
        message = status.message,
        labelsAttempted = status.labelsAttempted,
        labelsPrinted = status.labelsPrinted,
    )

    private data class Job(
        val id: String,
        val request: LabelRequest,
        val attempt: Int,
        /** When non-null, the renderer uses THIS template instead of
         *  consulting the active-template lookup. Used by simple-text
         *  prints which want a synthetic single-element template that
         *  isn't in the user's normal selection. */
        val pinnedTemplate: com.alpacabos.printbridge.label.template.LabelTemplate? = null,
    ) {
        fun totalLabels(): Int = request.labels.sumOf { it.quantity }
    }

    companion object {
        private const val TAG = "PrintQueue"
        private const val MAX_QUEUE_SIZE = 200
        private const val MAX_RETRIES = 2
        private const val MAX_STATUS_HISTORY = 100
    }
}

enum class JobState { QUEUED, PRINTING, RETRYING, DONE, FAILED, DROPPED, CANCELLED }

data class JobStatus(
    val jobId: String,
    val state: JobState,
    val message: String,
    val labelsAttempted: Int,
    val labelsPrinted: Int,
    val lastUpdatedMs: Long = System.currentTimeMillis(),
)
