package com.alpacabos.printbridge.label

/**
 * Type of thermal paper loaded in the printer.
 *
 * The TSPL `GAP` command behaves differently for different paper:
 *   - LABEL_GAP: `GAP n mm,0` — printer hunts for the inter-label gap
 *     by feeding paper through the gap sensor until a transition is
 *     detected. Required for stickers / die-cut labels with gaps.
 *   - CONTINUOUS: `GAP 0 mm,0` — printer just advances by the SIZE
 *     command's height, no gap detection. Required for receipt-style
 *     paper with no gaps; using LABEL_GAP on continuous paper causes
 *     the printer to feed forever looking for a gap that doesn't exist.
 *
 * Default LABEL_GAP because it's what AlpacaBOS users normally want
 * (price tag stickers).
 */
enum class PaperType(val displayName: String) {
    LABEL_GAP("Label roll (with gaps)"),
    CONTINUOUS("Continuous (receipt) roll");

    companion object {
        fun fromKey(key: String?): PaperType =
            entries.firstOrNull { it.name == key } ?: LABEL_GAP
    }
}
