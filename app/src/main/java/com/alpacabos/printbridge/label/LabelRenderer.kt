package com.alpacabos.printbridge.label

import com.alpacabos.printbridge.tspl.TsplCommand
import com.alpacabos.printbridge.tspl.TsplCommand.Companion.mmToDots

/**
 * Converts [LabelRequest] into a TSPL byte stream ready for the printer.
 *
 * Layout strategy: per-tag-size routine (no general-purpose layout engine
 * because thermal labels are too small for that to pay off). Each routine
 * positions text/barcode using dot coordinates relative to the label's
 * top-left corner.
 *
 * Coordinate system (TSPL): origin (0,0) is top-left of the printable
 * area. X grows right, Y grows down. SP310 is 203 DPI → 8 dots per mm.
 */
object LabelRenderer {

    /**
     * Build the full TSPL stream for a multi-label job.
     * Each unique label is rendered once and PRINT'd with its quantity as
     * the copy count — much faster than re-sending the layout per copy.
     */
    fun render(request: LabelRequest, defaults: RenderDefaults): ByteArray {
        val cmd = TsplCommand()

        // Job-wide setup. Re-issuing per-label is wasteful and can cause
        // micro-jitter on cheap firmware.
        cmd.size(request.tagSize.widthMm, request.tagSize.heightMm)
            .gap(request.options.gapMm ?: defaults.gapMm)
            .density(request.options.density ?: defaults.density)
            .speed(request.options.speed ?: defaults.speed)
            .direction(0)
            .reference(0, 0)

        for (item in request.labels) {
            cmd.cls()
            when (request.tagSize) {
                TagSize.SIZE_1X1 -> render1x1(cmd, item)
                TagSize.SIZE_2X1 -> render2x1(cmd, item)
                TagSize.SIZE_2X2 -> render2x2(cmd, item)
                TagSize.SIZE_3X1 -> render3x1(cmd, item)
            }
            cmd.print(sets = 1, copies = item.quantity)
        }

        return cmd.build()
    }

    // ---------- Layouts ----------
    //
    // All coordinates are in dots. Comments give the equivalent mm so the
    // intent stays readable when someone tweaks a tag layout months later.

    /**
     * 2x1 (50.8mm × 25.4mm) — the AlpacaBOS standard price tag.
     * Layout (top → bottom):
     *   Item name  (1-2 lines, font 2)
     *   Price      (large, font 4)
     *   Barcode    (Code128 typical, ~5mm tall)
     *   SKU        (small, font 1, below barcode)
     */
    private fun render2x1(cmd: TsplCommand, item: LabelItem) {
        val widthDots = mmToDots(50.8)        // 406 dots
        val centerX = widthDots / 2

        // --- Item name ---
        // Wrap to 2 lines if needed. Max ~24 chars per line at font 2 (12px wide).
        val nameLines = wrapText(item.itemName, maxChars = 24, maxLines = 2)
        if (nameLines.size == 1) {
            renderCentered(cmd, nameLines[0], centerX, 12, fontSize = 2)
        } else {
            renderCentered(cmd, nameLines[0], centerX, 4, fontSize = 2)
            renderCentered(cmd, nameLines[1], centerX, 22, fontSize = 2)
        }

        // --- Price ---
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            renderCentered(cmd, priceText, centerX, 44, fontSize = 4)
        }

        // --- Barcode ---
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            val barcodeWidthDots = mmToDots(40.0)  // 320 dots
            val xStart = (widthDots - barcodeWidthDots) / 2
            cmd.barcode(
                xDots = xStart,
                yDots = 96,
                type = item.barcodeFormat.tsplCode,
                heightDots = 50,    // ~6.25mm
                humanReadable = 0,  // we render SKU separately for tighter control
                rotation = 0,
                narrow = 2,
                wide = 2,
                content = item.barcode,
            )
        } else if (item.barcodeFormat == BarcodeFormat.QR && !item.barcode.isNullOrBlank()) {
            // QR fits in the right half; left half stays for text
            cmd.qrCode(
                xDots = widthDots - mmToDots(20.0),
                yDots = 30,
                cellWidth = 4,
                content = item.barcode,
            )
        }

        // --- SKU under barcode ---
        item.sku?.let { renderCentered(cmd, it, centerX, 158, fontSize = 1) }
    }

    /**
     * 1x1 (25.4mm × 25.4mm) — compact asset tag.
     * No room for two-line item names; truncate aggressively.
     */
    private fun render1x1(cmd: TsplCommand, item: LabelItem) {
        val widthDots = mmToDots(25.4)        // 203 dots
        val centerX = widthDots / 2

        val nameTruncated = if (item.itemName.length > 16) item.itemName.take(15) + "…" else item.itemName
        renderCentered(cmd, nameTruncated, centerX, 4, fontSize = 1)

        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            renderCentered(cmd, priceText, centerX, 24, fontSize = 3)
        }

        if (!item.barcode.isNullOrBlank()) {
            val barcodeWidthDots = mmToDots(20.0)
            val xStart = (widthDots - barcodeWidthDots) / 2
            cmd.barcode(
                xDots = xStart,
                yDots = 76,
                type = item.barcodeFormat.tsplCode,
                heightDots = 40,
                humanReadable = 0,
                narrow = 2,
                wide = 2,
                content = item.barcode,
            )
        }

        item.sku?.let { renderCentered(cmd, it, centerX, 140, fontSize = 1) }
    }

    /**
     * 2x2 (50.8mm × 50.8mm) — full-info tag with vendor/category space.
     * Used for higher-end items where shoppers want detail.
     */
    private fun render2x2(cmd: TsplCommand, item: LabelItem) {
        val widthDots = mmToDots(50.8)
        val centerX = widthDots / 2

        val nameLines = wrapText(item.itemName, maxChars = 24, maxLines = 3)
        nameLines.forEachIndexed { i, line ->
            renderCentered(cmd, line, centerX, 8 + (i * 22), fontSize = 2)
        }

        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            renderCentered(cmd, priceText, centerX, 100, fontSize = 5)
        }

        // Optional vendor line (from extra fields)
        item.extra["vendor"]?.let {
            renderCentered(cmd, it, centerX, 170, fontSize = 1)
        }

        if (!item.barcode.isNullOrBlank()) {
            val barcodeWidthDots = mmToDots(40.0)
            val xStart = (widthDots - barcodeWidthDots) / 2
            cmd.barcode(
                xDots = xStart,
                yDots = 220,
                type = item.barcodeFormat.tsplCode,
                heightDots = 80,
                humanReadable = 0,
                narrow = 2,
                wide = 2,
                content = item.barcode,
            )
        }

        item.sku?.let { renderCentered(cmd, it, centerX, 320, fontSize = 1) }
    }

    /**
     * 3x1 (72mm × 25.4mm) — full-width retail price tag.
     *
     * Layout: name large at the top, price huge below, barcode stretched
     * to fill horizontal space, SKU as small text at the bottom.
     *
     * Sizing strategy uses TSPL's xMul/yMul scale factors rather than just
     * picking a different built-in font, so the print is genuinely large
     * (built-in fonts top out at 32×48 dots which still looks small on
     * a 200+ dot tall label).
     *
     * Width math: 1" label at 203 DPI ≈ 203 dots tall, 576 dots wide for
     * 72mm. Code128 width = (11 * char_count + 35) * narrow_module dots,
     * so for typical SKUs the natural width is 70-300 dots. We bump
     * narrow_module up to fill more horizontal space when the barcode
     * is short.
     */
    private fun render3x1(cmd: TsplCommand, item: LabelItem) {
        val widthDots = mmToDots(72.0)        // 576 dots
        val heightDots = mmToDots(25.4)       // ~203 dots
        val centerX = widthDots / 2

        // --- Item name. Font 3 (16×24) at xMul=2,yMul=2 → 32×48 effective.
        // Wraps to 2 lines for long names, dropping back to 1× scale on
        // line 2 so the label still fits.
        val nameLines = wrapText(item.itemName, maxChars = 16, maxLines = 2)
        if (nameLines.size == 1) {
            renderCentered(cmd, nameLines[0], centerX, 8, fontSize = 3, xMul = 2, yMul = 2)
        } else {
            // Name overflowed 16 chars — drop to single-scale 2-line layout
            // using font 2 (12×20). This is a fallback; most retail item
            // names fit on one line.
            renderCentered(cmd, nameLines[0], centerX, 4, fontSize = 2, xMul = 2, yMul = 1)
            renderCentered(cmd, nameLines[1], centerX, 26, fontSize = 2, xMul = 2, yMul = 1)
        }

        // --- Price. Font 4 (24×32) at xMul=2,yMul=2 → 48×64 effective.
        // This is the visual hero of the label — should be the first thing
        // you see at arm's length.
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            val y = if (nameLines.size == 1) 60 else 56
            renderCentered(cmd, priceText, centerX, y, fontSize = 4, xMul = 2, yMul = 2)
        }

        // --- Barcode. Stretch to fill ~60mm by varying narrow_module.
        // Code128 width = (11*chars + 35) * narrow. We want ~480 dots,
        // so narrow ≈ 480 / (11*chars + 35).
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            val barcodeChars = item.barcode.length
            // Target width: 480 dots (~60mm). Solve for narrow module.
            val targetWidth = 480
            val narrow = when (item.barcodeFormat) {
                BarcodeFormat.CODE128 -> {
                    val divisor = 11 * barcodeChars + 35
                    (targetWidth / divisor).coerceIn(2, 6)
                }
                BarcodeFormat.CODE39 -> {
                    val divisor = 16 * barcodeChars + 35
                    (targetWidth / divisor).coerceIn(2, 5)
                }
                // Fixed-width formats: bump narrow up if content is short.
                BarcodeFormat.EAN13, BarcodeFormat.UPCA -> 3
                BarcodeFormat.EAN8 -> 4
                else -> 2
            }
            val estimatedWidth = when (item.barcodeFormat) {
                BarcodeFormat.CODE128 -> (11 * barcodeChars + 35) * narrow
                BarcodeFormat.CODE39 -> (16 * barcodeChars + 35) * narrow
                BarcodeFormat.EAN13 -> 95 * narrow + 22
                BarcodeFormat.EAN8 -> 67 * narrow + 22
                BarcodeFormat.UPCA -> 95 * narrow + 22
                else -> (11 * barcodeChars + 35) * narrow
            }
            val maxWidth = (widthDots * 0.92).toInt()
            val actualWidth = minOf(estimatedWidth, maxWidth)
            val xStart = ((widthDots - actualWidth) / 2).coerceAtLeast(8)

            cmd.barcode(
                xDots = xStart,
                yDots = if (nameLines.size == 1) 122 else 110,
                type = item.barcodeFormat.tsplCode,
                heightDots = 50,    // Slightly shorter so SKU has clean margin
                humanReadable = 0,
                rotation = 0,
                narrow = narrow,
                wide = narrow,
                content = item.barcode,
            )
        } else if (item.barcodeFormat == BarcodeFormat.QR && !item.barcode.isNullOrBlank()) {
            // QR — bigger, centered to the right of the price.
            cmd.qrCode(
                xDots = widthDots - mmToDots(24.0),
                yDots = 30,
                cellWidth = 6,
                content = item.barcode,
            )
        }

        // --- SKU. Font 2 (12×20) at xMul=2 → 24×20 effective. Wider but
        // not taller, so it reads as a clean reference line under the bars.
        item.sku?.let {
            renderCentered(cmd, it, centerX, heightDots - 22, fontSize = 2, xMul = 2, yMul = 1)
        }
    }

    // ---------- Helpers ----------

    /**
     * TSPL has no native horizontal centering. We approximate the rendered
     * width using a per-font-size character cell width and offset x manually.
     *
     * Char widths at xMul=yMul=1 (from TSPL programmer's manual, font column):
     *   Font 1 = 8px, Font 2 = 12px, Font 3 = 16px, Font 4 = 24px, Font 5 = 32px
     */
    private fun renderCentered(
        cmd: TsplCommand,
        text: String,
        centerX: Int,
        y: Int,
        fontSize: Int,
        xMul: Int = 1,
        yMul: Int = 1,
    ) {
        if (text.isBlank()) return
        val charWidth = when (fontSize) {
            1 -> 8; 2 -> 12; 3 -> 16; 4 -> 24; 5 -> 32; else -> 12
        }
        val pixelWidth = text.length * charWidth * xMul
        val x = (centerX - pixelWidth / 2).coerceAtLeast(0)
        cmd.text(x, y, font = fontSize.toString(), rotation = 0, xMul = xMul, yMul = yMul, content = text)
    }

    /**
     * Word-wrap a string to fit a max char count per line, capped at maxLines.
     * If the string overflows maxLines, the last line gets an ellipsis.
     * Falls back to hard-cut if a single word is wider than [maxChars].
     */
    private fun wrapText(text: String, maxChars: Int, maxLines: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val words = text.split(' ').filter { it.isNotBlank() }
        val lines = mutableListOf<String>()
        var current = StringBuilder()

        for (word in words) {
            // Word longer than a whole line — hard split
            if (word.length > maxChars) {
                if (current.isNotEmpty()) {
                    lines += current.toString()
                    current = StringBuilder()
                }
                lines += word.take(maxChars - 1) + "…"
                if (lines.size >= maxLines) return lines
                continue
            }
            val candidateLen = if (current.isEmpty()) word.length else current.length + 1 + word.length
            if (candidateLen <= maxChars) {
                if (current.isNotEmpty()) current.append(' ')
                current.append(word)
            } else {
                lines += current.toString()
                if (lines.size >= maxLines) {
                    // Trim last line and add ellipsis
                    val last = lines.removeAt(lines.lastIndex)
                    lines += if (last.length > maxChars - 1) last.take(maxChars - 1) + "…" else "$last…"
                    return lines
                }
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty() && lines.size < maxLines) lines += current.toString()
        return lines
    }

}

/**
 * Defaults applied when [LabelRequest.options] doesn't specify a value.
 * Sourced from [com.alpacabos.printbridge.settings.PrinterSettings].
 */
data class RenderDefaults(
    val density: Int = 8,
    val speed: Int = 4,
    val gapMm: Double = 2.0,
    val font: LabelFont? = null,
    val paperType: PaperType = PaperType.LABEL_GAP,
    /**
     * Function that returns the empirical X-axis offset (in printer dots)
     * for bitmap placements, given a label size. Compensates for the
     * SP310's BITMAP-vs-BARCODE coordinate skew. Different sizes can
     * have different offsets because the skew is a function of the
     * label width.
     *
     * Default returns 0 for any size.
     */
    val offsetLookup: (TagSize) -> Int = { 0 },
    /**
     * Function that returns the empirical X-axis offset (in printer dots)
     * for BARCODE commands, given a label size. Independent from
     * [offsetLookup] because BITMAP and BARCODE use different coordinate
     * origins on the SP310.
     *
     * Default returns 0 for any size.
     */
    val barcodeOffsetLookup: (TagSize) -> Int = { 0 },
    /**
     * Function that returns the [LabelTemplate] to use for a given tag
     * size. The renderer walks the template's elements in order. Wired
     * up by [com.alpacabos.printbridge.settings.PrinterSettings] to
     * combine the user's active-template selection with the
     * [com.alpacabos.printbridge.label.template.TemplateRegistry]
     * fallbacks.
     *
     * Returns null if no template applies — the renderer treats that
     * as "skip this label entirely" (no crash).
     */
    val templateLookup: (TagSize) -> com.alpacabos.printbridge.label.template.LabelTemplate? = { null },
)
