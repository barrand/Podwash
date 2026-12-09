package com.barrandfarm.podwash.data.transfer

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlinx.serialization.json.Json

/**
 * The transfer document on the wire: raw DEFLATE (RFC 1951, no header) of the UTF-8
 * JSON, the same bytes iOS makes with `NSData.compressed(using: .zlib)`
 * (docs/specs/device-transfer.md §2).
 */
object TransferCodec {
    /** Refuses to inflate past this, so a hostile payload can't exhaust memory. */
    const val MAX_INFLATED_BYTES = 64 * 1024 * 1024

    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(file: TransferFile): ByteArray =
        deflate(json.encodeToString(TransferFile.serializer(), file).encodeToByteArray())

    /** Throws [TransferFormatException] for anything that is not a transfer this app can read. */
    fun decode(bytes: ByteArray): TransferFile = TransferParser.parse(inflate(bytes))

    fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, bytes.size / 4))
            val buffer = ByteArray(64 * 1024)
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer))
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun inflate(bytes: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream(bytes.size * 4)
            val buffer = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    throw TransferFormatException("The transfer is incomplete")
                }
                out.write(buffer, 0, count)
                if (out.size() > MAX_INFLATED_BYTES) throw TransferFormatException("The transfer is too large")
            }
            return out.toByteArray()
        } catch (e: DataFormatException) {
            throw TransferFormatException("Not a PodWash transfer", e)
        } finally {
            inflater.end()
        }
    }
}
