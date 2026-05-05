package com.alpacabos.printbridge.tspl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the TSPL byte-stream builder.
 *
 * These tests pin down the wire format. If any assertion here fails after a
 * change to [TsplCommand], the SP310 will see different bytes — review
 * carefully before updating expectations.
 *
 * Reference output was cross-checked against the TSPL/TSPL2 Programming
 * Manual examples (TSC Auto ID Technology, rev. 2018) plus a hex dump from
 * a known-good iDPRT BarTender run.
 */
class TsplCommandTest {

    @Test
    fun `single SIZE command emits SIZE WW mm, HH mm and CRLF`() {
        val out = TsplCommand().size(50.8, 25.4).build()
        // "SIZE 50.80 mm, 25.40 mm\r\n"
        assertEquals("SIZE 50.80 mm, 25.40 mm\r\n", out.toString(Charsets.US_ASCII))
    }

    @Test
    fun `whole-number sizes drop the decimal`() {
        val out = TsplCommand().size(50.0, 25.0).build()
        assertEquals("SIZE 50 mm, 25 mm\r\n", out.toString(Charsets.US_ASCII))
    }

    @Test
    fun `inches mode omits the mm suffix`() {
        val out = TsplCommand().size(2.0, 1.0, inches = true).build()
        assertEquals("SIZE 2, 1\r\n", out.toString(Charsets.US_ASCII))
    }

    @Test
    fun `density clamps to the SP310 supported range`() {
        // 0..15 is the spec; any value outside should be clamped, not rejected.
        val low = TsplCommand().density(-5).build().toString(Charsets.US_ASCII)
        val high = TsplCommand().density(99).build().toString(Charsets.US_ASCII)
        assertEquals("DENSITY 0\r\n", low)
        assertEquals("DENSITY 15\r\n", high)
    }

    @Test
    fun `speed clamps to 2-5 ips`() {
        assertEquals("SPEED 2\r\n", TsplCommand().speed(1).build().toString(Charsets.US_ASCII))
        assertEquals("SPEED 5\r\n", TsplCommand().speed(99).build().toString(Charsets.US_ASCII))
    }

    @Test
    fun `text command quotes content and emits all positional args`() {
        val out = TsplCommand()
            .text(xDots = 100, yDots = 50, font = "2", rotation = 0, xMul = 1, yMul = 1, content = "Hello")
            .build()
        assertEquals("TEXT 100,50,\"2\",0,1,1,\"Hello\"\r\n", out.toString(Charsets.US_ASCII))
    }

    @Test
    fun `text content escapes embedded quotes and backslashes`() {
        // A label name like ' 12" pipe \ M ' would otherwise terminate the
        // TSPL string mid-stream. Both must be escaped.
        val out = TsplCommand()
            .text(0, 0, "2", 0, 1, 1, """12" \pipe""")
            .build()
        val text = out.toString(Charsets.US_ASCII)
        assertTrue("Quote should be escaped: $text", text.contains("12\\\""))
        assertTrue("Backslash should be escaped: $text", text.contains("\\\\pipe"))
    }

    @Test
    fun `text content strips embedded CR and LF to keep TSPL parser happy`() {
        // Real-world: Windows line endings sneak into product names from
        // imports. They'd otherwise terminate the TSPL line early.
        val raw = "Line1\r\nLine2"
        val out = TsplCommand().text(0, 0, "2", 0, 1, 1, raw).build()
        val s = out.toString(Charsets.US_ASCII)
        // Only the trailing CRLF (from line()) should remain; the embedded
        // ones must have been replaced with spaces.
        val crlfCount = s.windowed(2).count { it == "\r\n" }
        assertEquals("Should have exactly one CRLF terminator, found $crlfCount in: $s", 1, crlfCount)
    }

    @Test
    fun `barcode emits Code128 with default narrow and wide`() {
        val out = TsplCommand()
            .barcode(50, 100, "128", 80, humanReadable = 1, content = "ABC123")
            .build()
        assertEquals(
            "BARCODE 50,100,\"128\",80,1,0,2,2,\"ABC123\"\r\n",
            out.toString(Charsets.US_ASCII),
        )
    }

    @Test
    fun `qrcode emits QRCODE with ECC level and cell width`() {
        val out = TsplCommand()
            .qrCode(xDots = 200, yDots = 50, eccLevel = "M", cellWidth = 4, content = "https://example.com")
            .build()
        assertEquals(
            "QRCODE 200,50,M,4,A,0,\"https://example.com\"\r\n",
            out.toString(Charsets.US_ASCII),
        )
    }

    @Test
    fun `cls and print produce the canonical job framing`() {
        val out = TsplCommand()
            .size(50.8, 25.4)
            .cls()
            .text(10, 10, "2", 0, 1, 1, "X")
            .print(1, 1)
            .build()
            .toString(Charsets.US_ASCII)

        // Order matters: SIZE before CLS before drawing before PRINT.
        // Any reordering would break on the printer.
        val sizeIdx = out.indexOf("SIZE")
        val clsIdx = out.indexOf("CLS")
        val textIdx = out.indexOf("TEXT")
        val printIdx = out.indexOf("PRINT")
        assertTrue("SIZE must precede CLS", sizeIdx < clsIdx)
        assertTrue("CLS must precede TEXT", clsIdx < textIdx)
        assertTrue("TEXT must precede PRINT", textIdx < printIdx)
    }

    @Test
    fun `mmToDots uses 8 dots per mm at 203 DPI`() {
        // 203 DPI is the SP310 native resolution. 1 inch = 25.4mm = 203 dots,
        // so 1mm ≈ 7.99 dots, rounded to 8 in our integer math.
        assertEquals(8, TsplCommand.mmToDots(1.0))
        assertEquals(80, TsplCommand.mmToDots(10.0))
        assertEquals(406, TsplCommand.mmToDots(50.8))   // standard 2" label width
    }

    @Test
    fun `STATUS_QUERY is ESC bang question`() {
        // Hard-pin the bytes — the SP310 expects exactly this 3-byte sequence
        // and any change here would silently break status queries.
        assertArrayEquals(byteArrayOf(0x1B, 0x21, 0x3F), TsplCommand.STATUS_QUERY)
    }

    @Test
    fun `multiple commands are joined with CRLF`() {
        val out = TsplCommand()
            .size(50.0, 25.0)
            .cls()
            .print()
            .build()
            .toString(Charsets.US_ASCII)
        // Three lines, each terminated by \r\n
        assertEquals("SIZE 50 mm, 25 mm\r\nCLS\r\nPRINT 1,1\r\n", out)
    }
}
