package com.barrandfarm.podwash.data.transfer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransferCodecTest {
    private val contracts = File(requireNotNull(System.getProperty("podwash.contracts")))

    @Test
    fun `the contract document round trips through the wire encoding`() {
        val document = TransferParser.parse(File(contracts, "transfer/transfer.v1.json").readBytes())
        val wire = TransferCodec.encode(document)
        assertTrue("compressed", wire.size < File(contracts, "transfer/transfer.v1.json").length())
        assertEquals(document, TransferCodec.decode(wire))
    }

    @Test
    fun `reads raw deflate made by another implementation`() {
        // Python zlib.compressobj(9, DEFLATED, -15): the raw DEFLATE iOS's `.zlib` writes.
        val bytes = byteArrayOf(
            21, -53, 61, 10, -128, 48, 12, 6, -48, -69, 124, -77, -76, -72, -10, 30, 78, -30, 16, 52, 69, -95, 127, 36,
            65, 5, -15, -18, -38, -7, -15, 30, -60, 42, -103, 12, 1, -83, 110, 23, -23, -18, 76, -88, 104, 100, -63,
            -128, -109, 69, -113, 90, 16, -58, -95, -13, 74, 106, -118, 48, 63, -120, -52, -37, 36, -23, 95, -69, 89,
            -45, -32, 61, -33, -108, 91, 98, -73, -42, -20, -69, -30, 93, -34, 15
        )
        assertEquals(
            """{"format":"podwash.transfer","version":1,"podcasts":[{"feedUrl":"https://example.com/feed"}]}""",
            TransferCodec.inflate(bytes).decodeToString()
        )
        assertEquals(listOf("https://example.com/feed"), TransferCodec.decode(bytes).podcasts.map { it.feedUrl })
    }

    @Test
    fun `writes no zlib or gzip header`() {
        val wire = TransferCodec.deflate("hello hello hello".encodeToByteArray())
        assertFalse("zlib header", wire[0] == 0x78.toByte())
        assertFalse("gzip header", wire[0] == 0x1f.toByte() && wire[1] == 0x8b.toByte())
        assertEquals("hello hello hello", TransferCodec.inflate(wire).decodeToString())
    }

    @Test
    fun `garbage, truncated, wrong and newer documents are rejected`() {
        val newer = TransferCodec.deflate("""{"format":"podwash.transfer","version":2}""".encodeToByteArray())
        val other = TransferCodec.deflate("""{"format":"other","version":1}""".encodeToByteArray())
        val whole = TransferCodec.deflate("""{"format":"podwash.transfer","version":1}""".encodeToByteArray())
        for (bytes in listOf(byteArrayOf(1, 2, 3, 4), whole.copyOf(whole.size / 2), newer, other)) {
            try {
                TransferCodec.decode(bytes)
                fail("accepted ${bytes.size} bytes")
            } catch (_: TransferFormatException) {
            }
        }
    }
}
