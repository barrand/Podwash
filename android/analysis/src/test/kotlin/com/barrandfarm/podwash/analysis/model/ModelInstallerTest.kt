package com.barrandfarm.podwash.analysis.model

import com.barrandfarm.podwash.analysis.StorageProbe
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelInstallerTest {
    @get:Rule val temp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var modelsRoot: File
    private lateinit var downloads: File

    private val files = mapOf(
        "am/final.mdl" to java.util.Random(1).let { r -> ByteArray(150_000).also(r::nextBytes) },
        "conf/model.conf" to "--sample-frequency=16000\n".toByteArray(),
        "graph/HCLr.fst" to java.util.Random(2).let { r -> ByteArray(90_000).also(r::nextBytes) }
    )
    private val zip = zipOf(files)
    private val spec get() = specFor(zip)

    @Before fun setUp() {
        server.start()
        modelsRoot = temp.newFolder("files")
        downloads = temp.newFolder("no_backup", "model-downloads")
    }

    @After fun tearDown() = server.shutdown()

    private fun specFor(bytes: ByteArray) = ModelSpec(
        id = "test-model",
        url = server.url("/model.zip").toString(),
        sha256 = sha256(bytes),
        zipBytes = bytes.size.toLong(),
        unpackedBytes = files.values.sumOf { it.size.toLong() }
    )

    private fun installer(
        spec: ModelSpec = this.spec,
        storage: StorageProbe = StorageProbe { Long.MAX_VALUE },
        beforeRename: () -> Unit = {}
    ) = ModelInstaller(
        spec,
        modelsRoot,
        downloads,
        storage = storage,
        headroomBytes = 1_000,
        beforeRename = beforeRename
    )

    private fun assertInstalled(installer: ModelInstaller) {
        assertTrue(installer.isInstalled())
        files.forEach { (path, bytes) ->
            assertTrue(path, File(installer.modelDirectory, path).readBytes().contentEquals(bytes))
        }
        assertTrue(File(installer.modelDirectory, ModelInstaller.STAMP_FILE).readText().contains(spec.sha256))
        assertFalse("staging removed", File(modelsRoot, ModelInstaller.STAGING_DIRECTORY).exists())
        assertTrue("download removed", downloads.listFiles().isNullOrEmpty())
    }

    @Test fun installsAndReportsInstalled() = runBlocking {
        server.enqueue(MockResponse().setBody(Buffer().write(zip)))
        val installer = installer()
        assertEquals(ModelInstallState.NotInstalled, installer.state.value)

        assertEquals(ModelInstallState.Installed, installer.install())

        assertEquals(ModelInstallState.Installed, installer.state.value)
        assertInstalled(installer)
        assertEquals("identity", server.takeRequest().getHeader("Accept-Encoding"))
        // A second call does nothing.
        assertEquals(ModelInstallState.Installed, installer.install())
        assertEquals(1, server.requestCount)
    }

    @Test fun resumesAnInterruptedDownloadWithRange() = runBlocking {
        server.enqueue(
            MockResponse().setBody(Buffer().write(zip)).setHeader("ETag", "\"v1\"")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        val installer = installer()
        val first = installer.install()
        assertEquals(ModelInstallFailure.Network, (first as ModelInstallState.Failed).reason)
        server.takeRequest()
        val kept = File(downloads, "test-model.zip.part").length()
        assertTrue("some bytes kept: $kept", kept in 1 until zip.size)

        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $kept-${zip.size - 1}/${zip.size}")
                .setBody(Buffer().write(zip, kept.toInt(), zip.size - kept.toInt()))
        )
        assertEquals(ModelInstallState.Installed, installer.install())

        val resumed = server.takeRequest()
        assertEquals("bytes=$kept-", resumed.getHeader("Range"))
        assertEquals("\"v1\"", resumed.getHeader("If-Range"))
        assertInstalled(installer)
    }

    @Test fun restartsWhenTheServerIgnoresRange() = runBlocking {
        File(downloads, "test-model.zip.part").writeBytes(zip.copyOf(1_000))
        server.enqueue(MockResponse().setBody(Buffer().write(zip)))
        val installer = installer()

        assertEquals(ModelInstallState.Installed, installer.install())
        assertEquals("bytes=1000-", server.takeRequest().getHeader("Range"))
        assertInstalled(installer)
    }

    @Test fun checksumMismatchDeletesTheDownload() = runBlocking {
        val tampered = zip.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(tampered)))
        val installer = installer()

        val result = installer.install() as ModelInstallState.Failed

        assertEquals(ModelInstallFailure.ChecksumMismatch, result.reason)
        assertEquals(result, installer.state.value)
        assertFalse(installer.isInstalled())
        assertFalse(installer.modelDirectory.exists())
        assertTrue("download deleted", downloads.listFiles().isNullOrEmpty())
    }

    @Test fun truncatedZipIsRejectedAndNothingIsInstalled() = runBlocking {
        // A zip cut short before its central directory. Pinned as if it were the published file, so
        // it passes the checksum and fails at unpacking.
        val truncated = zip.copyOf(zip.size - 200)
        server.enqueue(MockResponse().setBody(Buffer().write(truncated)))
        val installer = installer(spec = specFor(truncated))

        val result = installer.install() as ModelInstallState.Failed

        assertEquals(ModelInstallFailure.CorruptArchive, result.reason)
        assertFalse(installer.modelDirectory.exists())
        assertFalse("staging removed", File(modelsRoot, ModelInstaller.STAGING_DIRECTORY).list()?.isNotEmpty() == true)
        assertTrue("download deleted", downloads.listFiles().isNullOrEmpty())
    }

    @Test fun refusesToStartWithoutEnoughSpace() = runBlocking {
        val installer = installer(storage = StorageProbe { 10_000 })

        val result = installer.install() as ModelInstallState.Failed

        assertEquals(ModelInstallFailure.InsufficientStorage, result.reason)
        assertEquals(spec.zipBytes + spec.unpackedBytes + 1_000, result.requiredBytes)
        assertEquals(0, server.requestCount)
    }

    @Test fun spaceCheckCountsBytesAlreadyDownloaded() {
        File(downloads, "test-model.zip.part").writeBytes(zip.copyOf(5_000))
        assertEquals(spec.zipBytes - 5_000 + spec.unpackedBytes + 1_000, installer().requiredBytes())
    }

    @Test fun crashBetweenUnpackAndRenameIsCleanedUpOnTheNextInstall() = runBlocking {
        server.enqueue(MockResponse().setBody(Buffer().write(zip)))
        val crashing = installer(beforeRename = { throw SimulatedCrash() })
        try {
            crashing.install()
            throw AssertionError("expected the simulated crash")
        } catch (_: SimulatedCrash) {
        }
        val staging = File(modelsRoot, ModelInstaller.STAGING_DIRECTORY)
        assertTrue("staging left behind", staging.list()!!.isNotEmpty())
        assertFalse(crashing.modelDirectory.exists())

        // The "restarted process": the verified zip is reused, so nothing is downloaded again.
        val restarted = installer()
        assertFalse(restarted.isInstalled())
        assertEquals(ModelInstallState.Installed, restarted.install())

        assertInstalled(restarted)
        assertEquals(1, server.requestCount)
    }

    @Test fun replacesAnInstallStampedWithAnotherChecksum() = runBlocking {
        val old = File(modelsRoot, "test-model").apply { mkdirs() }
        File(old, "stale.bin").writeText("old")
        File(old, ModelInstaller.STAMP_FILE).writeText("""{"id":"test-model","sha256":"00"}""")
        server.enqueue(MockResponse().setBody(Buffer().write(zip)))
        val installer = installer()
        assertFalse(installer.isInstalled())

        assertEquals(ModelInstallState.Installed, installer.install())

        assertInstalled(installer)
        assertFalse(File(installer.modelDirectory, "stale.bin").exists())
    }

    @Test fun unstampedDirectoryCountsAsInstalled() {
        File(modelsRoot, "test-model/am").mkdirs()
        assertTrue(installer().isInstalled())
        assertEquals(ModelInstallState.Installed, installer().state.value)
    }

    @Test fun httpErrorIsANetworkFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        val result = installer().install() as ModelInstallState.Failed
        assertEquals(ModelInstallFailure.Network, result.reason)
        assertNull(result.requiredBytes)
    }

    @Test fun parsesContentRange() {
        assertEquals(1000L, ModelInstaller.rangeStart("bytes 1000-1999/2000"))
        assertEquals(5L, ModelInstaller.rangeStart("bytes 5-9/*"))
        assertNull(ModelInstaller.rangeStart(null))
        assertNull(ModelInstaller.rangeStart("items 1-2/3"))
    }

    @Test fun pinnedSpecLooksPinned() {
        val pinned = SpeechModels.VoskSmallEnUs
        assertTrue(pinned.sha256.matches(Regex("[0-9a-f]{64}")))
        assertEquals(SpeechModels.OFFICIAL_URL, pinned.url)
        assertEquals(com.barrandfarm.podwash.analysis.vosk.VoskRecognizerEngine.MODEL_DIRECTORY, pinned.id)
    }

    private class SimulatedCrash : Error("process killed")

    private companion object {
        fun zipOf(entries: Map<String, ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("test-model/"))
                zip.closeEntry()
                entries.forEach { (path, bytes) ->
                    zip.putNextEntry(ZipEntry("test-model/$path"))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it)
        }
    }
}
