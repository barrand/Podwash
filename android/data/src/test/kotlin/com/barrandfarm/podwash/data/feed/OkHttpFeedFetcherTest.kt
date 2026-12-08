package com.barrandfarm.podwash.data.feed

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpFeedFetcherTest {
    private val server = MockWebServer().apply { start() }
    private val fetcher = OkHttpFeedFetcher(OkHttpClient(), maxBodyBytes = 1_000)

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `modified response carries body and validators`() = runBlocking {
        server.enqueue(MockResponse().setBody("<rss/>").setHeader("ETag", "\"a\"").setHeader("Last-Modified", "Wed"))
        val result = fetcher.fetch(server.url("/f").toString(), null) as FeedFetchResult.Modified
        assertEquals("<rss/>", String(result.body))
        assertEquals(FeedValidators("\"a\"", "Wed"), result.validators)
        val request = server.takeRequest()
        assertNull(request.getHeader("If-None-Match"))
    }

    @Test
    fun `conditional headers are sent and 304 is not modified`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(304))
        val result = fetcher.fetch(server.url("/f").toString(), FeedValidators("\"a\"", "Wed"))
        assertTrue(result is FeedFetchResult.NotModified)
        val request = server.takeRequest()
        assertEquals("\"a\"", request.getHeader("If-None-Match"))
        assertEquals("Wed", request.getHeader("If-Modified-Since"))
    }

    @Test
    fun `errors and oversized bodies are network failures`() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody("x".repeat(2_000)))
        assertThrows(FeedNetworkException::class.java) {
            runBlocking { fetcher.fetch(server.url("/f").toString(), null) }
        }
        assertThrows(FeedNetworkException::class.java) {
            runBlocking { fetcher.fetch(server.url("/f").toString(), null) }
        }
        assertThrows(FeedNetworkException::class.java) { runBlocking { fetcher.fetch("ftp://x/f", null) } }
    }
}
