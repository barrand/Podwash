package com.barrandfarm.podwash.data.feed

import com.barrandfarm.podwash.data.net.await
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request

/** HTTP cache validators kept per feed (iOS `FeedValidators`). */
data class FeedValidators(val etag: String? = null, val lastModified: String? = null)

sealed interface FeedFetchResult {
    data class Modified(val body: ByteArray, val validators: FeedValidators) : FeedFetchResult
    data class NotModified(val validators: FeedValidators) : FeedFetchResult
}

/** Transport failure or a non-2xx/304 status. */
class FeedNetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)

fun interface FeedFetcher {
    suspend fun fetch(feedUrl: String, validators: FeedValidators?): FeedFetchResult
}

/** Conditional GET with `If-None-Match` / `If-Modified-Since`. RSS refresh may use any network. */
class OkHttpFeedFetcher(private val http: OkHttpClient, private val maxBodyBytes: Long = 32L shl 20) : FeedFetcher {
    override suspend fun fetch(feedUrl: String, validators: FeedValidators?): FeedFetchResult {
        val request = try {
            Request.Builder().url(feedUrl).get().apply {
                validators?.etag?.let { header("If-None-Match", it) }
                validators?.lastModified?.let { header("If-Modified-Since", it) }
            }.build()
        } catch (e: IllegalArgumentException) {
            throw FeedNetworkException("Not an http(s) URL: $feedUrl", e)
        }
        val response = try {
            http.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw FeedNetworkException("Feed request failed: ${e.message}", e)
        }
        return response.use {
            val received = FeedValidators(it.header("ETag"), it.header("Last-Modified"))
            when {
                it.code == 304 -> FeedFetchResult.NotModified(received)
                !it.isSuccessful -> throw FeedNetworkException("HTTP ${it.code} for $feedUrl")
                else -> {
                    val body = it.body ?: throw FeedNetworkException("Empty response")
                    val length = body.contentLength()
                    if (length > maxBodyBytes) throw FeedNetworkException("Feed is $length bytes")
                    val bytes = try {
                        body.source().use { source ->
                            if (!source.request(maxBodyBytes + 1)) {
                                source.buffer.readByteArray()
                            } else {
                                throw FeedNetworkException("Feed exceeds $maxBodyBytes bytes")
                            }
                        }
                    } catch (e: FeedNetworkException) {
                        throw e
                    } catch (e: IOException) {
                        throw FeedNetworkException("Feed body failed: ${e.message}", e)
                    }
                    FeedFetchResult.Modified(bytes, received)
                }
            }
        }
    }
}
