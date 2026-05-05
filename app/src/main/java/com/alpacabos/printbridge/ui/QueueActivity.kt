package com.alpacabos.printbridge.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.settings.PrinterSettings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Print queue management screen.
 *
 * Shows all known jobs (queued, in-progress, and recent history) in a
 * RecyclerView. Each row has a Cancel button (for queued jobs) or a
 * Delete button (for terminal jobs). A "Clear all" button at the
 * bottom cancels every queued job AND clears all history in one shot.
 *
 * Data flow: this activity hits the bridge's HTTP endpoints
 * (GET /jobs, DELETE /jobs/:id, DELETE /jobs) via a background thread.
 * We don't bind to the PrintQueue directly because the queue lives in
 * the service process and the Activity in the UI process — going
 * through HTTP keeps the boundary clean and matches what AlpacaBOS
 * would do if we ever expose this to the web app.
 *
 * Refresh: auto-polls every [REFRESH_INTERVAL_MS] while the activity
 * is in the foreground. Polling is cheap (loopback HTTP) so we don't
 * bother with manual refresh.
 */
class QueueActivity : AppCompatActivity() {

    private lateinit var settings: PrinterSettings
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var clearAllButton: Button

    private val adapter = JobAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshJobs()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_queue)
        settings = PrinterSettings(this)

        recyclerView = findViewById(R.id.queueRecyclerView)
        emptyView = findViewById(R.id.queueEmptyView)
        clearAllButton = findViewById(R.id.clearAllButton)

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        clearAllButton.setOnClickListener { confirmClearAll() }

        // Initial load — don't wait for the first poll tick.
        refreshJobs()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    private fun refreshJobs() {
        Thread {
            val jobs = fetchJobs()
            runOnUiThread {
                if (jobs == null) {
                    // Bridge unreachable. Show a single error row rather
                    // than wiping the list — the user might have just
                    // killed the service via Disconnect.
                    emptyView.text = getString(R.string.queue_bridge_unreachable)
                    emptyView.visibility = View.VISIBLE
                    recyclerView.visibility = View.GONE
                } else if (jobs.isEmpty()) {
                    emptyView.text = getString(R.string.queue_empty)
                    emptyView.visibility = View.VISIBLE
                    recyclerView.visibility = View.GONE
                } else {
                    emptyView.visibility = View.GONE
                    recyclerView.visibility = View.VISIBLE
                    adapter.submit(jobs)
                }
            }
        }.start()
    }

    /**
     * Fetch the current job list from the bridge. Returns null on
     * connection error (bridge stopped, port wrong, etc.) so the caller
     * can distinguish "no jobs" from "can't talk to bridge."
     */
    private fun fetchJobs(): List<JobRow>? {
        return try {
            val url = URL("http://127.0.0.1:${settings.httpPort}/jobs")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 1_500
            conn.readTimeout = 1_500
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            parseJobsResponse(body)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseJobsResponse(body: String): List<JobRow> {
        val obj = JSONObject(body)
        val arr = obj.optJSONArray("jobs") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            JobRow(
                jobId = o.optString("job_id"),
                state = o.optString("state"),
                message = o.optString("message"),
                labelsAttempted = o.optInt("labels_attempted", 0),
                labelsPrinted = o.optInt("labels_printed", 0),
                lastUpdatedMs = o.optLong("last_updated_ms", 0L),
            )
        }
    }

    /**
     * Confirm before bulk-deleting. The action is destructive and has
     * no undo — if the user accidentally taps it after queueing 50
     * labels, that's a real problem.
     */
    private fun confirmClearAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.queue_clear_confirm_title)
            .setMessage(R.string.queue_clear_confirm_message)
            .setPositiveButton(R.string.queue_clear_confirm_yes) { _, _ -> clearAll() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun clearAll() {
        Thread {
            val ok = try {
                val url = URL("http://127.0.0.1:${settings.httpPort}/jobs")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "DELETE"
                conn.connectTimeout = 1_500
                conn.readTimeout = 1_500
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                if (ok) {
                    Toast.makeText(this, R.string.queue_cleared, Toast.LENGTH_SHORT).show()
                    refreshJobs()
                } else {
                    Toast.makeText(this, R.string.queue_clear_failed, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /**
     * Delete or cancel a single job. The bridge decides which based on
     * the job's current state (we don't need to differentiate here).
     * On success we refresh; on failure we show a short toast.
     */
    private fun deleteJob(jobId: String) {
        Thread {
            val (ok, message) = try {
                val url = URL("http://127.0.0.1:${settings.httpPort}/jobs/$jobId")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "DELETE"
                conn.connectTimeout = 1_500
                conn.readTimeout = 1_500
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code == 409) {
                    // Job is currently printing.
                    false to getString(R.string.queue_cannot_cancel_printing)
                } else if (code in 200..299) {
                    true to ""
                } else {
                    false to (parseMessageField(body) ?: getString(R.string.queue_delete_failed))
                }
            } catch (_: Exception) {
                false to getString(R.string.queue_delete_failed)
            }
            runOnUiThread {
                if (ok) {
                    refreshJobs()
                } else {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun parseMessageField(body: String): String? = try {
        JSONObject(body).optString("message", "").takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    // ---------- RecyclerView adapter ----------

    private data class JobRow(
        val jobId: String,
        val state: String,
        val message: String,
        val labelsAttempted: Int,
        val labelsPrinted: Int,
        val lastUpdatedMs: Long,
    )

    private inner class JobAdapter : RecyclerView.Adapter<JobAdapter.VH>() {

        private val rows = mutableListOf<JobRow>()

        fun submit(newRows: List<JobRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = layoutInflater.inflate(R.layout.item_job_row, parent, false)
            return VH(v)
        }

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            holder.bind(row)
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            private val stateText: TextView = view.findViewById(R.id.jobState)
            private val messageText: TextView = view.findViewById(R.id.jobMessage)
            private val progressText: TextView = view.findViewById(R.id.jobProgress)
            private val deleteButton: Button = view.findViewById(R.id.jobDeleteButton)

            fun bind(row: JobRow) {
                stateText.text = stateLabel(row.state)
                messageText.text = row.message
                progressText.text = if (row.labelsAttempted > 0) {
                    itemView.context.getString(
                        R.string.queue_progress_format,
                        row.labelsPrinted, row.labelsAttempted,
                    )
                } else ""

                // Button label/visibility depends on state. PRINTING and
                // RETRYING jobs cannot be deleted (USB write in flight),
                // so we hide the button for those.
                when (row.state) {
                    "QUEUED" -> {
                        deleteButton.text = itemView.context.getString(R.string.btn_cancel)
                        deleteButton.visibility = View.VISIBLE
                    }
                    "PRINTING", "RETRYING" -> {
                        deleteButton.visibility = View.GONE
                    }
                    else -> {
                        deleteButton.text = itemView.context.getString(R.string.btn_delete)
                        deleteButton.visibility = View.VISIBLE
                    }
                }
                deleteButton.setOnClickListener { deleteJob(row.jobId) }
                // Tap row → open preview for this job. If no preview
                // exists (e.g. job too old / evicted from the registry),
                // PreviewActivity shows the empty state.
                itemView.setOnClickListener {
                    val intent = android.content.Intent(itemView.context, PreviewActivity::class.java)
                    intent.putExtra(PreviewActivity.EXTRA_JOB_ID, row.jobId)
                    itemView.context.startActivity(intent)
                }
            }

            /**
             * Map the enum name to a localized, friendly label. We do
             * this in the UI rather than the server so changing wording
             * doesn't require a service restart.
             */
            private fun stateLabel(state: String): String = when (state) {
                "QUEUED" -> itemView.context.getString(R.string.state_queued)
                "PRINTING" -> itemView.context.getString(R.string.state_printing)
                "RETRYING" -> itemView.context.getString(R.string.state_retrying)
                "DONE" -> itemView.context.getString(R.string.state_done)
                "FAILED" -> itemView.context.getString(R.string.state_failed)
                "DROPPED" -> itemView.context.getString(R.string.state_dropped)
                "CANCELLED" -> itemView.context.getString(R.string.state_cancelled)
                else -> state
            }
        }
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 2_000L
    }
}
