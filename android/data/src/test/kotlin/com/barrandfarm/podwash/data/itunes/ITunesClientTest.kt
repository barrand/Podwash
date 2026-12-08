package com.barrandfarm.podwash.data.itunes

import com.barrandfarm.podwash.data.Fixtures
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ITunesClientTest {
    private val server = MockWebServer()
    private lateinit var client: ITunesClient

    @Before
    fun setUp() {
        server.start()
        client = ITunesClient(
            http = OkHttpClient(),
            searchBaseUrl = server.url("/itunes/"),
            chartsBaseUrl = server.url("/charts/"),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `popular decodes the iOS fixture and uses the iOS query`() = runTest {
        server.enqueue(json(Fixtures.text("itunes/itunes_popular_response.json")))
        val results = client.popular()
        assertEquals(listOf(10001L, 10002L, 10003L), results.map { it.collectionId })
        assertEquals("Fixture Popular Beta", results[1].title)
        assertEquals("https://fixture.podwash.tests/feeds/popular-beta", results[1].feedUrl)
        assertEquals("https://fixture.podwash.tests/artwork/beta.png", results[1].artworkUrl)
        val request = server.takeRequest().requestUrl!!
        assertEquals("/itunes/search", request.encodedPath)
        assertEquals("podcast", request.queryParameter("term"))
        assertEquals("podcast", request.queryParameter("media"))
        assertEquals("podcast", request.queryParameter("entity"))
        assertEquals("25", request.queryParameter("limit"))
    }

    @Test
    fun `search encodes the trimmed term`() = runTest {
        server.enqueue(json(Fixtures.text("itunes/itunes_search_response.json")))
        val results = client.search("  rock & roll ")
        assertEquals(listOf("Fixture Search Delta", "Fixture Search Echo"), results.map { it.title })
        val request = server.takeRequest()
        assertEquals("rock & roll", request.requestUrl!!.queryParameter("term"))
        assertTrue(request.path!!.contains("term=rock%20%26%20roll"))
    }

    @Test
    fun `blank search makes no request`() = runTest {
        assertTrue(client.search("   ").isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `entries without a feed url are dropped and artwork falls back to 100px`() = runTest {
        server.enqueue(
            json(
                """{"resultCount":3,"results":[
                  {"collectionId":1,"collectionName":"No feed"},
                  {"collectionId":2,"collectionName":"Empty feed","feedUrl":""},
                  {"collectionId":3,"collectionName":"Small art","feedUrl":"https://x/f","artworkUrl100":"https://x/100.png","extra":true}
                ]}""",
            ),
        )
        val results = client.search("x")
        assertEquals(1, results.size)
        assertEquals("https://x/100.png", results[0].artworkUrl)
    }

    @Test
    fun `missing artwork is null`() = runTest {
        server.enqueue(json("""{"results":[{"collectionId":3,"collectionName":"A","feedUrl":"https://x/f"}]}"""))
        assertNull(client.search("x").single().artworkUrl)
    }

    @Test
    fun `http error is an invalid response`() = runTest {
        server.enqueue(json("{}", code = 503))
        assertFailure(ITunesException.Kind.InvalidResponse) { client.search("x") }
    }

    @Test
    fun `undecodable body is an invalid response`() = runTest {
        server.enqueue(json("<html>"))
        assertFailure(ITunesException.Kind.InvalidResponse) { client.search("x") }
    }

    @Test
    fun `dropped connection is a network failure`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFailure(ITunesException.Kind.Network) { client.search("x") }
    }

    @Test
    fun `top charts look up chart ids and keep chart order`() = runTest {
        server.enqueue(
            json(
                """{"feed":{"title":"Top Shows","results":[
                  {"id":"30002","name":"Second"},{"id":"30001","name":"First"},{"id":"30003","name":"No feed"}
                ]}}""",
            ),
        )
        server.enqueue(
            json(
                """{"resultCount":2,"results":[
                  {"collectionId":30001,"collectionName":"First","feedUrl":"https://x/1"},
                  {"collectionId":30002,"collectionName":"Second","feedUrl":"https://x/2"}
                ]}""",
            ),
        )
        val results = client.topCharts(country = "gb", limit = 3)
        assertEquals(listOf(30002L, 30001L), results.map { it.collectionId })
        assertEquals("/charts/api/v2/gb/podcasts/top/3/podcasts.json", server.takeRequest().requestUrl!!.encodedPath)
        val lookup = server.takeRequest().requestUrl!!
        assertEquals("/itunes/lookup", lookup.encodedPath)
        assertEquals("30002,30001,30003", lookup.queryParameter("id"))
        assertEquals("podcast", lookup.queryParameter("entity"))
    }

    @Test
    fun `empty chart makes no lookup`() = runTest {
        server.enqueue(json("""{"feed":{"results":[]}}"""))
        assertTrue(client.topCharts().isEmpty())
        assertEquals(1, server.requestCount)
    }

    private suspend fun assertFailure(kind: ITunesException.Kind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $kind")
        } catch (e: ITunesException) {
            assertEquals(kind, e.kind)
        }
    }
}
