package com.barrandfarm.podwash.data.transfer

import com.barrandfarm.podwash.core.adspans.CloudCredentialException
import com.barrandfarm.podwash.core.adspans.CloudCredentialProvider
import com.barrandfarm.podwash.core.adspans.CloudCredentials
import com.barrandfarm.podwash.core.adspans.CredentialFailure
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TransferRelayTest {
    private val contract = Json.parseToJsonElement(
        File(requireNotNull(System.getProperty("podwash.contracts")), "transfer/relay.v1.json").readText()
    ).jsonObject
    private val responses = contract["responses"]!!.jsonObject
    private val server = MockWebServer().apply { start() }
    private val credentials = CloudCredentialProvider { CloudCredentials("id-token", "app-check") }
    private val relay = OkHttpTransferRelay(server.url("/"), credentials)

    @After
    fun tearDown() = server.shutdown()

    private fun path(name: String, word: String = "castle") =
        contract["paths"]!!.jsonObject[name]!!.jsonObject["path"]!!.jsonPrimitive.content.replace("{word}", word)

    private fun method(name: String) =
        contract["paths"]!!.jsonObject[name]!!.jsonObject["method"]!!.jsonPrimitive.content

    private fun status(name: String) = responses[name]!!.jsonObject["httpStatus"]!!.jsonPrimitive.int

    private fun error(name: String) = MockResponse().setResponseCode(status(name))
        .setBody("""{"detail":"${responses[name]!!.jsonObject["detail"]!!.jsonPrimitive.content}"}""")

    @Test
    fun `create uploads the bytes with credentials and reads the word`() = runBlocking {
        val example = responses["created"]!!.jsonObject["example"] as JsonObject
        server.enqueue(MockResponse().setResponseCode(status("created")).setBody(example.toString()))

        val result = relay.create(byteArrayOf(1, 2, 3))

        assertEquals(
            RelayResult.Success(
                CreatedTransfer(
                    example["word"]!!.jsonPrimitive.content,
                    example["expires_at"]!!.jsonPrimitive.content.toLong(),
                    example["owner_token"]!!.jsonPrimitive.content
                )
            ),
            result
        )
        val request = server.takeRequest()
        assertEquals(method("create"), request.method)
        assertEquals(path("create"), request.path)
        assertEquals("Bearer id-token", request.getHeader("Authorization"))
        assertEquals("app-check", request.getHeader("X-Firebase-AppCheck"))
        assertEquals(
            contract["payload"]!!.jsonObject["contentType"]!!.jsonPrimitive.content,
            request.getHeader("Content-Type")
        )
        assertArrayEquals(byteArrayOf(1, 2, 3), request.body.readByteArray())
    }

    @Test
    fun `fetch, complete, status and cancel use the contract paths`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(status("fetched")).setBody(Buffer().write(byteArrayOf(9, 8))))
        server.enqueue(MockResponse().setResponseCode(status("completed")))
        server.enqueue(
            MockResponse().setResponseCode(status("status")).setBody("""{"status":"downloaded","expires_at":5}""")
        )
        server.enqueue(MockResponse().setResponseCode(status("cancelled")))

        assertArrayEquals(byteArrayOf(9, 8), (relay.fetch(" Castle ") as RelayResult.Success).value)
        assertEquals(RelayResult.Success(Unit), relay.complete("castle"))
        assertEquals(RelayResult.Success(TransferStatus(SendStatus.Downloaded, 5)), relay.status("castle", "token"))
        assertEquals(RelayResult.Success(Unit), relay.cancel("castle", "token"))

        val owner = contract["auth"]!!.jsonObject["ownerHeader"]!!.jsonPrimitive.content
        for (name in listOf("fetch", "complete", "status", "cancel")) {
            val request = server.takeRequest()
            assertEquals(name, method(name), request.method)
            assertEquals(name, path(name), request.path)
            if (name == "status" || name == "cancel") assertEquals("token", request.getHeader(owner))
        }
    }

    @Test
    fun `errors map to typed results`() = runBlocking {
        server.enqueue(error("notFound"))
        server.enqueue(error("tooManyTries").setHeader("Retry-After", "120"))
        server.enqueue(error("tooManyTransfers").setHeader("Retry-After", "60"))
        server.enqueue(error("tooLarge"))
        server.enqueue(error("noWordFree"))
        server.enqueue(MockResponse().setResponseCode(500))

        assertEquals(RelayResult.NotFound, relay.fetch("castle"))
        assertEquals(RelayResult.TooManyTries(120), relay.fetch("castle"))
        assertEquals(RelayResult.TooManyTransfers(60), relay.create(byteArrayOf(1)))
        assertEquals(RelayResult.TooLarge, relay.create(byteArrayOf(1)))
        assertEquals(RelayResult.NoWordFree, relay.create(byteArrayOf(1)))
        assertEquals(RelayResult.ServerError(500), relay.fetch("castle"))
    }

    @Test
    fun `no firebase means unavailable without a request`() = runBlocking {
        val missing = OkHttpTransferRelay(
            server.url("/"),
            CloudCredentialProvider {
                throw CloudCredentialException("none", failure = CredentialFailure.NOT_CONFIGURED)
            }
        )
        assertEquals(RelayResult.Unavailable(CredentialFailure.NOT_CONFIGURED), missing.create(byteArrayOf(1)))
        assertEquals(0, server.requestCount)
    }
}
