package com.barrandfarm.podwash.analysis.vosk

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import com.barrandfarm.podwash.analysis.RecognizedChunk
import com.barrandfarm.podwash.analysis.RecognizerSession
import com.barrandfarm.podwash.analysis.RecognizerUnavailableException
import com.barrandfarm.podwash.analysis.SpeechRecognizerEngine
import com.barrandfarm.podwash.core.TimedWord
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal class RecognizerProcessException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The worker owns the binding; only recognizer input and results cross the process boundary. */
internal class RemoteVoskRecognizerEngine(private val context: Context) : SpeechRecognizerEngine, AutoCloseable {
    override val modelId = "vosk:${VoskRecognizerEngine.MODEL_DIRECTORY}"
    private val connected = CompletableDeferred<IVoskRecognition>()
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            connected.complete(IVoskRecognition.Stub.asInterface(service))
        }

        override fun onServiceDisconnected(name: ComponentName) = connectionLost()
        override fun onBindingDied(name: ComponentName) = connectionLost()
        override fun onNullBinding(name: ComponentName) = connectionLost()

        private fun connectionLost() {
            connected.completeExceptionally(RecognizerProcessException("Speech recognizer disconnected"))
        }
    }

    private lateinit var remote: IVoskRecognition

    suspend fun connect() {
        val accepted = context.bindService(
            Intent(context, VoskRecognitionService::class.java),
            connection,
            Context.BIND_AUTO_CREATE
        )
        bound = true
        if (!accepted) throw RecognizerProcessException("Cannot bind to the speech recognizer")
        remote = withTimeoutOrNull(10_000) { connected.await() }
            ?: throw RecognizerProcessException("Speech recognizer did not start")
    }

    override fun open(sampleRate: Int, startSeconds: Double): RecognizerSession {
        val id = call { remote.open(sampleRate, startSeconds) }
        if (id == VoskRecognitionService.MODEL_UNAVAILABLE) {
            throw RecognizerUnavailableException("Cannot load the speech model")
        }
        return object : RecognizerSession {
            override fun accept(pcm: ByteArray, length: Int) = call { remote.accept(id, pcm, length).toChunk() }
            override fun finish() = call { remote.finish(id).toChunk().words }

            override fun close() {
                try {
                    remote.close(id)
                } catch (_: RemoteException) {
                    // A dead service already released its native sessions.
                }
            }
        }
    }

    override fun close() {
        if (bound) context.unbindService(connection)
    }

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (error: RemoteException) {
        throw RecognizerProcessException("Speech recognizer stopped unexpectedly", error)
    }

    private fun Bundle.toChunk(): RecognizedChunk {
        val words = checkNotNull(getStringArrayList(VoskRecognitionService.WORDS))
        val starts = checkNotNull(getDoubleArray(VoskRecognitionService.STARTS))
        val ends = checkNotNull(getDoubleArray(VoskRecognitionService.ENDS))
        return RecognizedChunk(
            words.mapIndexed { index, word -> TimedWord(word, starts[index], ends[index]) },
            getBoolean(VoskRecognitionService.UTTERANCE_ENDED)
        )
    }
}
