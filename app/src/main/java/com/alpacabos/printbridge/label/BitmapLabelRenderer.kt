package com.alpacabos.printbridge.label

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.alpacabos.printbridge.tspl.TsplCommand
import com.alpacabos.printbridge.tspl.TsplCommand.Companion.mmToDots
import kotlin.math.ceil

/**
 * Bitmap-based label renderer.
 *
 * Why bitmap rendering?
 * The SP310's built-in fonts are blocky 1980s-era bitmap fonts. They're
 * fine for warehouse / shipping labels but never look good on retail
 * price tags. Modern POS systems render labels as bitmaps using the host
 * device's font engine, then ship the bitmap to the printer over USB.
 *
 * Architecture: hybrid.
 *   - Text: rendered with Android Canvas + Typeface. Each piece of text
 *     is drawn into its own tightly-cropped bitmap, then sent via TSPL
 *     BITMAP at an explicitly-computed (x,y) position. This guarantees
 *     that text and barcode alignment use the same coordinate system,
 *     so they line up reliably.
 *   - Barcodes: TSPL native BARCODE/QRCODE commands.
 *
 * Why shrink-wrapped text bitmaps instead of full-width bitmaps?
 * Earlier versions of this renderer created a single bitmap the full
 * width of the label and centered text within it. That worked when text
 * was the only thing on the row, but the resulting bitmap and the native
 * BARCODE command don't always agree on where the printer's "left edge"
 * is — leaving text and barcode visually offset on the physical label.
 * By cropping each text bitmap to its actual rendered width and
 * positioning it with `xDots = centerX - bitmapWidth/2`, we use the same
 * positioning math as renderTsplBarcode, and the two always align.
 */
object BitmapLabelRenderer {

    /**
     * Per-render X offset, set at the start of render() and read by
     * sendBitmap. Stored on the singleton because every label in a job
     * uses the same value and we want to avoid threading it through
     * every helper signature.
     *
     * NOT thread-safe across concurrent print jobs from different
     * threads; the print queue serializes jobs anyway, so this is fine
     * in practice.
     */
    @Volatile private var currentBitmapXOffset: Int = 0

    /** Per-render X offset for BARCODE commands. See [currentBitmapXOffset]. */
    @Volatile private var currentBarcodeXOffset: Int = 0

    /** Pixels per mm for preview bitmaps. Higher than the printer's
     *  8 dots/mm so the preview is readable on a screen.
     *  Float because Canvas APIs all use Float coordinates. */
    private const val PREVIEW_SCALE: Float = 16f

    /** Build the full TSPL stream for a multi-label job. */
    fun render(
        request: LabelRequest,
        defaults: RenderDefaults,
        context: Context? = null,
    ): ByteArray {
        val cmd = TsplCommand()
        val typeface = (defaults.font ?: LabelFont.SANS).toTypeface(context)
        // Look up offsets for THIS label size — different sizes have
        // independently-tuned calibration values.
        currentBitmapXOffset = defaults.offsetLookup(request.tagSize)
        currentBarcodeXOffset = defaults.barcodeOffsetLookup(request.tagSize)

        // GAP and SIZE are both paper-type dependent.
        //
        // LABEL_GAP: the printer's gap sensor handles inter-label
        //   feeding; we use the tag size's declared dimensions verbatim.
        //
        // CONTINUOUS: there's no gap to detect, so the printer just
        //   advances by the SIZE-declared height. We compute the
        //   minimum height that fits the active template's content,
        //   plus a small bottom margin. This means short content prints
        //   on short paper, long content (wrapped names, etc.) prints
        //   on as much paper as needed — no clipping, no fixed heights
        //   to maintain when templates change.
        val effectiveGapMm: Double
        val effectiveHeightMm: Double
        when (defaults.paperType) {
            PaperType.LABEL_GAP -> {
                effectiveGapMm = request.options.gapMm ?: defaults.gapMm
                effectiveHeightMm = request.tagSize.heightMm
            }
            PaperType.CONTINUOUS -> {
                effectiveGapMm = 0.0
                val template = defaults.templateLookup(request.tagSize)
                effectiveHeightMm = if (template != null) {
                    continuousHeightForTemplate(template).coerceAtLeast(request.tagSize.heightMm)
                } else {
                    request.tagSize.heightMm
                }
            }
        }

        cmd.size(request.tagSize.widthMm, effectiveHeightMm)
            .gap(effectiveGapMm)
            .density(request.options.density ?: defaults.density)
            .speed(request.options.speed ?: defaults.speed)
            .direction(0)
            .reference(0, 0)

        for (item in request.labels) {
            cmd.cls()
            // Render via template if one is provided — this is the path
            // for production. Fall back to legacy hardcoded layouts only
            // if no template is registered for the size (defensive: a
            // misconfigured app shouldn't fail to print entirely).
            val template = defaults.templateLookup(request.tagSize)
            if (template != null) {
                renderTemplate(cmd, item, template, request.tagSize, effectiveHeightMm, typeface)
            } else {
                when (request.tagSize) {
                    TagSize.SIZE_1X1 -> render1x1(cmd, item, typeface)
                    TagSize.SIZE_2X1 -> render2x1(cmd, item, typeface)
                    TagSize.SIZE_2X2 -> render2x2(cmd, item, typeface)
                    TagSize.SIZE_3X1 -> render3x1(cmd, item, typeface)
                }
            }
            cmd.print(sets = 1, copies = item.quantity)
        }
        return cmd.build()
    }

    /**
     * Render a single label to a Bitmap suitable for on-screen display.
     *
     * Used by [PreviewRegistry] to capture what each printed label
     * looked like, and by the preview UI to show those captures. The
     * output is a PNG-friendly white-background bitmap with all
     * elements drawn via Canvas — this is NOT the same as the printer-
     * targeted output (which uses TSPL barcode commands and 1-bit
     * dithered text bitmaps).
     *
     * Both outputs SHOULD be visually identical; minor differences
     * are unavoidable because the printer's barcode rendering uses
     * its native firmware, while the preview draws barcodes with
     * Android-side bar logic. Close enough for a sanity check.
     *
     * Scale: 1mm = [PREVIEW_SCALE] dots so the bitmap is large enough
     * to be readable on a screen (8 dots/mm is the printer's native
     * resolution but renders too small for previews).
     */
    fun renderPreview(
        item: LabelItem,
        template: com.alpacabos.printbridge.label.template.LabelTemplate,
        tagSize: TagSize,
        context: Context?,
        defaults: RenderDefaults,
    ): Bitmap {
        val typeface = (defaults.font ?: LabelFont.SANS).toTypeface(context)
        // Compute label height the same way the renderer does for the
        // declared paper type — preview should reflect actual print
        // boundaries.
        val labelHeightMm = when (defaults.paperType) {
            PaperType.LABEL_GAP -> tagSize.heightMm
            PaperType.CONTINUOUS -> continuousHeightForTemplate(template).coerceAtLeast(tagSize.heightMm)
        }
        val widthPx = (tagSize.widthMm * PREVIEW_SCALE).toInt()
        val heightPx = (labelHeightMm * PREVIEW_SCALE).toInt()

        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        // Draw a thin border so the preview's edges are visible against
        // a white app background.
        val borderPaint = Paint().apply {
            color = Color.LTGRAY
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawRect(0f, 0f, (widthPx - 1).toFloat(), (heightPx - 1).toFloat(), borderPaint)

        for (element in template.elements) {
            drawPreviewElement(canvas, item, element, widthPx, heightPx, typeface)
        }
        return bitmap
    }

    /**
     * Per-element draw for the preview canvas. Mirrors the structure
     * of [renderElement] but draws to a Bitmap via Android Canvas
     * instead of emitting TSPL.
     */
    private fun drawPreviewElement(
        canvas: Canvas,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.TemplateElement,
        widthPx: Int,
        heightPx: Int,
        typeface: Typeface,
    ) {
        when (element) {
            is com.alpacabos.printbridge.label.template.TextElement ->
                drawPreviewText(canvas, item, element, widthPx, heightPx, typeface)
            is com.alpacabos.printbridge.label.template.BarcodeElement ->
                drawPreviewBarcode(canvas, item, element, widthPx)
            is com.alpacabos.printbridge.label.template.QrcodeElement ->
                drawPreviewQrcode(canvas, item, element)
            is com.alpacabos.printbridge.label.template.LineElement ->
                drawPreviewLine(canvas, element)
            is com.alpacabos.printbridge.label.template.BoxElement ->
                drawPreviewBox(canvas, element)
        }
    }

    private fun drawPreviewText(
        canvas: Canvas,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.TextElement,
        widthPx: Int,
        heightPx: Int,
        typeface: Typeface,
    ) {
        val raw = resolveField(item, element.field) ?: return
        if (element.ifPresent && raw.isBlank()) return
        val text = element.prefix + raw + element.suffix

        // The renderer uses a different scale (8 dots/mm) than the
        // preview ([PREVIEW_SCALE] dots/mm). Font sizes from the JSON
        // are expressed in printer dots; we scale them up for preview.
        val previewScale: Float = PREVIEW_SCALE / 8f
        val maxWidthPx = if (element.maxWidthMm > 0) {
            (element.maxWidthMm * PREVIEW_SCALE).toInt()
        } else {
            (widthPx * 0.92).toInt()
        }
        val maxHeightPx = if (element.verticalCenter) {
            (heightPx * 0.95).toInt()
        } else {
            ((element.maxSizePx + 4) * previewScale).toInt()
        }
        // For auto-fit, we mimic the renderer's autoFitTextSize logic
        // but for preview pixel sizes.
        val sizePx: Float = if (element.fontSizePx != null) {
            (element.fontSizePx * previewScale).toFloat()
        } else {
            autoFitPreviewTextSize(
                text = text,
                maxWidthPx = maxWidthPx,
                maxHeightPx = maxHeightPx,
                maxSize = (element.maxSizePx * previewScale).toFloat(),
                minSize = (element.minSizePx * previewScale).toFloat(),
                typeface = typeface,
                bold = element.bold,
            )
        }

        val paint = Paint().apply {
            isAntiAlias = true
            color = Color.BLACK
            textSize = sizePx
            this.typeface = if (element.bold) Typeface.create(typeface, Typeface.BOLD) else typeface
        }

        // Multi-line support: split on newlines, render each centered.
        val lines = text.split("\n")
        val fm = paint.fontMetrics
        val lineHeight = fm.bottom - fm.top
        val totalHeight = lineHeight * lines.size

        val topYPx = if (element.verticalCenter) {
            ((heightPx - totalHeight) / 2f).coerceAtLeast(0f)
        } else {
            (element.yMm * PREVIEW_SCALE).toFloat()
        }

        // Draw each line, centering each independently if the element
        // is x-centered, otherwise left-aligning at the resolved x.
        val firstBaselineY = topYPx - fm.top
        for ((i, line) in lines.withIndex()) {
            if (line.isEmpty()) continue
            val lineWidth = paint.measureText(line)
            val xPx = when (element.xMm) {
                is com.alpacabos.printbridge.label.template.Coord.Center ->
                    ((widthPx - lineWidth) / 2f).coerceAtLeast(0f)
                is com.alpacabos.printbridge.label.template.Coord.Mm ->
                    (element.xMm.value * PREVIEW_SCALE).toFloat()
            }
            canvas.drawText(line, xPx, firstBaselineY + i * lineHeight, paint)
        }
    }

    private fun drawPreviewBarcode(
        canvas: Canvas,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.BarcodeElement,
        widthPx: Int,
    ) {
        val data = resolveField(item, element.field) ?: return
        if (element.ifPresent && data.isBlank()) return
        // Preview-only: we don't render a real scannable barcode (would
        // need a barcode library). Instead we draw a placeholder pattern
        // of fixed-width bars so the user can see SHAPE and POSITION,
        // even if the bars themselves don't encode the real data.
        // Visually conveys "barcode goes here" without faking
        // scanability.
        val maxWidthPx = if (element.maxWidthMm != null) {
            (element.maxWidthMm * PREVIEW_SCALE).toInt()
        } else {
            (widthPx * 0.85).toInt()
        }
        val barcodeHeightPx = element.heightDots * (PREVIEW_SCALE / 8f)
        val xStart = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center ->
                ((widthPx - maxWidthPx) / 2f).coerceAtLeast(4f)
            is com.alpacabos.printbridge.label.template.Coord.Mm ->
                (element.xMm.value * PREVIEW_SCALE).toFloat()
        }
        val yPx = (element.yMm * PREVIEW_SCALE).toFloat()
        val paint = Paint().apply { color = Color.BLACK }

        // Draw a synthetic bar pattern derived from the data string —
        // not a real Code128 encoding, but enough variation that
        // different inputs LOOK different in the preview.
        val barCount = (maxWidthPx / 4).coerceAtLeast(20)
        val barWidth = maxWidthPx.toFloat() / barCount
        for (i in 0 until barCount) {
            // Pseudo-random-looking but deterministic from the data:
            // hash the (data, i) pair to decide bar/space.
            val charCode = data[i % data.length].code
            val draw = ((charCode + i * 7) and 0x3) != 0  // ~75% bars
            if (draw) {
                val x = xStart + i * barWidth
                canvas.drawRect(x, yPx, x + barWidth * 0.7f, yPx + barcodeHeightPx, paint)
            }
        }
    }

    private fun drawPreviewQrcode(
        canvas: Canvas,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.QrcodeElement,
    ) {
        val data = resolveField(item, element.field) ?: return
        if (element.ifPresent && data.isBlank()) return
        // Same caveat as barcode: synthetic, not a real QR. Draw a
        // square checkerboard-ish pattern as a placeholder.
        val xPx = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0f
            is com.alpacabos.printbridge.label.template.Coord.Mm -> (element.xMm.value * PREVIEW_SCALE).toFloat()
        }
        val yPx = (element.yMm * PREVIEW_SCALE).toFloat()
        val sizePx = element.cellWidth * 25f * (PREVIEW_SCALE / 8f)
        val paint = Paint().apply { color = Color.BLACK }
        val cells = 25
        val cellPx = sizePx / cells
        for (cy in 0 until cells) {
            for (cx in 0 until cells) {
                val charCode = data[(cy * cells + cx) % data.length].code
                if ((charCode + cx + cy) and 0x1 == 0) {
                    canvas.drawRect(
                        xPx + cx * cellPx, yPx + cy * cellPx,
                        xPx + (cx + 1) * cellPx, yPx + (cy + 1) * cellPx,
                        paint,
                    )
                }
            }
        }
    }

    private fun drawPreviewLine(
        canvas: Canvas,
        element: com.alpacabos.printbridge.label.template.LineElement,
    ) {
        val xPx = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0f
            is com.alpacabos.printbridge.label.template.Coord.Mm -> (element.xMm.value * PREVIEW_SCALE).toFloat()
        }
        val yPx = (element.yMm * PREVIEW_SCALE).toFloat()
        val widthPx = (element.widthMm * PREVIEW_SCALE).toFloat()
        val thicknessPx = (element.thicknessDots * (PREVIEW_SCALE / 8f))
        val paint = Paint().apply { color = Color.BLACK }
        canvas.drawRect(xPx, yPx, xPx + widthPx, yPx + thicknessPx, paint)
    }

    private fun drawPreviewBox(
        canvas: Canvas,
        element: com.alpacabos.printbridge.label.template.BoxElement,
    ) {
        val xPx = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0f
            is com.alpacabos.printbridge.label.template.Coord.Mm -> (element.xMm.value * PREVIEW_SCALE).toFloat()
        }
        val yPx = (element.yMm * PREVIEW_SCALE).toFloat()
        val widthPx = (element.widthMm * PREVIEW_SCALE).toFloat()
        val heightPx = (element.heightMm * PREVIEW_SCALE).toFloat()
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = (element.thicknessDots * (PREVIEW_SCALE / 8f))
        }
        canvas.drawRect(xPx, yPx, xPx + widthPx, yPx + heightPx, paint)
    }

    private fun autoFitPreviewTextSize(
        text: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
        maxSize: Float,
        minSize: Float,
        typeface: Typeface,
        bold: Boolean,
    ): Float {
        val paint = Paint().apply {
            isAntiAlias = true
            this.typeface = if (bold) Typeface.create(typeface, Typeface.BOLD) else typeface
        }
        // Multi-line aware: widest line for width check, total stack
        // height for height check. Mirrors the printer-rendering
        // autoFitTextSize so previews match prints.
        val lines = text.split("\n")
        var size = maxSize
        while (size > minSize) {
            paint.textSize = size
            val widestLine = lines.maxOf { paint.measureText(it) }
            val fm = paint.fontMetrics
            val lineHeight = fm.bottom - fm.top
            val totalHeight = lineHeight * lines.size
            if (widestLine <= maxWidthPx && totalHeight <= maxHeightPx) return size
            size -= 1f
        }
        return minSize
    }

    /**
     * Walk a template's elements and emit TSPL for each. Used in place
     * of the hardcoded `render3x1` etc. methods when a template is
     * registered for the tag size.
     *
     * Order matters: elements are rendered in the order they appear in
     * the JSON, so later elements overlay earlier ones (TSPL is
     * accumulative — new commands draw on top of existing canvas state).
     */
    private fun renderTemplate(
        cmd: TsplCommand,
        item: LabelItem,
        template: com.alpacabos.printbridge.label.template.LabelTemplate,
        tagSize: TagSize,
        labelHeightMm: Double,
        typeface: Typeface,
    ) {
        val widthDots = mmToDots(tagSize.widthMm)
        val heightDots = mmToDots(labelHeightMm)
        for (element in template.elements) {
            renderElement(cmd, item, element, widthDots, heightDots, typeface)
        }
    }

    /**
     * Render a single template element. Each element type has its own
     * placement and content rules. Elements with `if_present=true` and
     * a missing/blank field are skipped silently — that's the mechanism
     * for optional fields like vendor.
     */
    private fun renderElement(
        cmd: TsplCommand,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.TemplateElement,
        widthDots: Int,
        heightDots: Int,
        typeface: Typeface,
    ) {
        when (element) {
            is com.alpacabos.printbridge.label.template.TextElement ->
                renderTextElement(cmd, item, element, widthDots, heightDots, typeface)
            is com.alpacabos.printbridge.label.template.BarcodeElement ->
                renderBarcodeElement(cmd, item, element, widthDots)
            is com.alpacabos.printbridge.label.template.QrcodeElement ->
                renderQrcodeElement(cmd, item, element)
            is com.alpacabos.printbridge.label.template.LineElement ->
                renderLineElement(cmd, element)
            is com.alpacabos.printbridge.label.template.BoxElement ->
                renderBoxElement(cmd, element)
        }
    }

    private fun renderTextElement(
        cmd: TsplCommand,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.TextElement,
        widthDots: Int,
        heightDots: Int,
        typeface: Typeface,
    ) {
        val raw = resolveField(item, element.field) ?: return
        if (element.ifPresent && raw.isBlank()) return
        val text = element.prefix + raw + element.suffix

        // Determine text size: explicit pixel size takes priority,
        // otherwise auto-fit between min and max within max_width.
        val maxWidthPx = if (element.maxWidthMm > 0) {
            mmToDots(element.maxWidthMm)
        } else {
            (widthDots * 0.92).toInt()
        }
        // Height ceiling: for verticalCenter elements (e.g. simple-text
        // prints), the text can use the whole label height — auto-fit
        // sizes lines down so they all fit. For normal positioned
        // elements, the height ceiling matches the element's max font
        // size since multi-line wasn't envisioned for those.
        val maxHeightPx = if (element.verticalCenter) {
            (heightDots * 0.95).toInt()
        } else {
            element.maxSizePx + 4
        }
        val sizePx: Float = element.fontSizePx?.toFloat() ?: autoFitTextSize(
            text = text,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            maxSize = element.maxSizePx.toFloat(),
            minSize = element.minSizePx.toFloat(),
            typeface = typeface,
            bold = element.bold,
        )

        val centerX = widthDots / 2
        val xDots = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> centerX
            is com.alpacabos.printbridge.label.template.Coord.Mm -> mmToDots(element.xMm.value)
        }
        // Vertical positioning. When verticalCenter is true, position
        // the text so its center lines up with the label's vertical
        // center — works well for single-line "fill the whole label"
        // text. For multi-line text, total height = lineCount × ~1.2 × sizePx.
        val yDots = if (element.verticalCenter) {
            val lineCount = text.count { it == '\n' } + 1
            val approxBitmapHeight = (sizePx * 1.2f * lineCount).toInt()
            ((heightDots - approxBitmapHeight) / 2).coerceAtLeast(0)
        } else {
            mmToDots(element.yMm)
        }

        val centered = element.xMm is com.alpacabos.printbridge.label.template.Coord.Center
        drawText(
            cmd = cmd,
            text = text,
            anchorX = xDots,
            topY = yDots,
            sizePx = sizePx,
            typeface = typeface,
            bold = element.bold,
            leftAligned = !centered,
        )
    }

    private fun renderBarcodeElement(
        cmd: TsplCommand,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.BarcodeElement,
        widthDots: Int,
    ) {
        val barcode = resolveField(item, element.field) ?: return
        if (element.ifPresent && barcode.isBlank()) return
        if (element.format == com.alpacabos.printbridge.label.BarcodeFormat.QR) {
            // Should be a QrcodeElement, but accept the misconfiguration
            // gracefully.
            return
        }
        val maxWidth = if (element.maxWidthMm != null) {
            mmToDots(element.maxWidthMm)
        } else {
            (widthDots * 0.95).toInt()
        }
        renderTsplBarcode(
            cmd = cmd,
            barcode = barcode,
            format = element.format,
            yDots = mmToDots(element.yMm),
            heightDots = element.heightDots,
            widthDotsContainer = widthDots,
            maxWidthDots = maxWidth,
            narrow = element.narrowDots,
        )
    }

    private fun renderQrcodeElement(
        cmd: TsplCommand,
        item: LabelItem,
        element: com.alpacabos.printbridge.label.template.QrcodeElement,
    ) {
        val data = resolveField(item, element.field) ?: return
        if (element.ifPresent && data.isBlank()) return
        val xDots = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0  // QR isn't a great center fit
            is com.alpacabos.printbridge.label.template.Coord.Mm -> mmToDots(element.xMm.value)
        }
        cmd.qrCode(xDots, mmToDots(element.yMm), cellWidth = element.cellWidth, content = data)
    }

    private fun renderLineElement(
        cmd: TsplCommand,
        element: com.alpacabos.printbridge.label.template.LineElement,
    ) {
        val xDots = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0
            is com.alpacabos.printbridge.label.template.Coord.Mm -> mmToDots(element.xMm.value)
        }
        cmd.bar(xDots, mmToDots(element.yMm), mmToDots(element.widthMm), element.thicknessDots)
    }

    private fun renderBoxElement(
        cmd: TsplCommand,
        element: com.alpacabos.printbridge.label.template.BoxElement,
    ) {
        val xDots = when (element.xMm) {
            is com.alpacabos.printbridge.label.template.Coord.Center -> 0
            is com.alpacabos.printbridge.label.template.Coord.Mm -> mmToDots(element.xMm.value)
        }
        val yDots = mmToDots(element.yMm)
        val w = mmToDots(element.widthMm)
        val h = mmToDots(element.heightMm)
        // Draw 4 BAR commands forming an outline. TSPL has a BOX
        // command but emulating with BARs gives consistent thickness
        // control across all printer firmwares.
        val t = element.thicknessDots
        cmd.bar(xDots, yDots, w, t)                       // top
        cmd.bar(xDots, yDots + h - t, w, t)               // bottom
        cmd.bar(xDots, yDots, t, h)                       // left
        cmd.bar(xDots + w - t, yDots, t, h)               // right
    }

    /**
     * Map a template field name to a value on the LabelItem. Special-
     * cased fields ("item_name", "price", "sku", "barcode") map to
     * named properties; anything else is looked up in [LabelItem.extra].
     * Returns null if the field has no value (e.g. price is null AND
     * not in extra).
     */
    private fun resolveField(item: LabelItem, field: String): String? = when (field) {
        "item_name", "name" -> item.itemName.takeIf { it.isNotBlank() }
        "price" -> item.price
        "sku" -> item.sku
        "barcode" -> item.barcode
        else -> item.extra[field]
    }

    // ---------- Per-size layouts ----------

    /**
     * 3x1 (76mm × 25.4mm = 608 × 203 dots) — full retail price tag.
     *
     * Width is the physical paper width (~76-77mm depending on stock).
     * The SP310 print head is 72mm wide, so the printer's left ~2mm of
     * label paper is unprintable; content positioned at xDots=0 actually
     * lands ~2mm in from the paper's left edge. By using the FULL paper
     * width (608 dots) as our centering reference, both text and barcode
     * end up centered relative to the visible paper.
     */
    private fun render3x1(cmd: TsplCommand, item: LabelItem, typeface: Typeface) {
        val widthDots = mmToDots(76.0)        // 608
        val centerX = widthDots / 2

        val nameSize = autoFitTextSize(
            text = item.itemName,
            maxWidthPx = (widthDots * 0.92).toInt(),
            maxHeightPx = 40,
            maxSize = 36f,
            minSize = 20f,
            typeface = typeface,
            bold = true,
        )
        drawText(cmd, item.itemName, centerX, topY = 2, sizePx = nameSize, typeface = typeface, bold = true)

        // Price baseline: 50 dots reserved for name (font + padding + gap).
        val priceY = 56
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            val priceSize = autoFitTextSize(
                text = priceText,
                maxWidthPx = (widthDots * 0.92).toInt(),
                maxHeightPx = 56,
                maxSize = 52f,
                minSize = 30f,
                typeface = typeface,
                bold = true,
            )
            drawText(cmd, priceText, centerX, topY = priceY, sizePx = priceSize, typeface = typeface, bold = true)
        }

        // Barcode position: 60 dots reserved for the price.
        val barcodeY = 122
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            renderTsplBarcode(cmd, item.barcode, item.barcodeFormat, barcodeY, 50, widthDots, (widthDots * 0.85).toInt())
        } else if (item.barcodeFormat == BarcodeFormat.QR && !item.barcode.isNullOrBlank()) {
            cmd.qrCode(widthDots - mmToDots(22.0), 6, cellWidth = 5, content = item.barcode)
        }

        // SKU below barcode. Y = barcodeY + barcodeHeight + small gap.
        item.sku?.let {
            drawText(cmd, it, centerX, topY = barcodeY + 52, sizePx = 16f, typeface = typeface, bold = false)
        }
    }

    /**
     * 2x1 (50.8mm × 25.4mm = ~406 × 203 dots) — standard retail price tag.
     */
    private fun render2x1(cmd: TsplCommand, item: LabelItem, typeface: Typeface) {
        val widthDots = mmToDots(50.8)
        val centerX = widthDots / 2

        val nameSize = autoFitTextSize(
            text = item.itemName,
            maxWidthPx = (widthDots * 0.92).toInt(),
            maxHeightPx = 36,
            maxSize = 32f,
            minSize = 16f,
            typeface = typeface,
            bold = true,
        )
        drawText(cmd, item.itemName, centerX, topY = 2, sizePx = nameSize, typeface = typeface, bold = true)

        // Price baseline: 46 dots reserved for name area.
        val priceY = 50
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            val priceSize = autoFitTextSize(
                text = priceText,
                maxWidthPx = (widthDots * 0.92).toInt(),
                maxHeightPx = 50,
                maxSize = 46f,
                minSize = 26f,
                typeface = typeface,
                bold = true,
            )
            drawText(cmd, priceText, centerX, topY = priceY, sizePx = priceSize, typeface = typeface, bold = true)
        }

        val barcodeY = 116
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            renderTsplBarcode(cmd, item.barcode, item.barcodeFormat, barcodeY, 46, widthDots, (widthDots * 0.82).toInt())
        } else if (item.barcodeFormat == BarcodeFormat.QR && !item.barcode.isNullOrBlank()) {
            cmd.qrCode(widthDots - mmToDots(20.0), 6, cellWidth = 4, content = item.barcode)
        }

        item.sku?.let {
            drawText(cmd, it, centerX, topY = barcodeY + 48, sizePx = 14f, typeface = typeface, bold = false)
        }
    }

    /** 1x1 (25.4mm × 25.4mm = ~203 × 203 dots) — compact tag. */
    private fun render1x1(cmd: TsplCommand, item: LabelItem, typeface: Typeface) {
        val widthDots = mmToDots(25.4)
        val centerX = widthDots / 2

        val cappedName = if (item.itemName.length > 14) item.itemName.take(13) + "…" else item.itemName
        val nameSize = autoFitTextSize(
            text = cappedName,
            maxWidthPx = (widthDots * 0.95).toInt(),
            maxHeightPx = 22,
            maxSize = 20f,
            minSize = 11f,
            typeface = typeface,
            bold = true,
        )
        drawText(cmd, cappedName, centerX, topY = 2, sizePx = nameSize, typeface = typeface, bold = true)

        val priceY = 32
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            val priceSize = autoFitTextSize(
                text = priceText,
                maxWidthPx = (widthDots * 0.95).toInt(),
                maxHeightPx = 36,
                maxSize = 34f,
                minSize = 18f,
                typeface = typeface,
                bold = true,
            )
            drawText(cmd, priceText, centerX, topY = priceY, sizePx = priceSize, typeface = typeface, bold = true)
        }

        val barcodeY = 84
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            renderTsplBarcode(cmd, item.barcode, item.barcodeFormat, barcodeY, 70, widthDots, (widthDots * 0.85).toInt())
        }

        item.sku?.let {
            drawText(cmd, it, centerX, topY = barcodeY + 74, sizePx = 11f, typeface = typeface, bold = false)
        }
    }

    /** 2x2 (50.8mm × 50.8mm = ~406 × 406 dots) — premium product tag. */
    private fun render2x2(cmd: TsplCommand, item: LabelItem, typeface: Typeface) {
        val widthDots = mmToDots(50.8)
        val centerX = widthDots / 2

        val nameSize = autoFitTextSize(
            text = item.itemName,
            maxWidthPx = (widthDots * 0.92).toInt(),
            maxHeightPx = 32,
            maxSize = 28f,
            minSize = 14f,
            typeface = typeface,
            bold = true,
        )
        drawText(cmd, item.itemName, centerX, topY = 16, sizePx = nameSize, typeface = typeface, bold = true)

        val priceY = 64
        item.price?.let {
            val priceText = if (it.startsWith("$")) it else "$$it"
            val priceSize = autoFitTextSize(
                text = priceText,
                maxWidthPx = (widthDots * 0.92).toInt(),
                maxHeightPx = 60,
                maxSize = 56f,
                minSize = 30f,
                typeface = typeface,
                bold = true,
            )
            drawText(cmd, priceText, centerX, topY = priceY, sizePx = priceSize, typeface = typeface, bold = true)
        }

        item.extra["vendor"]?.let {
            drawText(cmd, it, centerX, topY = 150, sizePx = 16f, typeface = typeface, bold = false)
        }

        val barcodeY = 200
        if (!item.barcode.isNullOrBlank() && item.barcodeFormat != BarcodeFormat.QR) {
            renderTsplBarcode(cmd, item.barcode, item.barcodeFormat, barcodeY, 100, widthDots, (widthDots * 0.85).toInt())
        }

        item.sku?.let {
            drawText(cmd, it, centerX, topY = barcodeY + 110, sizePx = 18f, typeface = typeface, bold = false)
        }
    }

    // ---------- Text drawing primitives ----------

    /**
     * Draw a string into a bitmap sized to the actual rendered text width,
     * then ship it to the printer at (centerX − bitmapWidth/2, topY).
     *
     * Advantages over a wide-bitmap-with-internal-centering approach:
     *   - Text and barcode use identical centering math, so they line up.
     *   - Bitmap data is smaller (fewer white pixels to encode), making
     *     USB transfer faster.
     *   - Centering is a function of TSPL coordinates, not Canvas
     *     internals — easier to reason about.
     */
    private fun drawText(
        cmd: TsplCommand,
        text: String,
        // For backward compat with the legacy renderers, this param's
        // name is kept as the original. Semantics: when leftAligned=false
        // (default), this is the X coordinate where the bitmap's CENTER
        // should land (centerX in the old code). When leftAligned=true,
        // this is the X coordinate of the bitmap's LEFT edge.
        anchorX: Int = 0,
        centerX: Int = anchorX,  // legacy name, alias of anchorX
        topY: Int,
        sizePx: Float,
        typeface: Typeface,
        bold: Boolean,
        leftAligned: Boolean = false,
    ) {
        if (text.isBlank()) return

        // Supersample factor. Set per-glyph based on script:
        //
        // Devanagari (Hindi etc.) at any size NEEDS supersampling to
        // avoid the regular-row stripe artifact in dense vertical
        // strokes and the continuous शिरोरेखा headline. Without it,
        // Hindi multi-line prints come out striped.
        //
        // Latin (and most other scripts) does NOT need supersampling.
        // At small/medium font sizes, supersampling actually MAKES
        // English worse — it produces gray-edge pixels that, after
        // binarization, leave the same kind of stripe artifact we
        // were trying to avoid. Direct 1× rendering with hinted text
        // gives the cleanest binarized 1-bit output for Latin text.
        //
        // We detect Devanagari via Unicode block U+0900-U+097F. Any
        // codepoint in this range triggers supersampling.
        val hasDevanagari = text.any { it.code in 0x0900..0x097F }
        val ss = if (hasDevanagari) 2 else 1

        val paint = Paint().apply {
            // Anti-alias on for smooth edges. Subpixel text OFF because
            // LCD-style RGB stripe positioning produces visible stripe
            // artifacts when binarized to 1-bit for thermal print.
            //
            // isLinearText is size-dependent (see notes below). The
            // 80px threshold compares to the *target* font size, not
            // the supersampled size, so we still gate by sizePx not
            // (sizePx * ss).
            //
            // 80px is empirical: at that size, hinting matters less
            // (each stroke is ~10+ dots wide and dominates AA edges),
            // and the subpixel-stripe artifact starts to appear.
            isAntiAlias = true
            isSubpixelText = false
            isLinearText = sizePx >= 80f
            color = Color.BLACK
            textSize = sizePx * ss
            this.typeface = if (bold) Typeface.create(typeface, Typeface.BOLD) else typeface
        }
        val fm = paint.fontMetrics

        // Split on newlines so users typing multi-line text in the
        // Custom Print screen get actual line breaks. A single-line
        // string is just a 1-element list — same code path either way.
        val lines = text.split("\n")
        // Per-line bounds at the supersampled scale.
        val lineBounds = lines.map { line ->
            val r = android.graphics.Rect()
            paint.getTextBounds(line, 0, line.length, r)
            r
        }
        // Padding in supersample-space; will be halved on downsample.
        val padding = 4 * ss
        val visualW = lineBounds.maxOf { it.right - it.left }.coerceAtLeast(1)
        val bitmapW = visualW + padding * 2
        val lineHeight = ceil(fm.bottom - fm.top).toInt()
        val bitmapH = lineHeight * lines.size + padding * 2

        // Render at supersampled resolution. Force even dimensions so
        // the 2x downsample doesn't have an odd leftover row/column.
        val ssW = if (bitmapW % ss == 0) bitmapW else bitmapW + 1
        val ssH = if (bitmapH % ss == 0) bitmapH else bitmapH + 1

        val ssBitmap = Bitmap.createBitmap(ssW, ssH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(ssBitmap)
        canvas.drawColor(Color.WHITE)

        paint.textAlign = Paint.Align.LEFT
        for ((i, line) in lines.withIndex()) {
            if (line.isEmpty()) continue
            val lineW = lineBounds[i].right - lineBounds[i].left
            val xOffset = padding + (visualW - lineW) / 2 - lineBounds[i].left
            val baselineY = padding - fm.top + i * lineHeight
            canvas.drawText(line, xOffset.toFloat(), baselineY, paint)
        }

        // Downsample 2x2 → 1x1 with luma averaging. Each output pixel is
        // the mean luma of the 4 supersample pixels covering it. This
        // preserves edge detail while producing smooth gray gradients
        // that binarize without artifacts. Output bitmap stored as
        // ARGB so sendBitmap's existing path can consume it unchanged.
        val outW = ssW / ss
        val outH = ssH / ss
        val outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                var lumaSum = 0
                for (dy in 0 until ss) {
                    for (dx in 0 until ss) {
                        val px = ssBitmap.getPixel(x * ss + dx, y * ss + dy)
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        lumaSum += (r * 299 + g * 587 + b * 114) / 1000
                    }
                }
                val avgLuma = lumaSum / (ss * ss)
                val gray = (avgLuma and 0xFF)
                outBitmap.setPixel(x, y, (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray)
            }
        }
        ssBitmap.recycle()

        val xDots = if (leftAligned) {
            anchorX
        } else {
            (centerX - outW / 2).coerceAtLeast(0)
        }
        sendBitmap(cmd, outBitmap, xDots, topY)
    }

    /**
     * Find the largest font size that fits text within [maxWidthPx] and
     * [maxHeightPx]. Linear search in 0.5px steps from max down to min.
     *
     * For multi-line text (split on `\n`), the width check uses the
     * widest line and the height check uses lineHeight × lineCount.
     */
    private fun autoFitTextSize(
        text: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
        maxSize: Float,
        minSize: Float,
        typeface: Typeface,
        bold: Boolean,
    ): Float {
        val paint = Paint().apply {
            isAntiAlias = true
            this.typeface = if (bold) Typeface.create(typeface, Typeface.BOLD) else typeface
        }
        val lines = text.split("\n")
        var size = maxSize
        while (size > minSize) {
            paint.textSize = size
            // Widest line determines the width check.
            val widestLine = lines.maxOf { paint.measureText(it) }
            val fm = paint.fontMetrics
            val lineHeight = fm.bottom - fm.top
            val totalHeight = lineHeight * lines.size
            if (widestLine <= maxWidthPx && totalHeight <= maxHeightPx) return size
            size -= 0.5f
        }
        return minSize
    }

    // ---------- Bitmap → TSPL transfer ----------

    private fun sendBitmap(cmd: TsplCommand, bitmap: Bitmap, xDots: Int, yDots: Int) {
        val w = bitmap.width
        val h = bitmap.height
        val widthBytes = (w + 7) / 8
        // Initialize to 0xFF (all white). Black pixels clear bits to 0.
        val data = ByteArray(widthBytes * h) { 0xFF.toByte() }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = (r * 299 + g * 587 + b * 114) / 1000
                // Standard 50% luma threshold. Earlier iterations
                // pushed this up to 200/240 in pursuit of a stripe
                // artifact that turned out to be unrelated to threshold,
                // and the higher value fattened glyphs visibly. 128 is
                // the right value: it puts AA-shaded pixels on the
                // appropriate side of black/white based on actual gray
                // intensity.
                if (luma < 128) {
                    val byteIdx = y * widthBytes + (x / 8)
                    val bitIdx = 7 - (x % 8)
                    data[byteIdx] = (data[byteIdx].toInt() and (1 shl bitIdx).inv()).toByte()
                }
            }
        }
        cmd.bitmap(xDots + currentBitmapXOffset, yDots, widthBytes, h, data)
    }

    /**
     * Compute the minimum SIZE height (in mm) needed to render every
     * element in the template without clipping. Used in continuous
     * mode where there's no fixed label height — we want to print
     * exactly as much paper as the content needs.
     *
     * For each element, we compute its "bottom extent" — the lowest Y
     * coordinate (y_mm + estimated rendered height). The label height
     * is the max bottom extent + a small margin to avoid descenders
     * touching the cut line.
     */
    private fun continuousHeightForTemplate(
        template: com.alpacabos.printbridge.label.template.LabelTemplate,
    ): Double {
        if (template.elements.isEmpty()) return 0.0
        val dotsPerMm = 8.0
        val maxBottom = template.elements.maxOf { element ->
            when (element) {
                is com.alpacabos.printbridge.label.template.TextElement -> {
                    val sizePx = element.fontSizePx ?: element.maxSizePx
                    if (element.verticalCenter) {
                        // Vertically centered text: extent equals the
                        // text height itself (centered around middle).
                        // Add a tiny margin so descenders aren't cut.
                        sizePx / dotsPerMm + 2.0
                    } else {
                        element.yMm + sizePx / dotsPerMm
                    }
                }
                is com.alpacabos.printbridge.label.template.BarcodeElement ->
                    element.yMm + element.heightDots / dotsPerMm
                is com.alpacabos.printbridge.label.template.QrcodeElement ->
                    element.yMm + (element.cellWidth * 25) / dotsPerMm
                is com.alpacabos.printbridge.label.template.LineElement ->
                    element.yMm + element.thicknessDots / dotsPerMm
                is com.alpacabos.printbridge.label.template.BoxElement ->
                    element.yMm + element.heightMm
            }
        }
        // Add a 2mm bottom margin for safety. Without it, descenders
        // (g, p, y) could land right at the cut line and look chopped.
        return maxBottom + 2.0
    }

    // ---------- TSPL native barcode helper ----------

    private fun renderTsplBarcode(
        cmd: TsplCommand,
        barcode: String,
        format: BarcodeFormat,
        yDots: Int,
        heightDots: Int,
        widthDotsContainer: Int,
        targetWidthDots: Int = (widthDotsContainer * 0.85).toInt(),
        maxWidthDots: Int = (widthDotsContainer * 0.95).toInt(),
        // If null, narrow is auto-chosen based on barcode length to fill
        // targetWidthDots. Caller can override (e.g. for tighter density
        // on small labels).
        narrow: Int? = null,
    ) {
        val barcodeChars = barcode.length
        val effectiveNarrow = narrow ?: when (format) {
            BarcodeFormat.CODE128 -> {
                val divisor = 11 * barcodeChars + 35
                (targetWidthDots / divisor).coerceIn(2, 6)
            }
            BarcodeFormat.CODE39 -> {
                val divisor = 16 * barcodeChars + 35
                (targetWidthDots / divisor).coerceIn(2, 5)
            }
            BarcodeFormat.EAN13, BarcodeFormat.UPCA -> 3
            BarcodeFormat.EAN8 -> 4
            else -> 2
        }
        val estimatedWidth = when (format) {
            BarcodeFormat.CODE128 -> (11 * barcodeChars + 35) * effectiveNarrow
            BarcodeFormat.CODE39 -> (16 * barcodeChars + 35) * effectiveNarrow
            BarcodeFormat.EAN13 -> 95 * effectiveNarrow + 22
            BarcodeFormat.EAN8 -> 67 * effectiveNarrow + 22
            BarcodeFormat.UPCA -> 95 * effectiveNarrow + 22
            else -> (11 * barcodeChars + 35) * effectiveNarrow
        }
        val actualWidth = minOf(estimatedWidth, maxWidthDots)
        val xStart = ((widthDotsContainer - actualWidth) / 2).coerceAtLeast(4)

        cmd.barcode(
            xDots = xStart + currentBarcodeXOffset,
            yDots = yDots,
            type = format.tsplCode,
            heightDots = heightDots,
            humanReadable = 0,
            rotation = 0,
            narrow = effectiveNarrow,
            wide = effectiveNarrow,
            content = barcode,
        )
    }
}
