package com.barrandfarm.podwash

import android.app.ActivityManager
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.barrandfarm.podwash.analysis.model.SpeechModelDelivery
import com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class VoskProcessTest {
    @Test
    fun nativeAbortRequeuesCleaningWithoutKillingPodWash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue("Install the speech model before running this device test", SpeechModelDelivery.isInstalled(context))
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val appPid = Process.myPid()
        val processes = context.getSystemService(ActivityManager::class.java)
        val workManager = WorkManager.getInstance(context)
        val episode = "recognizer-test-${UUID.randomUUID()}"
        val workName = EpisodeAnalysisWorker.uniqueWorkName(episode)
        val audio = File.createTempFile("recognizer-test", ".wav", context.cacheDir)
        try {
            instrumentation.context.assets.open("speech-pangram.wav").use { input ->
                audio.outputStream().use(input::copyTo)
            }
            // Repeat the real speech to keep the worker alive long enough to inject the abort.
            val fixture = FixtureAudio.read(audio)
            val dataStart = fixture.dataStart.toInt()
            val samples = audio.readBytes().copyOfRange(dataStart, dataStart + fixture.dataSize)
            RandomAccessFile(audio, "rw").use { wav ->
                wav.seek(fixture.dataStart)
                repeat(40) { wav.write(samples) }
                wav.setLength(wav.filePointer)
                wav.seek(fixture.dataStart - 4)
                wav.writeInt(Integer.reverseBytes(samples.size * 40))
                wav.seek(4)
                wav.writeInt(Integer.reverseBytes((wav.length() - 8).toInt()))
            }
            EpisodeAnalysisWorker.enqueue(context, episode, audio, setOf("brown"))
                .result.get(10, TimeUnit.SECONDS)
            fun work() = workManager.getWorkInfosForUniqueWork(workName).get(5, TimeUnit.SECONDS).single()
            waitFor("Cleaning never started processing audio") {
                work().progress.getInt(EpisodeAnalysisWorker.KEY_PROGRESS_PERCENT, 0) > 0
            }
            val recognizerPid = processes.runningAppProcesses.single {
                it.processName == "${context.packageName}:vosk"
            }.pid
            assertNotEquals(appPid, recognizerPid)
            Process.sendSignal(recognizerPid, 6) // SIGABRT, as in the Vosk assertion crash.
            waitFor("Cleaning did not requeue after losing its recognizer") {
                work().let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
            }
            assertEquals(appPid, Process.myPid())
        } finally {
            runBlocking { EpisodeAnalysisWorker.cancel(context, episode) }
            audio.delete()
        }
    }

    private fun waitFor(message: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return
            SystemClock.sleep(100)
        }
        throw AssertionError(message)
    }
}
