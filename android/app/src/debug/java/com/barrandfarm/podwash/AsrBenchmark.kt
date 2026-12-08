package com.barrandfarm.podwash

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.view.Display
import com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker
import com.barrandfarm.podwash.core.MuteIntervals
import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

private const val VoskVersion = "0.3.75"
private const val ModelDir = "vosk-model-small-en-us-0.15"
private const val ExtraRunId = "run_id"
private const val ExtraPrepare = "prepare_sources"
private const val ExtraMaxSeconds = "max_seconds"
private const val ExtraWorkerEpisode = "worker_episode"
private const val ExtraWorkerAudio = "worker_audio"
private const val ExtraWorkerCancel = "worker_cancel"
private const val EXTRA_DECODE_BENCH = "decode_bench"
private const val EXTRA_DECODE_FRAMES = "decode_frames"
private const val SAMPLE_INTERVAL_MS = 1_000L

/**
 * Starts the long-episode ASR benchmark from adb while the app is in the
 * foreground, then gets out of the way so the host can turn the screen off.
 *
 *   adb shell am start -n com.barrandfarm.podwash/.AsrBenchmarkActivity --es run_id cold-1
 *   adb shell am start -n com.barrandfarm.podwash/.AsrBenchmarkActivity \
 *       --es prepare_sources a.mp3,b.mp3 --ei max_seconds 3600
 *   adb shell am start -n com.barrandfarm.podwash/.AsrBenchmarkActivity \
 *       --es worker_episode ep-1 --es worker_audio a.mp3 [--ez worker_cancel true]
 *   adb shell am start -n com.barrandfarm.podwash/.AsrBenchmarkActivity  *       --es decode_bench a.mp3 --ei decode_frames 8
 */
class AsrBenchmarkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Production path: enqueue the analysis worker on a file under files/bench/source.
        intent.getStringExtra(ExtraWorkerEpisode)?.let { episodeId ->
            val audio =
                File(filesDir, "bench/source/${File(requireNotNull(intent.getStringExtra(ExtraWorkerAudio))).name}")
            val words = File(filesDir, "bench/words.txt").takeIf(File::isFile)?.readLines()
                ?.map(String::trim)?.filter(String::isNotEmpty)?.toSet() ?: emptySet()
            if (intent.getBooleanExtra(ExtraWorkerCancel, false)) {
                kotlinx.coroutines.runBlocking { EpisodeAnalysisWorker.cancel(this@AsrBenchmarkActivity, episodeId) }
            } else {
                EpisodeAnalysisWorker.enqueue(this, episodeId, audio, words)
            }
            finish()
            return
        }
        val service = Intent(this, AsrBenchmarkService::class.java)
        intent.extras?.let(service::putExtras)
        startForegroundService(service)
        finish()
    }
}

/**
 * Runs one benchmark in its own process so peak resident memory covers only
 * the recognizer. The measured window starts when the local WAV is opened and
 * ends once the transcript and mute intervals are durably written.
 */
class AsrBenchmarkService : Service() {
    private val running = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val decodeBench = intent?.getStringExtra(EXTRA_DECODE_BENCH)
        if (decodeBench != null && running.compareAndSet(false, true)) {
            val frames = intent.getIntExtra(EXTRA_DECODE_FRAMES, 1)
            thread(name = "decode-bench") {
                val lock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PodWash:decode-bench")
                lock.acquire(60 * 60 * 1_000L)
                val bench = File(filesDir, "bench")
                val report = File(bench, "decode-$frames.json")
                report.delete()
                val result = try {
                    val crc = java.util.zip.CRC32()
                    var bytes = ByteArray(0)
                    val decoded = com.barrandfarm.podwash.analysis.decode.PodcastPcmDecoder(mp3FramesPerInput = frames)
                        .decode(File(bench, "source/${File(decodeBench).name}"), { pcm, count ->
                            if (bytes.size < count * 2) bytes = ByteArray(count * 2)
                            for (i in 0 until count) {
                                bytes[2 * i] = pcm[i].toInt().toByte()
                                bytes[2 * i + 1] = (pcm[i].toInt() shr 8).toByte()
                            }
                            crc.update(bytes, 0, count * 2)
                        })
                    JSONObject().put("status", "complete").put("frames_per_input", frames)
                        .put("total_ms", decoded.totalNanos / 1e6).put("resample_ms", decoded.resampleNanos / 1e6)
                        .put("input_frames", decoded.inputFrames).put("output_samples", decoded.outputSamples)
                        .put("trimmed_priming_frames", decoded.trimmedPrimingFrames)
                        .put("pcm_crc32", crc.value)
                } catch (error: Throwable) {
                    JSONObject().put("status", "failed").put("error", error.toString())
                } finally {
                    lock.release()
                }
                report.writeText(result.toString(2))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val sources = intent?.getStringExtra(ExtraPrepare)
        if (sources != null && running.compareAndSet(false, true)) {
            val maxSeconds = intent.getIntExtra(ExtraMaxSeconds, 3_600)
            thread(name = "asr-fixture-prepare") {
                val bench = File(filesDir, "bench")
                val report = File(bench, "prepare.json")
                report.delete()
                val result = try {
                    val files = sources.split(',').map { File(bench, "source/${File(it).name}") }
                    JSONObject(FixturePreparation.prepare(files, File(bench, "fixture.wav"), maxSeconds))
                        .put("status", "complete").put("sources", JSONArray(files.map(File::getName)))
                } catch (error: Throwable) {
                    JSONObject().put("status", "failed").put("error", error.toString())
                }
                report.writeText(result.toString(2))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val runId = intent?.getStringExtra(ExtraRunId)
        if (runId == null || !runId.matches(Regex("[A-Za-z0-9_-]{1,40}")) || !running.compareAndSet(false, true)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        thread(name = "asr-benchmark") {
            val power = getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PodWash:asr-benchmark")
            lock.acquire(60 * 60 * 1_000L)
            try {
                AsrBenchmarkRun(this, runId).run()
            } finally {
                lock.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("asr-benchmark", "ASR benchmark", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, "asr-benchmark")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Transcribing benchmark episode")
            .setOngoing(true)
            .build()
    }
}

private class AsrBenchmarkRun(private val context: Context, private val runId: String) {
    private val bench = File(context.filesDir, "bench")
    private val runDir = File(bench, "runs/$runId")
    private val power = context.getSystemService(PowerManager::class.java)
    private val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    fun run() {
        runDir.deleteRecursively()
        check(runDir.mkdirs()) { "Could not create $runDir" }
        val result = JSONObject().put("run_id", runId).put("vosk_version", VoskVersion)
            .put("process_start_uptime_ms", Process.getStartUptimeMillis())
            .put("service_start_uptime_ms", SystemClock.uptimeMillis())
            .put(
                "device",
                JSONObject()
                    .put("model", Build.MODEL).put("display_id", Build.DISPLAY)
                    .put("sdk", Build.VERSION.SDK_INT).put("soc", Build.SOC_MODEL)
            )
        val sampler = Sampler().also { it.start() }
        result.put("start", snapshot())
        try {
            val stages = JSONObject()
            val started = SystemClock.elapsedRealtimeNanos()
            val cpuStarted = Process.getElapsedCpuTime()
            fun mark(name: String, since: Long): Long {
                val now = SystemClock.elapsedRealtimeNanos()
                stages.put(name, (now - since) / 1_000_000.0)
                return now
            }

            // 1. Open the local audio.
            val audio = File(bench, "fixture.wav")
            val wav = FixtureAudio.read(audio)
            var at = mark("open_audio_ms", started)

            // 2. Load the model.
            val modelPath = File(context.filesDir, ModelDir)
            check(modelPath.isDirectory) { "Install $ModelDir before running the benchmark." }
            val words = mutableListOf<TimedWord>()
            Model(modelPath.absolutePath).use { model ->
                at = mark("model_load_ms", at)
                // 3. Decode every sample, matching the Phase 0 0.25 s chunks.
                Recognizer(model, FixtureAudio.SampleRate.toFloat()).use { recognizer ->
                    recognizer.setWords(true)
                    RandomAccessFile(audio, "r").use { input ->
                        input.seek(wav.dataStart)
                        val buffer = ByteArray(8_000)
                        var remaining = wav.dataSize
                        while (remaining > 0) {
                            val size = minOf(remaining, buffer.size)
                            input.readFully(buffer, 0, size)
                            if (recognizer.acceptWaveForm(buffer, size)) appendResult(recognizer.result, words)
                            remaining -= size
                            sampler.decodedBytes = wav.dataSize - remaining
                        }
                        appendResult(recognizer.finalResult, words)
                    }
                    at = mark("decode_ms", at)
                }
            }

            // 4. Build and persist the transcript and mute intervals.
            val targets = File(bench, "words.txt").readLines().map(String::trim).filter(String::isNotEmpty).toSet()
            val intervals = MuteIntervals.build(words, targets)
            at = mark("intervals_ms", at)
            writeAtomically(
                File(runDir, "transcript.json"),
                JSONArray(
                    words.map {
                        JSONObject().put("word", it.word).put("start", it.start).put("end", it.end)
                    }
                ).toString()
            )
            writeAtomically(
                File(runDir, "intervals.json"),
                JSONArray(
                    intervals.map {
                        JSONObject().put("start", it.start).put("end", it.end)
                    }
                ).toString()
            )
            mark("persist_ms", at)
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0

            result.put("status", "complete")
                .put("elapsed_ms", elapsedMs)
                .put("cpu_ms", Process.getElapsedCpuTime() - cpuStarted)
                .put("stages", stages)
                .put("audio_duration_ms", wav.durationMs)
                .put("real_time_factor", elapsedMs / wav.durationMs)
                .put("word_count", words.size)
                .put("target_word_count", targets.size)
                .put("interval_count", intervals.size)
                .put("transcript_bytes", File(runDir, "transcript.json").length())
                .put("intervals_bytes", File(runDir, "intervals.json").length())
                .put("model_bytes", modelPath.walkTopDown().filter(File::isFile).sumOf(File::length))
        } catch (error: Throwable) {
            result.put("status", "failed").put("error", error.toString())
        } finally {
            sampler.stop()
            result.put("end", snapshot()).put("samples", sampler.summary())
                .put("vm_hwm_kb", procStatusKb("VmHWM"))
            writeAtomically(File(runDir, "result.json"), result.toString(2))
        }
    }

    private fun appendResult(encoded: String, words: MutableList<TimedWord>) {
        val tokens = JSONObject(encoded).optJSONArray("result") ?: return
        repeat(tokens.length()) { index ->
            val token = tokens.getJSONObject(index)
            words.add(TimedWord(token.getString("word"), token.getDouble("start"), token.getDouble("end")))
        }
    }

    private fun writeAtomically(file: File, text: String) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray())
            atomic.finishWrite(output) // fsyncs before the rename.
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    private fun snapshot() = JSONObject()
        .put("uptime_ms", SystemClock.uptimeMillis())
        .put("thermal_status", power.currentThermalStatus)
        .put("thermal_headroom", power.getThermalHeadroom(0).toDouble())
        .put("battery_temp_c", batteryTempC())
        .put("plugged", battery()?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1)
        .put("interactive", power.isInteractive)
        .put("display_state", display.state)
        .put("device_idle", power.isDeviceIdleMode)

    private fun battery() = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun batteryTempC(): Double = (battery()?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

    private inner class Sampler {
        @Volatile var decodedBytes = 0

        @Volatile private var stopped = false
        private lateinit var worker: Thread
        private var count = 0
        private var interactiveCount = 0
        private var displayOnCount = 0
        private var maxRssKb = 0L
        private var maxPssKb = 0L
        private var maxThermal = 0
        private var minHeadroom = Double.NaN
        private var maxBatteryC = 0.0
        private val timeline = JSONArray()

        fun start() {
            worker = thread(name = "asr-benchmark-sampler", isDaemon = true) {
                var tick = 0
                while (!stopped) {
                    sample(tick++)
                    SystemClock.sleep(SAMPLE_INTERVAL_MS)
                }
            }
        }

        fun stop() {
            stopped = true
            worker.join(5_000)
        }

        @Synchronized private fun sample(tick: Int) {
            count++
            if (power.isInteractive) interactiveCount++
            if (display.state == Display.STATE_ON) displayOnCount++
            val rss = procStatusKb("VmRSS")
            maxRssKb = maxOf(maxRssKb, rss)
            maxThermal = maxOf(maxThermal, power.currentThermalStatus)
            val headroom = power.getThermalHeadroom(0).toDouble()
            if (!headroom.isNaN()) minHeadroom = if (minHeadroom.isNaN()) headroom else minOf(minHeadroom, headroom)
            // PSS and battery reads are slower; take them every 10 s.
            if (tick % 10 == 0) {
                val pss = Debug.getPss()
                val battery = batteryTempC()
                maxPssKb = maxOf(maxPssKb, pss)
                maxBatteryC = maxOf(maxBatteryC, battery)
                timeline.put(
                    JSONObject().put("t_s", tick).put("rss_kb", rss).put("pss_kb", pss)
                        .put("decoded_bytes", decodedBytes).put("thermal_status", power.currentThermalStatus)
                        .put("headroom", if (headroom.isNaN()) JSONObject.NULL else headroom)
                        .put("battery_temp_c", battery).put("interactive", power.isInteractive)
                )
            }
        }

        @Synchronized fun summary() = JSONObject()
            .put("count", count)
            .put("interactive_count", interactiveCount)
            .put("display_on_count", displayOnCount)
            .put("max_rss_kb", maxRssKb)
            .put("max_pss_kb", maxPssKb)
            .put("max_thermal_status", maxThermal)
            .put("min_thermal_headroom", if (minHeadroom.isNaN()) JSONObject.NULL else minHeadroom)
            .put("max_battery_temp_c", maxBatteryC)
            .put("timeline", timeline)
    }
}

private fun procStatusKb(field: String): Long = File("/proc/self/status").useLines { lines ->
    lines.firstOrNull { it.startsWith("$field:") }
        ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull() ?: -1
}
