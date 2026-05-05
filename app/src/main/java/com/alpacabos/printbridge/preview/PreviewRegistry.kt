package com.alpacabos.printbridge.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.alpacabos.printbridge.label.BarcodeFormat
import com.alpacabos.printbridge.label.LabelItem
import com.alpacabos.printbridge.label.TagSize
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Persistent store of recent print previews.
 *
 * Each entry holds the rendered Bitmap (what the label looked like
 * before it was sent to the printer) plus metadata about the job. The
 * registry is bounded — once it hits [MAX_ENTRIES], oldest entries
 * are evicted.
 *
 * Storage strategy:
 *   - Bitmaps are written to internal app storage as PNG files
 *     (one file per job_id) under {filesDir}/previews/
 *   - Metadata (job id, tag size, item info, template id, timestamp)
 *     is written to {filesDir}/previews/index.json on every change
 *   - On first access after process start, [init] reads the index
 *     and populates the in-memory deque from disk
 *
 * Why persistent: in-memory only meant history vanished whenever the
 * service stopped (Disconnect tap) or the OS killed the process under
 * memory pressure. Persisting survives both.
 *
 * The index file is small (<10 KB even at 50 entries); bitmap files
 * are typically 10-30 KB each. Total footprint: well under 2 MB.
 *
 * Thread-safety: ConcurrentLinkedDeque + a write-lock around index
 * writes. Reads are lock-free.
 */
object PreviewRegistry {

    /** Cap on total entries. Beyond this, oldest get evicted (and
     *  their PNG files deleted from disk). 500 entries supports
     *  weeks of label printing. Per-entry storage is small (PNG
     *  ~20-50KB + small JSON metadata), so total disk footprint
     *  stays well under 25MB even at the cap. */
    private const val MAX_ENTRIES = 500
    private const val DIR_NAME = "previews"
    private const val INDEX_NAME = "index.json"
    private const val TAG = "PreviewRegistry"

    private val entries = ConcurrentLinkedDeque<PreviewEntry>()

    /** Set on first init; needed to know where on disk to write. */
    @Volatile
    private var dir: File? = null

    /** Lock for index.json writes — atomic-ish persist. */
    private val writeLock = Any()

    /** Initialize the registry against the given app context. Idempotent.
     *  First call reads the on-disk index and rebuilds the in-memory
     *  list. Must be called once before [record] / [latest] / etc. */
    fun init(context: Context) {
        if (dir != null) return
        synchronized(writeLock) {
            if (dir != null) return
            val previewDir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
            dir = previewDir
            loadFromDisk(previewDir)
        }
    }

    fun record(
        jobId: String,
        tagSize: TagSize,
        item: LabelItem,
        bitmap: Bitmap,
        templateId: String?,
    ) {
        val previewDir = dir
        if (previewDir == null) {
            Log.w(TAG, "record() called before init(); skipping")
            return
        }
        // Write the PNG first; if it fails, don't add to the index.
        val bitmapFile = File(previewDir, "$jobId.png")
        try {
            FileOutputStream(bitmapFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save preview bitmap for $jobId", e)
            return
        }

        val entry = PreviewEntry(
            jobId = jobId,
            tagSize = tagSize,
            item = item,
            bitmap = bitmap,
            templateId = templateId,
            createdMs = System.currentTimeMillis(),
        )
        entries.addFirst(entry)

        // Evict oldest entries beyond the cap. Bitmap recycle + delete
        // the corresponding PNG file.
        while (entries.size > MAX_ENTRIES) {
            val removed = entries.pollLast() ?: break
            removed.bitmap.recycle()
            try {
                File(previewDir, "${removed.jobId}.png").delete()
            } catch (_: Exception) {
                // Best effort — orphaned files won't break anything.
            }
        }
        persistIndex()
    }

    fun latest(): PreviewEntry? = entries.peekFirst()

    fun byJobId(jobId: String): PreviewEntry? =
        entries.firstOrNull { it.jobId == jobId }

    fun all(): List<PreviewEntry> = entries.toList()

    /** For debugging/admin: clear everything. */
    fun clearAll() {
        val previewDir = dir ?: return
        synchronized(writeLock) {
            entries.forEach { it.bitmap.recycle() }
            entries.clear()
            previewDir.listFiles()?.forEach { it.delete() }
        }
    }

    /** Reload entries from disk. Called once at init. */
    private fun loadFromDisk(previewDir: File) {
        val indexFile = File(previewDir, INDEX_NAME)
        if (!indexFile.exists()) return
        try {
            val json = indexFile.readText()
            val arr = JSONArray(json)
            // Index is stored newest-first, but we addLast here to
            // preserve order; entries deque ends up newest-first as
            // expected.
            val loaded = mutableListOf<PreviewEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val jobId = obj.getString("job_id")
                val bitmapFile = File(previewDir, "$jobId.png")
                if (!bitmapFile.exists()) continue  // orphan; skip
                val bitmap = BitmapFactory.decodeFile(bitmapFile.absolutePath)
                    ?: continue
                loaded.add(
                    PreviewEntry(
                        jobId = jobId,
                        tagSize = TagSize.fromString(obj.getString("tag_size")),
                        item = itemFromJson(obj.getJSONObject("item")),
                        bitmap = bitmap,
                        templateId = obj.optString("template_id", null),
                        createdMs = obj.getLong("created_ms"),
                    )
                )
            }
            entries.clear()
            // We want newest at head — JSON is stored newest-first so
            // addLast preserves that.
            for (e in loaded) entries.addLast(e)
            Log.i(TAG, "Loaded ${entries.size} preview entries from disk")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load preview index; starting fresh", e)
        }
    }

    /** Persist the index. Bitmap files are written separately in record(). */
    private fun persistIndex() {
        val previewDir = dir ?: return
        synchronized(writeLock) {
            try {
                val arr = JSONArray()
                for (entry in entries) {
                    val obj = JSONObject()
                    obj.put("job_id", entry.jobId)
                    obj.put("tag_size", entry.tagSize.label)
                    obj.put("template_id", entry.templateId ?: "")
                    obj.put("created_ms", entry.createdMs)
                    obj.put("item", itemToJson(entry.item))
                    arr.put(obj)
                }
                File(previewDir, INDEX_NAME).writeText(arr.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to persist preview index", e)
            }
        }
    }

    private fun itemToJson(item: LabelItem): JSONObject {
        val obj = JSONObject()
        obj.put("item_name", item.itemName)
        item.price?.let { obj.put("price", it) }
        item.sku?.let { obj.put("sku", it) }
        item.barcode?.let { obj.put("barcode", it) }
        obj.put("barcode_format", item.barcodeFormat.name)
        obj.put("quantity", item.quantity)
        if (item.extra.isNotEmpty()) {
            val extraObj = JSONObject()
            for ((k, v) in item.extra) extraObj.put(k, v)
            obj.put("extra", extraObj)
        }
        return obj
    }

    private fun itemFromJson(obj: JSONObject): LabelItem {
        val extra = mutableMapOf<String, String>()
        if (obj.has("extra")) {
            val extraObj = obj.getJSONObject("extra")
            extraObj.keys().forEach { key -> extra[key] = extraObj.getString(key) }
        }
        return LabelItem(
            itemName = obj.optString("item_name", ""),
            price = obj.optString("price", null),
            sku = obj.optString("sku", null),
            barcode = obj.optString("barcode", null),
            barcodeFormat = BarcodeFormat.fromString(obj.optString("barcode_format", "CODE128")),
            quantity = obj.optInt("quantity", 1),
            extra = extra,
        )
    }
}

data class PreviewEntry(
    val jobId: String,
    val tagSize: TagSize,
    val item: LabelItem,
    val bitmap: Bitmap,
    val templateId: String?,
    val createdMs: Long,
)
