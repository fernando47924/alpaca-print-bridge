package com.alpacabos.printbridge.label

import org.json.JSONArray
import org.json.JSONObject

/**
 * Label payload accepted by the bridge HTTP server.
 *
 * Wire format mirrors what AlpacaBOS already sends to its PDF generator,
 * so the web client can switch between "PDF download" and "thermal print"
 * by changing the destination URL. We keep this stable so AlpacaBOS code
 * never needs a v2 of the contract.
 *
 * JSON shape:
 * {
 *   "labels": [
 *     { "item_name": "Garden Mulch", "price": "12.95", "sku": "MLCH12",
 *       "barcode": "MLCH12", "barcode_format": "CODE128", "quantity": 2 },
 *     ...
 *   ],
 *   "tag_size": "2x1" | "1x1" | "2x2",
 *   "options": { "density": 8, "speed": 4 }   // optional, falls back to settings
 * }
 */
data class LabelRequest(
    val labels: List<LabelItem>,
    val tagSize: TagSize,
    val options: PrintOptions = PrintOptions(),
) {
    companion object {
        fun fromJson(json: String): LabelRequest {
            val obj = JSONObject(json)
            val arr = obj.getJSONArray("labels")
            val items = mutableListOf<LabelItem>()
            for (i in 0 until arr.length()) items += LabelItem.fromJson(arr.getJSONObject(i))
            val tag = TagSize.fromString(obj.optString("tag_size", "2x1"))
            val opts = obj.optJSONObject("options")?.let(PrintOptions::fromJson) ?: PrintOptions()
            require(items.isNotEmpty()) { "labels[] must contain at least one item" }
            return LabelRequest(items, tag, opts)
        }
    }
}

data class LabelItem(
    val itemName: String,
    val price: String?,    // String, not Double — preserves source formatting (e.g. "12.95" vs "12.9")
    val sku: String?,
    val barcode: String?,
    val barcodeFormat: BarcodeFormat,
    val quantity: Int,
    val extra: Map<String, String> = emptyMap(),  // vendor, category, etc.
) {
    companion object {
        fun fromJson(o: JSONObject): LabelItem {
            val extra = mutableMapOf<String, String>()
            // Pull any additional string fields the web app sent (vendor, category, store…)
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k !in KNOWN_KEYS) {
                    val v = o.opt(k)
                    if (v is String) extra[k] = v
                }
            }
            return LabelItem(
                itemName = o.optString("item_name", o.optString("name", "")).trim(),
                price = o.optString("price").takeIf { it.isNotBlank() },
                sku = o.optString("sku").takeIf { it.isNotBlank() },
                barcode = o.optString("barcode").takeIf { it.isNotBlank() },
                barcodeFormat = BarcodeFormat.fromString(o.optString("barcode_format", "CODE128")),
                quantity = o.optInt("quantity", 1).coerceAtLeast(1),
                extra = extra,
            )
        }

        private val KNOWN_KEYS = setOf(
            "item_name", "name", "price", "sku", "barcode", "barcode_format", "quantity",
        )
    }
}

enum class BarcodeFormat(val tsplCode: String) {
    CODE128("128"),
    CODE39("39"),
    EAN8("EAN8"),
    EAN13("EAN13"),
    UPCA("UPCA"),
    QR("QR"),  // Special-cased — uses QRCODE not BARCODE
    ;

    companion object {
        fun fromString(s: String): BarcodeFormat = when (s.uppercase()) {
            "CODE128", "128" -> CODE128
            "CODE39", "39" -> CODE39
            "EAN8" -> EAN8
            "EAN13" -> EAN13
            "UPCA", "UPC-A" -> UPCA
            "QR", "QRCODE" -> QR
            else -> CODE128
        }
    }
}

/**
 * Physical tag size in inches. Width × height as the label travels through
 * the printer (so 2x1 = 50.8mm wide, 25.4mm tall).
 *
 * Note: widths are the *physical paper* widths, not the printable area.
 * The SP310 has a 72mm-wide print head, so on a 77mm-wide label there's
 * a ~2.5mm unprintable strip on each side. The printer's coordinate
 * system spans the full paper width — we tell it `SIZE 76,25.4` and it
 * places content within those coordinates, automatically clipping
 * anything that falls in the unprintable strips.
 */
enum class TagSize(val widthMm: Double, val heightMm: Double, val label: String) {
    SIZE_1X1(25.4, 25.4, "1x1"),
    SIZE_2X1(50.8, 25.4, "2x1"),
    SIZE_2X2(50.8, 50.8, "2x2"),
    SIZE_3X1(76.0, 25.4, "3x1"),    // 3" labels — 76mm physical width
    ;

    companion object {
        fun fromString(s: String): TagSize = entries.find { it.label == s } ?: SIZE_2X1
    }
}

/**
 * Per-job overrides for printer settings. Anything left null falls back
 * to the user's default in [PrinterSettings].
 */
data class PrintOptions(
    val density: Int? = null,
    val speed: Int? = null,
    val gapMm: Double? = null,
) {
    companion object {
        fun fromJson(o: JSONObject) = PrintOptions(
            density = if (o.has("density")) o.getInt("density") else null,
            speed = if (o.has("speed")) o.getInt("speed") else null,
            gapMm = if (o.has("gap_mm")) o.getDouble("gap_mm") else null,
        )
    }
}

/**
 * Result returned to the web client after a print job completes (or fails).
 * jobId lets the web app correlate with the queue endpoint for retries.
 */
data class PrintResult(
    val jobId: String,
    val ok: Boolean,
    val message: String,
    val labelsAttempted: Int,
    val labelsPrinted: Int,
) {
    fun toJson(): String = JSONObject().apply {
        put("job_id", jobId)
        put("ok", ok)
        put("message", message)
        put("labels_attempted", labelsAttempted)
        put("labels_printed", labelsPrinted)
    }.toString()
}
