package com.barrandfarm.podwash.analysis.vosk

import android.app.Service
import android.content.Intent
import android.os.Bundle
import com.barrandfarm.podwash.analysis.RecognizedChunk
import com.barrandfarm.podwash.analysis.RecognizerSession
import com.barrandfarm.podwash.analysis.RecognizerUnavailableException
import java.io.File

/** Hosts the native decoder, whose fatal assertions terminate its process. */
class VoskRecognitionService : Service() {
    private val engine by lazy { VoskRecognizerEngine(File(filesDir, VoskRecognizerEngine.MODEL_DIRECTORY)) }
    private val sessions = mutableMapOf<Int, RecognizerSession>()
    private var nextId = 0

    private val binder = object : IVoskRecognition.Stub() {
        override fun open(sampleRate: Int, startSeconds: Double): Int = synchronized(sessions) {
            val session = try {
                engine.open(sampleRate, startSeconds)
            } catch (error: RecognizerUnavailableException) {
                return@synchronized MODEL_UNAVAILABLE
            }
            (++nextId).also { sessions[it] = session }
        }

        override fun accept(sessionId: Int, pcm: ByteArray, length: Int): Bundle = synchronized(sessions) {
            sessions.getValue(sessionId).accept(pcm, length).toBundle()
        }

        override fun finish(sessionId: Int): Bundle = synchronized(sessions) {
            RecognizedChunk(sessions.getValue(sessionId).finish(), true).toBundle()
        }

        override fun close(sessionId: Int) {
            synchronized(sessions) { sessions.remove(sessionId)?.close() }
        }
    }

    override fun onBind(intent: Intent) = binder

    override fun onDestroy() {
        synchronized(sessions) {
            sessions.values.forEach { it.close() }
            sessions.clear()
            engine.close()
        }
        super.onDestroy()
    }

    private fun RecognizedChunk.toBundle() = Bundle().apply {
        putStringArrayList(WORDS, ArrayList(words.map { it.word }))
        putDoubleArray(STARTS, DoubleArray(words.size) { words[it].start })
        putDoubleArray(ENDS, DoubleArray(words.size) { words[it].end })
        putBoolean(UTTERANCE_ENDED, utteranceEnded)
    }

    internal companion object {
        const val MODEL_UNAVAILABLE = 0
        const val WORDS = "words"
        const val STARTS = "starts"
        const val ENDS = "ends"
        const val UTTERANCE_ENDED = "utteranceEnded"
    }
}
