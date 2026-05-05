package com.alpacabos.printbridge.tspl

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * TSPL (TSC Printer Language) command builder for iDPRT SP310.
 *
 * The SP310 speaks TSPL natively; the iDPRT Android SDK is a thin wrapper
 * around the same byte stream we build here. By generating TSPL ourselves
 * we avoid pulling a closed-source AAR, can unit test the output, and
 * keep the door open for other TSPL-compatible printers (TSC, Munbyn,
 * Rongta, etc.) without code changes.
 *
 * Reference: TSPL/TSPL2 Programming Manual (TSC Auto ID Technology) and
 * SP310 user guide. Commands are CRLF-terminated ASCII; image and bitmap
 * payloads are appended as raw bytes after their header.
 *
 * All commands write to an internal buffer; call [build] to get the byte
 * array to send over USB bulk transfer. The buffer is single-use — create
 * a new instance per label batch.
 */
class TsplCommand {

    private val buf = ByteArrayOutputStream(2048)
    // SP310 firmware ships with GB18030/PC437 codepages; ASCII is always safe.
    // For non-ASCII we'd need CODEPAGE + a matching encoding — out of scope
    // for v1 since AlpacaBOS labels are ASCII-only (item names, SKU, price).
    private val charset: Charset = Charsets.US_ASCII

    /**
     * BITMAP — transfer a 1-bit-per-pixel bitmap to the printer's image
     * buffer. The header is ASCII; the bitmap data is raw bytes (no
     * line terminator until after the bytes are sent).
     *
     * Format on the wire:
     *   "BITMAP x,y,widthBytes,heightDots,mode," + raw bytes + CRLF
     *
     * widthBytes = ceil(widthDots / 8). Each bit = one printer dot;
     * 1 = white (background), 0 = black (printed). Yes, inverted from
     * what you'd expect — TSPL convention. Pixels are packed MSB-first
     * within each byte, rows top-to-bottom.
     *
     * mode: 0 = OVERWRITE, 1 = OR with existing buffer, 2 = XOR.
     * For our use (one bitmap per label) OVERWRITE (0) is correct.
     */
    fun bitmap(
        xDots: Int,
        yDots: Int,
        widthBytes: Int,
        heightDots: Int,
        data: ByteArray,
        mode: Int = 0,
    ): TsplCommand {
        val expectedSize = widthBytes * heightDots
        require(data.size == expectedSize) {
            "BITMAP data size mismatch: expected $expectedSize bytes (${widthBytes}w * ${heightDots}h), got ${data.size}"
        }
        // Header line — note no CRLF before the bitmap bytes.
        val header = "BITMAP $xDots,$yDots,$widthBytes,$heightDots,$mode,"
        buf.write(header.toByteArray(charset))
        buf.write(data)
        buf.write(CRLF)
        return this
    }

    /** Append a raw TSPL line. Caller is responsible for command syntax. */
    private fun line(cmd: String): TsplCommand {
        buf.write(cmd.toByteArray(charset))
        buf.write(CRLF)
        return this
    }

    /**
     * SIZE — label dimensions. Units default to mm; pass [inches]=true for inches.
     * SP310 max printable width is 72 mm (2.83"); attempting wider sizes
     * silently truncates on the right edge.
     */
    fun size(widthMm: Double, heightMm: Double, inches: Boolean = false): TsplCommand {
        val unit = if (inches) "" else " mm"
        return line("SIZE ${fmt(widthMm)}$unit, ${fmt(heightMm)}$unit")
    }

    /** GAP between labels (typically 2-3mm for die-cut stock). */
    fun gap(gapMm: Double, offsetMm: Double = 0.0): TsplCommand =
        line("GAP ${fmt(gapMm)} mm, ${fmt(offsetMm)} mm")

    /** DIRECTION — 0 = print bottom-up, 1 = top-down. SP310 default is 0. */
    fun direction(d: Int): TsplCommand = line("DIRECTION $d")

    /** REFERENCE — origin offset in dots (1mm ≈ 8 dots at 203 DPI). */
    fun reference(xDots: Int, yDots: Int): TsplCommand = line("REFERENCE $xDots,$yDots")

    /** DENSITY — 0 (lightest) to 15 (darkest). SP310 ships at 8. */
    fun density(level: Int): TsplCommand =
        line("DENSITY ${level.coerceIn(0, 15)}")

    /** SPEED — inches per second. SP310 supports 2, 3, 4, 5. */
    fun speed(ips: Int): TsplCommand =
        line("SPEED ${ips.coerceIn(2, 5)}")

    /** CLS — clear the image buffer. Always issue before drawing. */
    fun cls(): TsplCommand = line("CLS")

    /**
     * TEXT — render a string at (x,y) using a built-in font.
     * Fonts on SP310:
     *   "1" = 8x12,  "2" = 12x20, "3" = 16x24, "4" = 24x32,
     *   "5" = 32x48, "6" = 14x19, "7" = 21x27, "8" = 14x25
     * Rotation is 0/90/180/270. xMul/yMul scale 1..10.
     */
    fun text(
        xDots: Int,
        yDots: Int,
        font: String,
        rotation: Int = 0,
        xMul: Int = 1,
        yMul: Int = 1,
        content: String,
    ): TsplCommand {
        val safe = escape(content)
        return line("""TEXT $xDots,$yDots,"$font",$rotation,$xMul,$yMul,"$safe"""")
    }

    /**
     * BARCODE — 1D barcode. type is the TSPL code, e.g. "128", "39", "EAN13", "EAN8".
     * heightDots is the bar height in dots; 80-120 is typical for 25mm tags.
     * humanReadable: 0 = none, 1 = below barcode, 2 = above barcode.
     * narrow/wide are bar widths in dots; for Code128 use narrow=2, wide=2.
     */
    fun barcode(
        xDots: Int,
        yDots: Int,
        type: String,
        heightDots: Int,
        humanReadable: Int = 1,
        rotation: Int = 0,
        narrow: Int = 2,
        wide: Int = 2,
        content: String,
    ): TsplCommand {
        val safe = escape(content)
        return line(
            "BARCODE $xDots,$yDots,\"$type\",$heightDots,$humanReadable,$rotation,$narrow,$wide,\"$safe\""
        )
    }

    /**
     * QRCODE — 2D QR code.
     * eccLevel: L, M, Q, H. cellWidth: 1..10 (try 4 for 25mm tags).
     * mode: "A" = auto, "M" = manual.
     */
    fun qrCode(
        xDots: Int,
        yDots: Int,
        eccLevel: String = "M",
        cellWidth: Int = 4,
        mode: String = "A",
        rotation: Int = 0,
        content: String,
    ): TsplCommand {
        val safe = escape(content)
        return line(
            "QRCODE $xDots,$yDots,$eccLevel,$cellWidth,$mode,$rotation,\"$safe\""
        )
    }

    /** BAR — solid black rectangle, useful for separators. */
    fun bar(xDots: Int, yDots: Int, widthDots: Int, heightDots: Int): TsplCommand =
        line("BAR $xDots,$yDots,$widthDots,$heightDots")

    /** BOX — outlined rectangle with line thickness. */
    fun box(
        xStart: Int,
        yStart: Int,
        xEnd: Int,
        yEnd: Int,
        thicknessDots: Int = 2,
    ): TsplCommand =
        line("BOX $xStart,$yStart,$xEnd,$yEnd,$thicknessDots")

    /**
     * PRINT — flush the image buffer to the printhead.
     * sets is the number of label sets; copies is duplicates per set.
     * For a single label of one item, use PRINT 1,1.
     */
    fun print(sets: Int = 1, copies: Int = 1): TsplCommand =
        line("PRINT $sets,$copies")

    /** CUT — only valid on cutter-equipped models. SP310 base model lacks a cutter. */
    fun cut(): TsplCommand = line("CUT")

    /** SOUND — beep the printer. count = number of beeps, intervalMs = duration. */
    fun sound(count: Int, intervalMs: Int): TsplCommand =
        line("SOUND $count,$intervalMs")

    /** Send the printer to its idle/feed-ready state. Useful after errors. */
    fun home(): TsplCommand = line("HOME")

    /** Raw passthrough for commands not yet wrapped. Use sparingly. */
    fun raw(s: String): TsplCommand = line(s)

    /** Final byte buffer to ship over USB. */
    fun build(): ByteArray = buf.toByteArray()

    private fun fmt(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString() else "%.2f".format(d)

    /** Escape characters that would break TSPL string parsing. */
    private fun escape(s: String): String =
        s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", " ")
            .replace("\n", " ")

    companion object {
        private val CRLF = byteArrayOf(0x0D, 0x0A)

        /** SP310 native resolution: 203 dots per inch. 1 mm ≈ 8 dots. */
        const val DOTS_PER_MM = 8

        fun mmToDots(mm: Double): Int = (mm * DOTS_PER_MM).toInt()

        /**
         * Status query (TSPL-2 ESC '?'). Returns 1 byte; bits indicate:
         *   0x04 = paper jam, 0x08 = out of paper, 0x10 = head open,
         *   0x20 = paused, 0x80 = printing.
         * Send this on its own (not part of a print job) and read 1 byte back.
         */
        val STATUS_QUERY: ByteArray = byteArrayOf(0x1B, 0x21, 0x3F)
    }
}
