package com.alpacabos.printbridge.label

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [LabelRenderer]. We assert on the TSPL byte stream rather than
 * the rendered pixels — testing pixel output would require an emulated
 * printhead. The byte-level checks catch the regressions that actually
 * matter: missing fields, wrong barcode types, scrambled multi-label
 * ordering, and dropped CLS/PRINT framing.
 */
class LabelRendererTest {

    private val defaults = RenderDefaults(density = 8, speed = 4, gapMm = 2.0)

    private fun renderToString(req: LabelRequest, d: RenderDefaults = defaults): String =
        LabelRenderer.render(req, d).toString(Charsets.US_ASCII)

    @Test
    fun `single 2x1 label renders SIZE GAP DENSITY SPEED CLS TEXT BARCODE PRINT in order`() {
        val req = LabelRequest(
            labels = listOf(
                LabelItem(
                    itemName = "Garden Mulch",
                    price = "12.95",
                    sku = "MLCH12",
                    barcode = "MLCH12",
                    barcodeFormat = BarcodeFormat.CODE128,
                    quantity = 1,
                ),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)

        // Required commands present
        for (cmd in listOf("SIZE", "GAP", "DENSITY", "SPEED", "CLS", "TEXT", "BARCODE", "PRINT")) {
            assertTrue("Missing $cmd in:\n$out", out.contains(cmd))
        }
        // Required ordering
        assertTrue(out.indexOf("SIZE") < out.indexOf("CLS"))
        assertTrue(out.indexOf("CLS") < out.indexOf("PRINT"))
    }

    @Test
    fun `quantity becomes the PRINT copy count not duplicated CLS-PRINT pairs`() {
        // We render one layout and let the printer make 5 copies — much
        // faster than re-rendering 5 times. If this test fails we've
        // regressed to the slow path.
        val req = LabelRequest(
            labels = listOf(
                LabelItem("Item", "1.00", "SKU1", "SKU1", BarcodeFormat.CODE128, quantity = 5),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)
        val clsCount = "CLS\r\n".toRegex().findAll(out).count()
        val printCount = "PRINT 1,5\r\n".toRegex().findAll(out).count()
        assertEquals("Expected exactly one CLS for the single distinct label", 1, clsCount)
        assertEquals("Expected one PRINT 1,5 (one set, five copies)", 1, printCount)
    }

    @Test
    fun `multiple labels each get their own CLS and PRINT block`() {
        val req = LabelRequest(
            labels = listOf(
                LabelItem("A", "1.00", "A", "A", BarcodeFormat.CODE128, 1),
                LabelItem("B", "2.00", "B", "B", BarcodeFormat.CODE128, 2),
                LabelItem("C", "3.00", "C", "C", BarcodeFormat.CODE128, 1),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)
        val clsCount = "CLS\r\n".toRegex().findAll(out).count()
        // 3 distinct items → 3 CLS, with copy counts 1, 2, 1
        assertEquals(3, clsCount)
        assertTrue(out.contains("PRINT 1,1"))
        assertTrue(out.contains("PRINT 1,2"))
    }

    @Test
    fun `EAN13 barcode passes through as the EAN13 type code`() {
        val req = LabelRequest(
            labels = listOf(
                LabelItem(
                    itemName = "Avocado",
                    price = "1.99",
                    sku = "4225",
                    barcode = "4225000000017",
                    barcodeFormat = BarcodeFormat.EAN13,
                    quantity = 1,
                ),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)
        assertTrue("Should use EAN13 TSPL code", out.contains("\"EAN13\""))
        assertTrue(out.contains("4225000000017"))
    }

    @Test
    fun `QR code uses QRCODE command not BARCODE`() {
        val req = LabelRequest(
            labels = listOf(
                LabelItem(
                    itemName = "Asset",
                    price = null,
                    sku = "AST-1",
                    barcode = "https://alpaca.example/asset/1",
                    barcodeFormat = BarcodeFormat.QR,
                    quantity = 1,
                ),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)
        assertTrue("Should emit QRCODE for QR format", out.contains("QRCODE"))
        // No BARCODE command for the same label — that would be a double-render.
        // We allow BARCODE elsewhere in the stream (other labels), but for a
        // single-item QR-only request there should be none.
        assertFalse("Should not emit BARCODE for QR-only label", out.contains("BARCODE "))
    }

    @Test
    fun `missing barcode is silently omitted, not rendered as empty`() {
        // Some items don't have barcodes (non-tracked stock, services, etc.).
        // We must not emit BARCODE "" — the SP310 firmware crashes on that.
        val req = LabelRequest(
            labels = listOf(
                LabelItem(
                    itemName = "Service Charge",
                    price = "25.00",
                    sku = "SVC",
                    barcode = null,
                    barcodeFormat = BarcodeFormat.CODE128,
                    quantity = 1,
                ),
            ),
            tagSize = TagSize.SIZE_2X1,
        )
        val out = renderToString(req)
        assertFalse("Should not emit BARCODE for null content", out.contains("BARCODE"))
        assertFalse("Should not emit empty quoted barcode", out.contains("\"\""))
        // But the rest of the label should still render.
        assertTrue(out.contains("Service Charge"))
        assertTrue(out.contains("25.00"))
    }

    @Test
    fun `price prefixes dollar sign when not already present`() {
        val req1 = LabelRequest(
            labels = listOf(LabelItem("X", "12.95", "X", "X", BarcodeFormat.CODE128, 1)),
            tagSize = TagSize.SIZE_2X1,
        )
        val req2 = LabelRequest(
            labels = listOf(LabelItem("X", "$12.95", "X", "X", BarcodeFormat.CODE128, 1)),
            tagSize = TagSize.SIZE_2X1,
        )
        assertTrue(renderToString(req1).contains("\"\$12.95\""))
        // Already-prefixed price should not become $$12.95
        assertFalse(renderToString(req2).contains("\$\$12.95"))
    }

    @Test
    fun `request options override defaults for density and speed`() {
        val req = LabelRequest(
            labels = listOf(LabelItem("X", "1.00", "X", "X", BarcodeFormat.CODE128, 1)),
            tagSize = TagSize.SIZE_2X1,
            options = PrintOptions(density = 12, speed = 3),
        )
        val out = renderToString(req)
        assertTrue("Should apply per-job density", out.contains("DENSITY 12"))
        assertTrue("Should apply per-job speed", out.contains("SPEED 3"))
        assertFalse("Should not also emit default density", out.contains("DENSITY 8"))
    }

    @Test
    fun `1x1 layout omits embedded barcode human-readable to save space`() {
        val req = LabelRequest(
            labels = listOf(LabelItem("Tiny", "1.00", "T1", "T1", BarcodeFormat.CODE128, 1)),
            tagSize = TagSize.SIZE_1X1,
        )
        val out = renderToString(req)
        // SKU is rendered separately as TEXT to fit the small tag — the
        // BARCODE command itself should request humanReadable = 0.
        // Format: BARCODE x,y,"type",h,humanReadable,...
        val barcodeLine = out.lines().first { it.startsWith("BARCODE ") }
        val parts = barcodeLine.split(",")
        // After the type field (which has its own quotes), the 5th comma
        // separates height from humanReadable. With our argument layout:
        //   BARCODE xDots,yDots,"type",h,humanReadable,rotation,narrow,wide,"content"
        assertEquals("0", parts[4])  // humanReadable should be 0
    }

    @Test
    fun `tag size selection picks the right SIZE command`() {
        for ((tagSize, expectedW) in mapOf(
            TagSize.SIZE_1X1 to "25.40",
            TagSize.SIZE_2X1 to "50.80",
            TagSize.SIZE_2X2 to "50.80",
            TagSize.SIZE_3X1 to "72",         // 72.0 → "72" via fmt
        )) {
            val req = LabelRequest(
                labels = listOf(LabelItem("X", "1.00", "X", "X", BarcodeFormat.CODE128, 1)),
                tagSize = tagSize,
            )
            val out = renderToString(req)
            val firstLine = out.lines().first()
            assertTrue(
                "Expected SIZE to start with $expectedW for $tagSize, got: $firstLine",
                firstLine.contains(expectedW),
            )
        }
    }
}
