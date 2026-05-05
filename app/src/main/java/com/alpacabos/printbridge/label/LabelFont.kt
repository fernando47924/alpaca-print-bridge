package com.alpacabos.printbridge.label

import android.content.Context
import android.graphics.Typeface

/**
 * Font choices available for label text rendering.
 *
 * Curated selection — only fonts that survive 1-bit thermal printing
 * at small sizes. Specifically excluded:
 *   - Serifs (Times, Georgia): hairline strokes disappear at 203 DPI / 1-bit
 *   - Light/Thin weights: too anaemic when dithered to monochrome
 *   - Decorative/script: illegible after threshold conversion
 *
 * Two sources for typefaces:
 *   - [SANS], [SANS_CONDENSED], [MONO]: system fonts always present on Android
 *   - [INTER]: bundled as an asset under res/font/inter_bold.ttf
 *
 * Adding a new font: drop the .ttf into res/font, add an enum entry,
 * extend [toTypeface] with the resource lookup. The dropdown in
 * SettingsActivity will pick it up automatically.
 */
enum class LabelFont(val key: String, val displayName: String) {
    /** Android system default (Roboto on most devices). Clean, neutral. */
    SANS("sans", "Sans-serif (Roboto)"),

    /** Roboto Condensed — narrower glyphs, fits longer item names. */
    SANS_CONDENSED("sans_condensed", "Sans-serif Condensed"),

    /** Monospaced (Droid Sans Mono / monospace family). Industrial / receipt look. */
    MONO("mono", "Monospaced"),

    /** Inter Bold — slightly more "designed" than Roboto. Bundled font asset. */
    INTER("inter", "Inter Bold (bundled)"),
    ;

    /**
     * Resolve to an Android Typeface. Returns the system default if
     * the bundled asset isn't loadable for any reason (missing file,
     * version skew, etc.).
     */
    fun toTypeface(context: Context?): Typeface {
        return when (this) {
            SANS -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            SANS_CONDENSED -> {
                // "sans-serif-condensed" is a system family alias on Android
                // 4.1+; falls back to SANS_SERIF on devices that don't have it.
                runCatching { Typeface.create("sans-serif-condensed", Typeface.NORMAL) }
                    .getOrNull() ?: Typeface.SANS_SERIF
            }
            MONO -> Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            INTER -> {
                // Loaded from res/font/inter_bold.ttf via the Resources.getFont
                // API. Requires API 26+ (which we already require). If the
                // resource is missing, fall back to SANS rather than crash.
                if (context == null) return Typeface.SANS_SERIF
                runCatching {
                    val resId = context.resources.getIdentifier("inter_bold", "font", context.packageName)
                    if (resId != 0) context.resources.getFont(resId) else Typeface.SANS_SERIF
                }.getOrDefault(Typeface.SANS_SERIF)
            }
        }
    }

    companion object {
        fun fromKey(key: String?): LabelFont = entries.find { it.key == key } ?: SANS
    }
}
