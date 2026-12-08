package com.barrandfarm.podwash

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.barrandfarm.podwash.core.MuteIntervals
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@UnstableApi
class Phase0Activity : ComponentActivity() {
    private val scope = MainScope()
    private lateinit var store: Phase0Store
    private var episode by mutableStateOf<Phase0Episode?>(null)
    private var downloaded by mutableStateOf(false)
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var durationMs by mutableStateOf(0L)
    private var isPlaying by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var busy by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Phase0Store(this)
        episode = store.episode
        downloaded = store.audio.isFile
        if (downloaded && store.intervals != null) loadPlayer()
        setContent { MaterialTheme { Surface { Screen() } } }
    }

    @Composable
    private fun Screen() {
        Column(
            modifier = Modifier.fillMaxWidth().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("PodWash", style = MaterialTheme.typography.headlineLarge)
            val currentEpisode = episode
            val currentPlayer = player
            when {
                currentEpisode == null -> Button(enabled = !busy, onClick = {
                    runStep("Subscribing…") {
                        episode = withContext(Dispatchers.IO) { store.subscribe() }
                    }
                }) { Text("Subscribe to test feed") }

                else -> {
                    Text(currentEpisode.title, style = MaterialTheme.typography.titleLarge)
                    if (!downloaded) {
                        Button(enabled = !busy, onClick = {
                            runStep("Downloading…") {
                                withContext(Dispatchers.IO) { store.download() }
                                downloaded = true
                                message = "Downloaded. You can now turn on airplane mode."
                            }
                        }) { Text("Download episode") }
                    } else if (currentPlayer == null) {
                        Button(enabled = !busy, onClick = ::transcribe) { Text("Transcribe offline") }
                    } else {
                        PlayerControls(currentPlayer)
                    }
                }
            }
            if (message.isNotEmpty()) Text(message)
        }
    }

    @Composable
    private fun PlayerControls(current: ExoPlayer) {
        var position by remember(current) { mutableStateOf(store.positionMs.toFloat()) }
        var scrubTarget by remember(current) { mutableStateOf<Float?>(null) }
        LaunchedEffect(current) {
            while (true) {
                position = current.currentPosition.toFloat()
                delay(100)
            }
        }
        Text("Cleaned playback", style = MaterialTheme.typography.titleMedium)
        val shownPosition = (scrubTarget ?: position).coerceIn(0f, durationMs.toFloat())
        Text(String.format(Locale.ROOT, "%.2f / %.2f s", shownPosition / 1_000, durationMs / 1_000.0))
        Slider(
            value = shownPosition,
            onValueChange = { scrubTarget = it },
            onValueChangeFinished = {
                scrubTarget?.let {
                    current.seekTo(it.toLong())
                    position = it
                    storePosition(it.toLong())
                }
                scrubTarget = null
            },
            valueRange = 0f..durationMs.toFloat(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                if (current.playWhenReady && current.playbackState != Player.STATE_ENDED) {
                    current.pause()
                    storePosition(current.currentPosition)
                } else {
                    if (current.playbackState == Player.STATE_ENDED) current.seekTo(0)
                    current.play()
                }
            }) { Text(if (isPlaying) "Pause" else "Play") }
            Button(onClick = {
                current.seekTo(0)
                position = 0f
                storePosition(0)
            }) { Text("Rewind") }
        }
    }

    private fun transcribe() = runStep("Transcribing on this device…") {
        withContext(Dispatchers.IO) {
            val words = transcribeFixture(store.model, store.audio)
            val intervals = MuteIntervals.build(words, setOf(MatchWord))
            check(intervals.isNotEmpty()) { "The recognizer missed the test word “$MatchWord”." }
            store.saveAnalysis(words, intervals)
        }
        loadPlayer()
    }

    private fun loadPlayer() {
        try {
            val wav = FixtureAudio.read(store.audio)
            val intervals = requireNotNull(store.intervals)
            durationMs = wav.durationMs
            val source = ProgressiveMediaSource.Factory(DataSource.Factory {
                MutedFixtureDataSource(wav, intervals)
            }).createMediaSource(MediaItem.fromUri(Uri.fromFile(store.audio)))
            player?.release()
            player = ExoPlayer.Builder(this).setAudioAttributes(AudioAttributes.DEFAULT, true).build().apply {
                addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        this@Phase0Activity.isPlaying =
                            player.playWhenReady && player.playbackState != Player.STATE_ENDED
                        if (player.playbackState == Player.STATE_ENDED) storePosition(0)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        message = error.message ?: "The episode could not be played."
                    }
                })
                setMediaSource(source, store.positionMs.coerceIn(0, durationMs))
                prepare()
            }
        } catch (error: Exception) {
            message = error.message ?: "The saved episode could not be opened."
        }
    }

    private fun runStep(working: String, change: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = working
        scope.launch {
            try {
                change()
                if (message == working) message = ""
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = error.message ?: "The operation could not be completed."
            } finally {
                busy = false
            }
        }
    }

    private fun storePosition(positionMs: Long) {
        try {
            store.savePosition(positionMs)
        } catch (error: IllegalStateException) {
            message = error.message ?: "Playback position could not be saved."
        }
    }

    override fun onStop() {
        player?.let {
            it.pause()
            if (it.playbackState != Player.STATE_ENDED) storePosition(it.currentPosition)
        }
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        player?.release()
        super.onDestroy()
    }
}
