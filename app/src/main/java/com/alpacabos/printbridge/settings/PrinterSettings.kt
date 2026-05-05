package com.alpacabos.printbridge.settings

import android.content.Context
import android.content.SharedPreferences
import com.alpacabos.printbridge.label.RenderDefaults
import com.alpacabos.printbridge.label.TagSize

/**
 * User-configurable printer settings.
 *
 * Stored in SharedPreferences (not DataStore) because the bridge has a
 * small, finite set of scalar settings and DataStore would add a coroutine
 * dependency for no real benefit. If we ever add per-store profiles, this
 * is a candidate to migrate.
 *
 * These values feed two consumers:
 *   - [com.alpacabos.printbridge.label.LabelRenderer] uses density/speed/gap
 *     as fallbacks when a request omits them.
 *   - The settings screen reads/writes them directly.
 */
class PrinterSettings(context: Context) {

    /** Application context, kept to load template assets. We use
     *  applicationContext to avoid leaking an Activity. */
    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Bridge HTTP port. Default 9100 (the IANA-registered raw print port). */
    var httpPort: Int
        get() = prefs.getInt(KEY_HTTP_PORT, DEFAULT_HTTP_PORT)
        set(value) = prefs.edit().putInt(KEY_HTTP_PORT, value.coerceIn(1024, 65535)).apply()

    /** Default label size when the request doesn't specify one. */
    var defaultTagSize: TagSize
        get() = TagSize.fromString(prefs.getString(KEY_TAG_SIZE, TagSize.SIZE_2X1.label) ?: TagSize.SIZE_2X1.label)
        set(value) = prefs.edit().putString(KEY_TAG_SIZE, value.label).apply()

    /** Print darkness, 0 (faint) to 15 (heaviest). SP310 ships at 8. */
    var density: Int
        get() = prefs.getInt(KEY_DENSITY, DEFAULT_DENSITY)
        set(value) = prefs.edit().putInt(KEY_DENSITY, value.coerceIn(0, 15)).apply()

    /** Print speed in inches per second. SP310 supports 2-5. */
    var speed: Int
        get() = prefs.getInt(KEY_SPEED, DEFAULT_SPEED)
        set(value) = prefs.edit().putInt(KEY_SPEED, value.coerceIn(2, 5)).apply()

    /** Gap between consecutive labels in mm. Most die-cut stock is 2-3mm. */
    var gapMm: Double
        get() = prefs.getFloat(KEY_GAP_MM, DEFAULT_GAP_MM.toFloat()).toDouble()
        set(value) = prefs.edit().putFloat(KEY_GAP_MM, value.toFloat().coerceIn(0.5f, 10f)).apply()

    /**
     * Allow connections from any origin? Default false — only requests with
     * Origin matching localhost / file:// pass. Most users won't need to
     * touch this; it exists for development against a remote browser.
     */
    var allowAnyOrigin: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_ANY_ORIGIN, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_ANY_ORIGIN, value).apply()

    /** Auto-start the bridge service on boot. */
    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()

    /**
     * Font used for text on labels. Stored as the enum's [key] for
     * forward-compat (we can rename displayName freely without invalidating
     * the persisted value).
     */
    var labelFont: com.alpacabos.printbridge.label.LabelFont
        get() = com.alpacabos.printbridge.label.LabelFont.fromKey(prefs.getString(KEY_LABEL_FONT, null))
        set(value) = prefs.edit().putString(KEY_LABEL_FONT, value.key).apply()

    /**
     * Paper roll type. Determines whether the renderer uses gap-based
     * label detection (`GAP n mm,0`) or continuous-mode feed (`GAP 0`).
     *
     * Stored as the enum's name for stability across renames.
     */
    var paperType: com.alpacabos.printbridge.label.PaperType
        get() = com.alpacabos.printbridge.label.PaperType.fromKey(prefs.getString(KEY_PAPER_TYPE, null))
        set(value) = prefs.edit().putString(KEY_PAPER_TYPE, value.name).apply()

    /**
     * Per-label-size calibration offsets. Each label size has its own
     * (text, barcode) X-offset pair because:
     *   1. Different physical paper widths land at different places on
     *      the print head (the printer's internal "x=0" is fixed at the
     *      head's left edge; wider paper extends further right).
     *   2. The BITMAP-vs-BARCODE coordinate skew on the SP310 may scale
     *      slightly differently with label width.
     *
     * Stored as 8 separate keys for simplicity (easier than serializing
     * a map). Defaults are 0/0 except 3x1 which has known-good values
     * from empirical tuning.
     */
    fun textOffsetFor(size: com.alpacabos.printbridge.label.TagSize): Int =
        prefs.getInt(textOffsetKey(size), defaultTextOffset(size))

    fun setTextOffsetFor(size: com.alpacabos.printbridge.label.TagSize, value: Int) {
        prefs.edit().putInt(textOffsetKey(size), value.coerceIn(-100, 100)).apply()
    }

    fun barcodeOffsetFor(size: com.alpacabos.printbridge.label.TagSize): Int =
        prefs.getInt(barcodeOffsetKey(size), defaultBarcodeOffset(size))

    fun setBarcodeOffsetFor(size: com.alpacabos.printbridge.label.TagSize, value: Int) {
        prefs.edit().putInt(barcodeOffsetKey(size), value.coerceIn(-100, 100)).apply()
    }

    private fun textOffsetKey(size: com.alpacabos.printbridge.label.TagSize) =
        "text_offset_${size.label}"

    private fun barcodeOffsetKey(size: com.alpacabos.printbridge.label.TagSize) =
        "barcode_offset_${size.label}"

    /** Built-in default text offset for [size], used when the user resets. */
    fun defaultTextOffsetFor(size: com.alpacabos.printbridge.label.TagSize): Int =
        defaultTextOffset(size)

    /** Built-in default barcode offset for [size], used when the user resets. */
    fun defaultBarcodeOffsetFor(size: com.alpacabos.printbridge.label.TagSize): Int =
        defaultBarcodeOffset(size)

    /**
     * Active template id for a given tag size. Stored as one
     * SharedPreferences key per size ("active_template_3x1", etc.) so
     * each size has its own independent default. Returns null if the
     * user hasn't picked one yet — callers should fall back to
     * [com.alpacabos.printbridge.label.template.TemplateRegistry.defaultFor].
     */
    fun activeTemplateIdFor(size: com.alpacabos.printbridge.label.TagSize): String? =
        prefs.getString(activeTemplateKey(size), null)

    fun setActiveTemplateIdFor(size: com.alpacabos.printbridge.label.TagSize, id: String?) {
        prefs.edit().apply {
            if (id == null) remove(activeTemplateKey(size)) else putString(activeTemplateKey(size), id)
            apply()
        }
    }

    private fun activeTemplateKey(size: com.alpacabos.printbridge.label.TagSize) =
        "active_template_${size.label}"

    private fun defaultTextOffset(size: com.alpacabos.printbridge.label.TagSize): Int =
        when (size) {
            com.alpacabos.printbridge.label.TagSize.SIZE_3X1 -> 0
            else -> 0
        }

    private fun defaultBarcodeOffset(size: com.alpacabos.printbridge.label.TagSize): Int =
        when (size) {
            // 0 across the board — empirically the right value on
            // gap-mode label rolls. The legacy default was 50 (tuned
            // during early continuous-mode testing where a coordinate
            // skew between BITMAP and BARCODE commands needed
            // compensation), but that value pushed barcodes off-center
            // on real label rolls.
            else -> 0
        }

    /**
     * One-shot migration from the legacy global offsets to per-size keys.
     * Runs in init {} below — checks for the old keys, copies them onto
     * the 3x1 entry (the size most users will have been calibrating), then
     * clears the legacy keys so future loads see the per-size values.
     *
     * Safe to call multiple times; if the legacy keys are absent, no-op.
     */
    private fun migrateLegacyOffsetsIfNeeded() {
        val hasLegacyText = prefs.contains(KEY_LEGACY_BITMAP_X_OFFSET)
        val hasLegacyBarcode = prefs.contains(KEY_LEGACY_BARCODE_X_OFFSET)
        if (!hasLegacyText && !hasLegacyBarcode) return

        val editor = prefs.edit()
        if (hasLegacyText) {
            val legacy = prefs.getInt(KEY_LEGACY_BITMAP_X_OFFSET, 0)
            editor.putInt(textOffsetKey(com.alpacabos.printbridge.label.TagSize.SIZE_3X1), legacy)
            editor.remove(KEY_LEGACY_BITMAP_X_OFFSET)
        }
        if (hasLegacyBarcode) {
            val legacy = prefs.getInt(KEY_LEGACY_BARCODE_X_OFFSET, 0)
            editor.putInt(barcodeOffsetKey(com.alpacabos.printbridge.label.TagSize.SIZE_3X1), legacy)
            editor.remove(KEY_LEGACY_BARCODE_X_OFFSET)
        }
        editor.apply()
    }

    init {
        migrateLegacyOffsetsIfNeeded()
    }

    /** Bundle the render-relevant settings for the renderer. */
    fun renderDefaults(): com.alpacabos.printbridge.label.RenderDefaults =
        com.alpacabos.printbridge.label.RenderDefaults(
            density = density,
            speed = speed,
            gapMm = gapMm,
            font = labelFont,
            paperType = paperType,
            offsetLookup = ::textOffsetFor,
            barcodeOffsetLookup = ::barcodeOffsetFor,
            templateLookup = ::resolveTemplateFor,
        )

    /**
     * Public API for callers that need to look up the active template
     * for a size (e.g. preview generation). Mirrors the same fallback
     * chain used by [renderDefaults]: user's active selection first,
     * then registry's default for the size, then null.
     */
    fun activeTemplateFor(size: com.alpacabos.printbridge.label.TagSize):
        com.alpacabos.printbridge.label.template.LabelTemplate? =
        resolveTemplateFor(size)

    /**
     * Resolve which template to use for a given tag size. Tries the
     * user's active selection first, then falls back to the registry's
     * default for that size. Returns null only if no templates exist
     * for the size (registry empty), in which case the renderer skips
     * the label.
     */
    private fun resolveTemplateFor(size: com.alpacabos.printbridge.label.TagSize):
        com.alpacabos.printbridge.label.template.LabelTemplate? {
        val registry = com.alpacabos.printbridge.label.template.TemplateRegistry.get(appContext)
        val activeId = activeTemplateIdFor(size)
        if (activeId != null) {
            registry.byId(activeId)?.let { return it }
        }
        return registry.defaultFor(size)
    }

    companion object {
        private const val PREFS_NAME = "alpaca_print_bridge"

        private const val KEY_HTTP_PORT = "http_port"
        private const val KEY_TAG_SIZE = "tag_size"
        private const val KEY_DENSITY = "density"
        private const val KEY_SPEED = "speed"
        private const val KEY_GAP_MM = "gap_mm"
        private const val KEY_ALLOW_ANY_ORIGIN = "allow_any_origin"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_LABEL_FONT = "label_font"
        private const val KEY_PAPER_TYPE = "paper_type"
        // Legacy keys — migrated to per-size keys on first launch of v2+.
        private const val KEY_LEGACY_BITMAP_X_OFFSET = "bitmap_x_offset"
        private const val KEY_LEGACY_BARCODE_X_OFFSET = "barcode_x_offset"

        const val DEFAULT_HTTP_PORT = 9100
        const val DEFAULT_DENSITY = 8
        const val DEFAULT_SPEED = 4
        const val DEFAULT_GAP_MM = 2.0
    }
}
