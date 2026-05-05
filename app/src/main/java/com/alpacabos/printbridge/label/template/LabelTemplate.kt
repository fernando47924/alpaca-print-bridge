package com.alpacabos.printbridge.label.template

import com.alpacabos.printbridge.label.BarcodeFormat
import org.json.JSONArray
import org.json.JSONObject

/**
 * A label template — declarative description of what gets rendered on
 * a label, where, and how. Templates replace the hardcoded `render3x1`,
 * `render2x1`, etc. methods that used to live in BitmapLabelRenderer.
 *
 * Why this exists: previously each layout was a Kotlin function. Adding
 * a layout meant editing the renderer and rebuilding. With templates,
 * layouts are JSON files in assets/templates/ — adding one means
 * dropping a file, no code changes. We also support multiple templates
 * per tag size (e.g. "Standard 3x1" vs "Compact 3x1") with a per-size
 * active selection in Settings.
 *
 * @property id Stable identifier used for storage; should be filename-safe.
 *   Used as the value persisted in SharedPreferences when the user
 *   chooses an active template.
 * @property name Human-readable label for the template picker UI.
 * @property tagSizeLabel Which tag size this template applies to.
 *   Stored as the [TagSize.label] string ("1x1", "2x1", etc.) so JSON
 *   stays readable even when we add/remove enum values.
 * @property elements Ordered list of things to render. Order matters
 *   for z-ordering (later elements draw over earlier ones).
 */
data class LabelTemplate(
    val id: String,
    val name: String,
    val tagSizeLabel: String,
    val elements: List<TemplateElement>,
) {
    companion object {
        fun fromJson(json: String): LabelTemplate = fromJson(JSONObject(json))

        fun fromJson(o: JSONObject): LabelTemplate {
            val arr = o.getJSONArray("elements")
            val elements = (0 until arr.length()).map { i ->
                TemplateElement.fromJson(arr.getJSONObject(i))
            }
            return LabelTemplate(
                id = o.getString("id"),
                name = o.getString("name"),
                tagSizeLabel = o.getString("tag_size"),
                elements = elements,
            )
        }
    }
}

/**
 * One drawable item within a template. Sealed because each kind has
 * different fields and we want exhaustive when() handling in the
 * renderer.
 *
 * Coordinates are in millimeters and apply to the label's printable
 * area (origin at top-left). The renderer converts to printer dots
 * using the standard 8 dots/mm.
 *
 * `xMm` accepts either a JSON number (specific position) or the string
 * "center" to center the element on the label width. We model that
 * with a sealed [Coord] sub-hierarchy.
 */
sealed class TemplateElement {
    abstract val xMm: Coord

    companion object {
        fun fromJson(o: JSONObject): TemplateElement = when (val type = o.getString("type")) {
            "text" -> TextElement.fromJson(o)
            "barcode" -> BarcodeElement.fromJson(o)
            "qrcode" -> QrcodeElement.fromJson(o)
            "line" -> LineElement.fromJson(o)
            "box" -> BoxElement.fromJson(o)
            else -> throw IllegalArgumentException("Unknown template element type: $type")
        }
    }
}

/**
 * Either a fixed X coordinate in mm, or "center" (computed at render
 * time from the label width). Modeled as a sealed class so the
 * renderer doesn't deal with sentinel values like Double.NaN.
 */
sealed class Coord {
    object Center : Coord()
    data class Mm(val value: Double) : Coord()

    companion object {
        fun fromJson(o: JSONObject, key: String, default: Coord = Mm(0.0)): Coord {
            if (!o.has(key)) return default
            // Prefer string check first to handle "center" without
            // accidentally tripping NumberFormatException via getDouble.
            val raw = o.get(key)
            return when (raw) {
                is String -> if (raw == "center") Center else Mm(raw.toDouble())
                is Number -> Mm(raw.toDouble())
                else -> default
            }
        }
    }
}

/**
 * Text rendered as a bitmap. We render text via Android Canvas (not
 * the printer's built-in font commands) because Canvas gives us anti-
 * aliased Roboto and arbitrary sizing, while the printer's fonts are
 * limited and pixelated.
 *
 * @property field Name of the [LabelItem] field to read. Special-cased
 *   names are "item_name", "price", "sku", "barcode"; anything else is
 *   looked up in [LabelItem.extra].
 * @property prefix Text prepended to the field value (e.g. "$" for
 *   prices, "SKU: " for SKUs). Empty if not specified.
 * @property suffix Text appended (rare, but useful for units).
 * @property fontSizePx Either a fixed pixel size, or null for auto-fit.
 *   Auto-fit shrinks from [maxSizePx] to [minSizePx] until the text
 *   fits within [maxWidthMm].
 * @property bold Render bold weight.
 * @property ifPresent If true and the resolved field is null/blank,
 *   the element is skipped. Useful for optional fields like vendor.
 */
data class TextElement(
    override val xMm: Coord,
    val yMm: Double,
    val field: String,
    val prefix: String = "",
    val suffix: String = "",
    val maxWidthMm: Double = 0.0,    // 0 = no constraint (use full label width)
    val fontSizePx: Int? = null,
    val maxSizePx: Int = 36,
    val minSizePx: Int = 16,
    val bold: Boolean = false,
    val ifPresent: Boolean = false,
    /**
     * When true, [yMm] is ignored and the element is positioned
     * vertically at the center of the label. Computed at render time
     * because we need the actual font height (after auto-fit) to
     * determine the right top-Y. Used by the simple-text path which
     * wants free-form text to fill the label, not stick to the top.
     *
     * Not exposed in JSON yet (no use case for it from templates) —
     * synthesized programmatically in [PrintBridgeService.printSimpleText].
     */
    val verticalCenter: Boolean = false,
) : TemplateElement() {
    companion object {
        fun fromJson(o: JSONObject) = TextElement(
            xMm = Coord.fromJson(o, "x_mm", Coord.Center),
            yMm = o.optDouble("y_mm", 0.0),
            field = o.getString("field"),
            prefix = o.optString("prefix", ""),
            suffix = o.optString("suffix", ""),
            maxWidthMm = o.optDouble("max_width_mm", 0.0),
            fontSizePx = if (o.has("font_size_px") && o.get("font_size_px") is Number)
                o.getInt("font_size_px") else null,
            maxSizePx = o.optInt("max_size_px", 36),
            minSizePx = o.optInt("min_size_px", 16),
            bold = o.optBoolean("bold", false),
            ifPresent = o.optBoolean("if_present", false),
        )
    }
}

/**
 * 1D barcode (Code128, Code39, EAN8, EAN13, UPCA). Uses the printer's
 * native BARCODE command for best scan quality — bitmap-rendered
 * barcodes can have anti-aliasing artifacts that hurt scanability on
 * small modules.
 */
data class BarcodeElement(
    override val xMm: Coord,
    val yMm: Double,
    val field: String = "barcode",
    val format: BarcodeFormat = BarcodeFormat.CODE128,
    val heightDots: Int = 50,
    val narrowDots: Int = 2,
    /** If null, barcode width is auto-calculated to fit. */
    val maxWidthMm: Double? = null,
    val ifPresent: Boolean = true,
) : TemplateElement() {
    companion object {
        fun fromJson(o: JSONObject) = BarcodeElement(
            xMm = Coord.fromJson(o, "x_mm", Coord.Center),
            yMm = o.optDouble("y_mm", 0.0),
            field = o.optString("field", "barcode"),
            format = BarcodeFormat.fromString(o.optString("format", "CODE128")),
            heightDots = o.optInt("height_dots", 50),
            narrowDots = o.optInt("narrow_dots", 2),
            maxWidthMm = if (o.has("max_width_mm")) o.getDouble("max_width_mm") else null,
            ifPresent = o.optBoolean("if_present", true),
        )
    }
}

/**
 * 2D QR code. Cell width controls the size of each module — bigger is
 * easier to scan but takes more space.
 */
data class QrcodeElement(
    override val xMm: Coord,
    val yMm: Double,
    val field: String = "barcode",
    val cellWidth: Int = 4,
    val ifPresent: Boolean = true,
) : TemplateElement() {
    companion object {
        fun fromJson(o: JSONObject) = QrcodeElement(
            xMm = Coord.fromJson(o, "x_mm", Coord.Mm(0.0)),
            yMm = o.optDouble("y_mm", 0.0),
            field = o.optString("field", "barcode"),
            cellWidth = o.optInt("cell_width", 4),
            ifPresent = o.optBoolean("if_present", true),
        )
    }
}

/**
 * A horizontal or vertical line. Implemented via the TSPL BAR command
 * (which is also used for filled rectangles when given a height, but
 * we expose a separate [BoxElement] for that to keep intent clear).
 */
data class LineElement(
    override val xMm: Coord,
    val yMm: Double,
    val widthMm: Double,
    val thicknessDots: Int = 1,
) : TemplateElement() {
    companion object {
        fun fromJson(o: JSONObject) = LineElement(
            xMm = Coord.fromJson(o, "x_mm", Coord.Mm(0.0)),
            yMm = o.optDouble("y_mm", 0.0),
            widthMm = o.optDouble("width_mm", 0.0),
            thicknessDots = o.optInt("thickness_dots", 1),
        )
    }
}

/**
 * A rectangular frame (outline). Filled rectangles aren't supported —
 * thermal printers don't handle large solid black areas well (paper
 * curl, head wear), and on small labels they obscure other content.
 */
data class BoxElement(
    override val xMm: Coord,
    val yMm: Double,
    val widthMm: Double,
    val heightMm: Double,
    val thicknessDots: Int = 2,
) : TemplateElement() {
    companion object {
        fun fromJson(o: JSONObject) = BoxElement(
            xMm = Coord.fromJson(o, "x_mm", Coord.Mm(0.0)),
            yMm = o.optDouble("y_mm", 0.0),
            widthMm = o.optDouble("width_mm", 0.0),
            heightMm = o.optDouble("height_mm", 0.0),
            thicknessDots = o.optInt("thickness_dots", 2),
        )
    }
}
