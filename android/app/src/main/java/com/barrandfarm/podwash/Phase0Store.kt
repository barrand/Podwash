package com.barrandfarm.podwash

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import android.util.Xml
import com.barrandfarm.podwash.core.MuteInterval
import com.barrandfarm.podwash.core.TimedWord
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

private const val FeedUrl = "http://127.0.0.1:8765/feed.xml"
private const val EpisodeUrl = "http://127.0.0.1:8765/episode.wav"
internal const val MatchWord = "brown"

internal data class Phase0Episode(val id: String, val title: String)

internal class Phase0Store(context: Context) {
    private val state = context.getSharedPreferences("phase0", Context.MODE_PRIVATE)
    val audio = File(context.filesDir, "episode.wav")
    val model = File(context.filesDir, "vosk-model-small-en-us-0.15")
    val episode: Phase0Episode?
        get() = state.getString("episode_id", null)?.let { id ->
            Phase0Episode(id, state.getString("title", null) ?: id)
        }
    val positionMs: Long get() = state.getLong("position_ms", 0)
    val intervals: List<MuteInterval>?
        get() = state.getString("intervals", null)?.let { encoded ->
            val items = JSONArray(encoded)
            (0 until items.length()).map { index ->
                val item = items.getJSONObject(index)
                MuteInterval(item.getDouble("start"), item.getDouble("end"))
            }
        }

    fun subscribe(): Phase0Episode {
        val body = fetch(FeedUrl, 32 * 1024)
        val parser = Xml.newPullParser().apply { setInput(body.inputStream(), "UTF-8") }
        var insideItem = false
        var id: String? = null
        var title: String? = null
        var enclosure: String? = null
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                when {
                    parser.name == "item" -> insideItem = true
                    insideItem && parser.name == "guid" -> id = parser.nextText()
                    insideItem && parser.name == "title" -> title = parser.nextText()
                    insideItem && parser.name == "enclosure" -> {
                        enclosure = parser.getAttributeValue(null, "url")
                    }
                }
            }
            if (parser.eventType == XmlPullParser.END_TAG && parser.name == "item") break
            parser.next()
        }
        require(id == "podwash-phase0-pangram" && enclosure == EpisodeUrl && !title.isNullOrBlank()) {
            "The feed does not contain the Phase 0 episode."
        }
        save { putString("episode_id", id).putString("title", title) }
        return Phase0Episode(id, title)
    }

    fun download() {
        check(episode != null)
        val wave = fetch(EpisodeUrl, 512 * 1024)
        val file = AtomicFile(audio)
        val output = file.startWrite()
        try {
            output.write(wave)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    fun savePosition(milliseconds: Long) = save { putLong("position_ms", milliseconds.coerceAtLeast(0)) }

    fun saveAnalysis(words: List<TimedWord>, intervals: List<MuteInterval>) = save {
        val timeline = JSONArray(intervals.map { mapOf("start" to it.start, "end" to it.end) })
        val transcript = JSONArray(words.map { mapOf("word" to it.word, "start" to it.start, "end" to it.end) })
        putString("intervals", timeline.toString()).putString("transcript", transcript.toString())
    }

    private fun save(change: SharedPreferences.Editor.() -> Unit) {
        check(state.edit().apply(change).commit()) { "Could not save the episode on this device." }
    }

    private fun fetch(url: String, maxBytes: Int): ByteArray {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            check(connection.responseCode == 200) { "Start the Phase 0 feed and connect the adb tunnel." }
            return connection.inputStream.use { stream ->
                val result = ByteArrayOutputStream()
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    require(result.size() + count <= maxBytes) { "The test fixture is larger than expected." }
                    result.write(buffer, 0, count)
                }
                result.toByteArray()
            }
        } catch (error: IOException) {
            throw IOException("Test feed unavailable. Reconnect USB and restore the adb reverse tunnel, then retry.", error)
        } finally {
            connection.disconnect()
        }
    }
}
