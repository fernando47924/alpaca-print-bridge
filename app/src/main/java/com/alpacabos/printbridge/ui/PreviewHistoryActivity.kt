package com.alpacabos.printbridge.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.preview.PreviewEntry
import com.alpacabos.printbridge.preview.PreviewRegistry

/**
 * Browseable list of all preview entries currently stored in
 * [PreviewRegistry]. Tap a row → opens [PreviewActivity] showing
 * that specific job's preview.
 *
 * The registry is bounded at 20 entries so the list will never grow
 * unboundedly. When the user taps a row, we pass the job_id via Intent
 * extra; PreviewActivity reads it and looks up the entry directly.
 */
class PreviewHistoryActivity : Activity() {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview_history)

        recycler = findViewById(R.id.historyRecycler)
        emptyText = findViewById(R.id.emptyText)
        recycler.layoutManager = LinearLayoutManager(this)
    }

    override fun onResume() {
        super.onResume()
        // Re-fetch the list each time the activity becomes visible —
        // the user may have printed more labels in the meantime, so
        // the list could have grown.
        val entries = PreviewRegistry.all()
        if (entries.isEmpty()) {
            emptyText.visibility = View.VISIBLE
            recycler.visibility = View.GONE
        } else {
            emptyText.visibility = View.GONE
            recycler.visibility = View.VISIBLE
            recycler.adapter = HistoryAdapter(entries) { entry ->
                val intent = Intent(this, PreviewActivity::class.java).apply {
                    putExtra(PreviewActivity.EXTRA_JOB_ID, entry.jobId)
                }
                startActivity(intent)
            }
        }
    }

    private class HistoryAdapter(
        private val entries: List<PreviewEntry>,
        private val onTap: (PreviewEntry) -> Unit,
    ) : RecyclerView.Adapter<HistoryAdapter.VH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_preview_row, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = entries.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = entries[position]
            holder.thumbnail.setImageBitmap(entry.bitmap)
            holder.name.text = entry.item.itemName.ifBlank { "(unnamed)" }
            val price = entry.item.price?.let { "$$it" } ?: ""
            val sku = entry.item.sku?.let { "SKU: $it" } ?: ""
            holder.details.text = listOf(
                entry.tagSize.label,
                entry.templateId ?: "",
                price,
                sku,
            ).filter { it.isNotBlank() }.joinToString("  •  ")
            holder.age.text = DateUtils.getRelativeTimeSpanString(
                entry.createdMs,
                System.currentTimeMillis(),
                DateUtils.SECOND_IN_MILLIS,
            )
            holder.itemView.setOnClickListener { onTap(entry) }
        }

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val thumbnail: ImageView = view.findViewById(R.id.rowThumbnail)
            val name: TextView = view.findViewById(R.id.rowName)
            val details: TextView = view.findViewById(R.id.rowDetails)
            val age: TextView = view.findViewById(R.id.rowAge)
        }
    }
}
