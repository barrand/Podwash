package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.core.TimedWord
import java.io.File

/** One 0.25 s chunk of 16 kHz mono 16-bit PCM, the size [AnalysisJob] feeds by default. */
const val TestChunkBytes = 8_000

/**
 * Builds PCM from a pattern such as `"a a _ b _"`: each token is one chunk. A letter fills the
 * chunk with that letter's code, `_` with silence. [FakeRecognizerEngine] reads it back as words.
 */
class FakePcmSource(pattern: String, override val fingerprint: String = "fake-v1") : PcmSource {
    private val bytes: ByteArray = pattern.trim().split(Regex("\\s+")).map { token ->
        ByteArray(TestChunkBytes) { if (token == "_") 0 else token[0].code.toByte() }
    }.fold(ByteArray(0)) { acc, chunk -> acc + chunk }

    override val sampleRate = 16_000
    override val totalBytes: Long get() = bytes.size.toLong()

    override fun openAt(byteOffset: Long): PcmReader = object : PcmReader {
        private var position = byteOffset.toInt()
        override fun read(buffer: ByteArray): Int {
            if (position >= bytes.size) return -1
            val count = minOf(buffer.size, bytes.size - position)
            bytes.copyInto(buffer, 0, position, position + count)
            position += count
            return count
        }
        override fun close() = Unit
    }
}

/** Thrown from a fake to stand in for the process being killed: an Error the job must not catch. */
class SimulatedProcessDeath : Error("process killed")

/**
 * Deterministic stand-in for Vosk. Each chunk whose first byte is non-zero belongs to the word named
 * after that byte; a silent chunk ends the current word and reports an utterance boundary, like
 * Vosk's endpointer. Relies on the job feeding chunk-aligned buffers.
 */
class FakeRecognizerEngine(
    private val failOnChunk: Int? = null,
    private val dieOnChunk: Int? = null,
    private val modelMissing: Boolean = false,
    private val onChunk: (Int) -> Unit = {},
    override val modelId: String = "fake-model-1"
) : SpeechRecognizerEngine {
    val openedAtSeconds = mutableListOf<Double>()
    var chunksFed = 0
        private set

    override fun open(sampleRate: Int, startSeconds: Double): RecognizerSession {
        if (modelMissing) throw RecognizerUnavailableException("model not installed")
        require(sampleRate == 16_000)
        openedAtSeconds += startSeconds
        return Session(startSeconds)
    }

    private inner class Session(private val startSeconds: Double) : RecognizerSession {
        private var seconds = startSeconds
        private var current: Char? = null
        private var currentStart = 0.0

        override fun accept(pcm: ByteArray, length: Int): RecognizedChunk {
            chunksFed++
            onChunk(chunksFed)
            if (chunksFed == dieOnChunk) throw SimulatedProcessDeath()
            if (chunksFed == failOnChunk) throw IllegalStateException("recognizer crashed")
            val chunkStart = seconds
            seconds += length / 32_000.0
            val symbol = pcm[0].toInt().takeIf { it != 0 }?.toChar()
            return when {
                symbol == null && current != null -> RecognizedChunk(listOf(flush(chunkStart)), utteranceEnded = true)
                symbol == null -> RecognizedChunk(emptyList(), utteranceEnded = true)
                symbol == current -> RecognizedChunk(emptyList(), utteranceEnded = false)
                else -> {
                    val finished = current?.let { listOf(flush(chunkStart)) } ?: emptyList()
                    current = symbol
                    currentStart = chunkStart
                    RecognizedChunk(finished, utteranceEnded = false)
                }
            }
        }

        override fun finish(): List<TimedWord> = if (current != null) listOf(flush(seconds)) else emptyList()

        private fun flush(end: Double): TimedWord {
            val word = TimedWord("w${current!!}", currentStart, end)
            current = null
            return word
        }

        override fun close() = Unit
    }
}

/** Free space that changes per call: the first answer covers the start check, the second the commit. */
class ScriptedStorage(vararg answers: Long) : StorageProbe {
    private val queue = ArrayDeque(answers.toList())
    private var last = answers.last()
    var calls = 0
        private set

    override fun availableBytes(directory: File): Long {
        calls++
        return queue.removeFirstOrNull()?.also { last = it } ?: last
    }
}

val PlentyOfSpace = StorageProbe { 10L shl 30 }
