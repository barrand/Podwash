package com.barrandfarm.podwash.data.download

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.Fixtures
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EpisodeDownloaderTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val audio = Fixtures.bytes("downloads/stub_episode_audio.bin")
    private val audioSha = MessageDigest.getInstance("SHA-256").digest(audio).joinToString("") { "%02x".format(it) }
    private var free = Long.MAX_VALUE
    private val dir by lazy { File(temp.root, "downloads") }
    private val downloader by lazy {
        EpisodeDownloader(OkHttpClient(), dir, freeBytes = { free }, reserveBytes = 0, progressEveryBytes = 100)
    }

    @After
    fun tearDown() = server.shutdown()

    private fun request(id: String = "ep-1", sha: String? = null) =
        DownloadRequest(id, server.url("/audio/episode.mp3?token=1").toString(), sha)

    private fun audioResponse(bytes: ByteArray = audio) = MockResponse().setHeader(
        "Content-Type",
        "audio/mpeg"
    ).setHeader("ETag", "\"v1\"").setBody(Buffer().write(bytes))

    @Test
    fun `downloads the stub fixture with measured progress and a checksum`() = runBlocking {
        server.enqueue(audioResponse().throttleBody(128, 5, TimeUnit.MILLISECONDS))
        val progress = mutableListOf<Pair<Long, Long?>>()
        val result = downloader.download(request(sha = audioSha)) { b, t -> progress += b to t }

        result as DownloadResult.Completed
        assertEquals(File(dir, "ep-1.mp3"), result.file)
        assertArrayEquals(audio, result.file.readBytes())
        assertEquals(1024L, result.bytes)
        assertEquals(audioSha, result.sha256)
        assertEquals(0L to 1024L, progress.first())
        assertEquals(1024L to 1024L, progress.last())
        assertTrue(progress.size > 3)
        assertEquals(progress.map { it.first }.sorted(), progress.map { it.first })
        assertEquals(listOf("ep-1.mp3"), dir.list()!!.toList())
        assertNull(server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `resumes a partial file with Range and If-Range`() = runBlocking {
        val req = request()
        server.enqueue(
            audioResponse(
                audio.copyOfRange(0, 400)
            ).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END).setHeader("Content-Length", "1024")
        )
        val first = downloader.download(req)
        assertTrue(first.toString(), first is DownloadResult.Retryable)
        val part = downloader.partialFile(req)
        assertEquals(400L, part.length())

        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Type", "audio/mpeg")
                .setHeader(
                    "Content-Range",
                    "bytes 400-1023/1024"
                ).setBody(Buffer().write(audio.copyOfRange(400, 1024)))
        )
        val second = downloader.download(req) as DownloadResult.Completed
        assertArrayEquals(audio, second.file.readBytes())
        server.takeRequest()
        val resume = server.takeRequest()
        assertEquals("bytes=400-", resume.getHeader("Range"))
        assertEquals("\"v1\"", resume.getHeader("If-Range"))
        assertFalse(part.exists())
    }

    @Test
    fun `a server that ignores Range restarts from zero`() = runBlocking {
        val req = request()
        dir.mkdirs()
        downloader.partialFile(req).writeBytes(ByteArray(300) { 7 })
        File(dir, "ep-1.mp3.part.meta").writeText("${req.url}\n\"v0\"")
        server.enqueue(audioResponse())
        val result = downloader.download(req) as DownloadResult.Completed
        assertArrayEquals(audio, result.file.readBytes())
        assertEquals("bytes=300-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `a partial without a validator is discarded`() = runBlocking {
        val req = request()
        dir.mkdirs()
        downloader.partialFile(req).writeBytes(ByteArray(300))
        server.enqueue(audioResponse())
        downloader.download(req) as DownloadResult.Completed
        assertNull(server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `checksum mismatch fails and leaves no file`() = runBlocking {
        server.enqueue(audioResponse())
        val result = downloader.download(request(sha = "00".repeat(32)))
        assertEquals(DownloadResult.Failed(DownloadFailure.CHECKSUM_MISMATCH), result)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test
    fun `http statuses map to retryable or permanent`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<html>login</html>")
        )
        assertEquals(DownloadResult.Retryable("http_503"), downloader.download(request()))
        assertEquals(DownloadResult.Failed("http_404"), downloader.download(request()))
        assertEquals(DownloadResult.Failed(DownloadFailure.NOT_AUDIO), downloader.download(request()))
    }

    @Test
    fun `not enough free space fails before writing`() = runBlocking {
        free = 1000
        server.enqueue(audioResponse())
        assertEquals(DownloadResult.Failed(DownloadFailure.INSUFFICIENT_STORAGE), downloader.download(request()))
        assertFalse(downloader.partialFile(request()).exists())
    }

    @Test
    fun `connection failure is retryable`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(downloader.download(request()) is DownloadResult.Retryable)
    }

    @Test
    fun `cancellation keeps the partial file for a later resume`() = runBlocking {
        server.enqueue(audioResponse().throttleBody(200, 200, TimeUnit.MILLISECONDS))
        val started = CompletableDeferred<Unit>()
        val job = async {
            downloader.download(request()) { bytes, _ -> if (bytes > 0) started.complete(Unit) }
        }
        started.await()
        job.cancelAndJoin()
        val part = downloader.partialFile(request())
        assertTrue(part.length() in 1 until 1024)
        assertFalse(downloader.finalFile(request()).exists())
    }

    @Test
    fun `deleteFiles removes final, partial and sidecar files for that episode only`() {
        dir.mkdirs()
        listOf("ep-1.mp3", "ep-1.m4a.part", "ep-1.m4a.part.meta", "ep-10.mp3").forEach { File(dir, it).writeText("x") }
        downloader.deleteFiles("ep-1")
        assertEquals(listOf("ep-10.mp3"), dir.list()!!.toList())
    }

    @Test
    fun `paths hash the whole key and pick a known extension`() {
        val stem = DownloadPaths.fileNameStem(
            EpisodeKey("https://x/feed", "https://www.thisamericanlife.org/1/episode")
        )
        assertTrue(stem.matches(Regex("ep-[0-9a-f]{32}")))
        assertEquals(
            stem,
            DownloadPaths.fileNameStem(EpisodeKey("https://x/feed", "https://www.thisamericanlife.org/1/episode"))
        )
        assertNotEquals(
            DownloadPaths.fileNameStem(EpisodeKey("https://x/feed", "same")),
            DownloadPaths.fileNameStem(EpisodeKey("https://y/feed", "same"))
        )
        assertEquals("mp3", DownloadPaths.extensionFor("https://cdn/x/ep.MP3?id=1"))
        assertEquals("m4a", DownloadPaths.extensionFor("https://cdn/x/stream"))
        assertEquals("m4a", DownloadPaths.extensionFor("https://cdn/x/ep.php"))
    }
}
