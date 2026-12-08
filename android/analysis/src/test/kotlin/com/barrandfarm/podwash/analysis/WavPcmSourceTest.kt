package com.barrandfarm.podwash.analysis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class WavPcmSourceTest {
    private lateinit var dir: File

    @Before fun setUp() { dir = Files.createTempDirectory("wav").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun wav(rate: Int = 16_000, channels: Int = 1, pcm: ByteArray, extraChunk: Boolean = true): File {
        val list = if (extraChunk) "LIST".toByteArray() + le(3) + byteArrayOf(1, 2, 3, 0) else ByteArray(0)
        val fmt = "fmt ".toByteArray() + le(16) + le16(1) + le16(channels) + le(rate) + le(rate * 2 * channels) +
            le16(2 * channels) + le16(16)
        val data = "data".toByteArray() + le(pcm.size) + pcm
        val body = "WAVE".toByteArray() + fmt + list + data
        return File(dir, "a.wav").apply { writeBytes("RIFF".toByteArray() + le(body.size) + body) }
    }

    @Test fun readsPcmFromAnOffset() {
        val pcm = ByteArray(64_000) { (it % 100).toByte() }
        val source = WavPcmSource(wav(pcm = pcm))

        assertEquals(64_000, source.totalBytes)
        val buffer = ByteArray(1_000)
        source.openAt(32_000).use { reader ->
            assertEquals(1_000, reader.read(buffer))
            assertEquals(pcm.copyOfRange(32_000, 33_000).toList(), buffer.toList())
            var total = 1_000
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                total += n
            }
            assertEquals(32_000, total)
        }
    }

    @Test fun rejectsAudioThatIsNot16kMono() {
        assertThrows(SourceUnavailableException::class.java) { WavPcmSource(wav(rate = 44_100, pcm = ByteArray(10))) }
        assertThrows(SourceUnavailableException::class.java) { WavPcmSource(wav(channels = 2, pcm = ByteArray(8))) }
        assertThrows(SourceUnavailableException::class.java) { WavPcmSource(File(dir, "missing.wav")) }
    }

    private fun le(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
