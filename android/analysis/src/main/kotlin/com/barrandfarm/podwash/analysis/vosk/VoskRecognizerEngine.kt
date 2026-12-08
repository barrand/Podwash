package com.barrandfarm.podwash.analysis.vosk

import com.barrandfarm.podwash.analysis.RecognizedChunk
import com.barrandfarm.podwash.analysis.RecognizerSession
import com.barrandfarm.podwash.analysis.RecognizerUnavailableException
import com.barrandfarm.podwash.analysis.SpeechRecognizerEngine
import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Vosk (`com.alphacephei:vosk-android:0.3.75`) behind [SpeechRecognizerEngine]. The model is
 * loaded on the first [open] and shared by later sessions until [close].
 *
 * Vosk reports word times from the start of the audio fed to that recognizer, so each session adds
 * the offset it started at. `acceptWaveForm` returning true marks an endpoint: the recognizer has
 * finalized everything so far, which is the utterance boundary the job checkpoints at.
 */
class VoskRecognizerEngine(private val modelDirectory: File) : SpeechRecognizerEngine, AutoCloseable {
    private var model: Model? = null

    override val modelId: String = "vosk:${modelDirectory.name}"

    @Synchronized
    override fun open(sampleRate: Int, startSeconds: Double): RecognizerSession {
        val loaded = model ?: run {
            if (!modelDirectory.isDirectory) {
                throw RecognizerUnavailableException("Install $MODEL_DIRECTORY at $modelDirectory")
            }
            try {
                Model(modelDirectory.absolutePath)
            } catch (error: IOException) {
                throw RecognizerUnavailableException("Cannot load $modelDirectory", error)
            }
        }.also { model = it }
        val recognizer = Recognizer(loaded, sampleRate.toFloat())
        recognizer.setWords(true)
        return Session(recognizer, startSeconds)
    }

    @Synchronized
    override fun close() {
        model?.close()
        model = null
    }

    private class Session(private val recognizer: Recognizer, private val offset: Double) : RecognizerSession {
        override fun accept(pcm: ByteArray, length: Int): RecognizedChunk =
            if (recognizer.acceptWaveForm(pcm, length)) {
                RecognizedChunk(words(recognizer.result), utteranceEnded = true)
            } else {
                RecognizedChunk(emptyList(), utteranceEnded = false)
            }

        override fun finish(): List<TimedWord> = words(recognizer.finalResult)

        override fun close() = recognizer.close()

        private fun words(result: String): List<TimedWord> {
            val tokens = Json.parseToJsonElement(result).jsonObject["result"]?.jsonArray ?: return emptyList()
            return tokens.map {
                val token = it.jsonObject
                TimedWord(
                    token.getValue("word").jsonPrimitive.content,
                    token.getValue("start").jsonPrimitive.double + offset,
                    token.getValue("end").jsonPrimitive.double + offset
                )
            }
        }
    }

    companion object {
        /** The model directory name the Phase 1 benchmark used, under the app's files directory. */
        const val MODEL_DIRECTORY = "vosk-model-small-en-us-0.15"
    }
}
