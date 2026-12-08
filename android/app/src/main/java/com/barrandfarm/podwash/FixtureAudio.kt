package com.barrandfarm.podwash

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import com.barrandfarm.podwash.core.MuteInterval
import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.ceil
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

internal data class FixtureAudio(val dataStart: Long, val dataSize: Int) {
    val durationMs: Long get() = dataSize.toLong() * 1_000 / BytesPerSample / SampleRate

    companion object {
        const val SampleRate = 16_000
        const val BytesPerSample = 2

        fun read(file: File): FixtureAudio = RandomAccessFile(file, "r").use { wav ->
            require(wav.readTag() == "RIFF") { "Expected the Phase 0 WAV file." }
            wav.skipBytes(4)
            require(wav.readTag() == "WAVE")
            var validFormat = false
            while (wav.filePointer + 8 <= wav.length()) {
                val tag = wav.readTag()
                val size = Integer.reverseBytes(wav.readInt()).toLong()
                val start = wav.filePointer
                require(size >= 0 && start + size <= wav.length()) { "The WAV chunk is incomplete." }
                when (tag) {
                    "fmt " -> {
                        require(size >= 16)
                        val encoding = wav.readLittleEndianShort()
                        val channels = wav.readLittleEndianShort()
                        val rate = Integer.reverseBytes(wav.readInt())
                        wav.skipBytes(6)
                        val bits = wav.readLittleEndianShort()
                        require(encoding == 1 && channels == 1 && rate == SampleRate && bits == 16) {
                            "This prototype expects 16 kHz mono PCM audio."
                        }
                        validFormat = true
                    }
                    "data" -> {
                        require(validFormat && size > 0 && size % BytesPerSample == 0L)
                        return@use FixtureAudio(start, size.toInt())
                    }
                }
                wav.seek(start + size + size % 2)
            }
            error("The WAV file has no audio data.")
        }

        private fun RandomAccessFile.readTag(): String {
            val bytes = ByteArray(4)
            readFully(bytes)
            return bytes.toString(Charsets.US_ASCII)
        }

        private fun RandomAccessFile.readLittleEndianShort(): Int =
            readUnsignedByte() or (readUnsignedByte() shl 8)
    }
}

internal fun transcribeFixture(modelPath: File, audio: File): List<TimedWord> {
    check(modelPath.isDirectory) { "Install the Phase 0 speech model before transcribing." }
    val wav = FixtureAudio.read(audio)
    val words = mutableListOf<TimedWord>()
    fun appendResult(encoded: String) {
        val tokens = JSONObject(encoded).optJSONArray("result") ?: return
        repeat(tokens.length()) { index ->
            val token = tokens.getJSONObject(index)
            words.add(TimedWord(token.getString("word"), token.getDouble("start"), token.getDouble("end")))
        }
    }
    Model(modelPath.absolutePath).use { model ->
        Recognizer(model, FixtureAudio.SampleRate.toFloat()).use { recognizer ->
            recognizer.setWords(true)
            RandomAccessFile(audio, "r").use { input ->
                input.seek(wav.dataStart)
                val buffer = ByteArray(8_000)
                var remaining = wav.dataSize
                while (remaining > 0) {
                    val size = minOf(remaining, buffer.size)
                    input.readFully(buffer, 0, size)
                    if (recognizer.acceptWaveForm(buffer, size)) appendResult(recognizer.result)
                    remaining -= size
                }
                appendResult(recognizer.finalResult)
            }
        }
    }
    return words
}

// The fixture's PCM byte offsets are stable across seeks and retries. Modify only
// the bytes Media3 reads, leaving the original downloaded audio on disk intact.
@UnstableApi
internal class MutedFixtureDataSource(
    wav: FixtureAudio,
    intervals: List<MuteInterval>,
    private val source: FileDataSource = FileDataSource(),
) : DataSource by source {
    private val byteRanges = intervals.map { interval ->
        fun offset(seconds: Double): Long {
            val sample = ceil(seconds * FixtureAudio.SampleRate).toLong()
            val clamped = sample.coerceIn(0, wav.dataSize.toLong() / FixtureAudio.BytesPerSample)
            return wav.dataStart + clamped * FixtureAudio.BytesPerSample
        }
        offset(interval.start) until offset(interval.end)
    }
    private var position = 0L

    override fun open(dataSpec: DataSpec): Long {
        position = dataSpec.position
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = source.read(buffer, offset, length)
        if (read <= 0) return read
        for (range in byteRanges) {
            val first = maxOf(range.first, position)
            val end = minOf(range.last + 1, position + read)
            if (end > first) {
                buffer.fill(0, offset + (first - position).toInt(), offset + (end - position).toInt())
            }
        }
        position += read
        return read
    }
}
