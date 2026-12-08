package com.barrandfarm.podwash.data.itunes

import com.barrandfarm.podwash.data.net.await
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** A directory result. iOS `PodcastSearchResult` (ADR-014). */
data class PodcastSearchResult(
    val collectionId: Long,
    val title: String,
    val feedUrl: String,
    val artworkUrl: String?,
    val author: String? = null
)

class ITunesException(val kind: Kind, cause: Throwable? = null) : Exception(kind.name, cause) {
    enum class Kind { Network, InvalidResponse }
}

/**
 * iTunes Search API and Apple's top-podcast chart. No account, no key; the
 * only data sent is the search term.
 */
class ITunesClient(
    private val http: OkHttpClient,
    private val searchBaseUrl: HttpUrl = "https://itunes.apple.com/".toHttpUrl(),
    private val chartsBaseUrl: HttpUrl = "https://rss.marketingtools.apple.com/".toHttpUrl(),
    private val limit: Int = 25
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /** Same query as iOS `defaultPopularURL`. */
    suspend fun popular(): List<PodcastSearchResult> = search("podcast")

    suspend fun search(term: String): List<PodcastSearchResult> {
        val trimmed = term.trim()
        if (trimmed.isEmpty()) return emptyList()
        val url = searchBaseUrl.newBuilder()
            .addPathSegment("search")
            .addQueryParameter("term", trimmed)
            .addQueryParameter("media", "podcast")
            .addQueryParameter("entity", "podcast")
            .addQueryParameter("limit", limit.toString())
            .build()
        return get<SearchPayload>(url).toResults()
    }

    /** Apple's top-podcasts chart for [country], resolved to feed URLs, in chart order. */
    suspend fun topCharts(country: String = "us", limit: Int = this.limit): List<PodcastSearchResult> {
        val chartUrl = chartsBaseUrl.newBuilder()
            .addPathSegments("api/v2/${country.lowercase()}/podcasts/top/$limit/podcasts.json")
            .build()
        val ids = get<ChartPayload>(chartUrl).feed.results.mapNotNull { it.id.toLongOrNull() }
        if (ids.isEmpty()) return emptyList()
        val byId = lookup(ids).associateBy { it.collectionId }
        return ids.mapNotNull { byId[it] }
    }

    suspend fun lookup(collectionIds: List<Long>): List<PodcastSearchResult> {
        if (collectionIds.isEmpty()) return emptyList()
        val url = searchBaseUrl.newBuilder()
            .addPathSegment("lookup")
            .addQueryParameter("id", collectionIds.joinToString(","))
            .addQueryParameter("entity", "podcast")
            .build()
        return get<SearchPayload>(url).toResults()
    }

    private suspend inline fun <reified T> get(url: HttpUrl): T {
        val response = try {
            http.newCall(Request.Builder().url(url).get().build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw ITunesException(ITunesException.Kind.Network, e)
        }
        return response.use {
            if (!it.isSuccessful) throw ITunesException(ITunesException.Kind.InvalidResponse)
            val body = try {
                it.body!!.string()
            } catch (e: IOException) {
                throw ITunesException(ITunesException.Kind.Network, e)
            }
            try {
                json.decodeFromString<T>(body)
            } catch (e: SerializationException) {
                throw ITunesException(ITunesException.Kind.InvalidResponse, e)
            } catch (e: IllegalArgumentException) {
                throw ITunesException(ITunesException.Kind.InvalidResponse, e)
            }
        }
    }

    private fun SearchPayload.toResults() = results.mapNotNull { entry ->
        val feedUrl = entry.feedUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val id = entry.collectionId ?: return@mapNotNull null
        PodcastSearchResult(
            collectionId = id,
            title = entry.collectionName ?: return@mapNotNull null,
            feedUrl = feedUrl,
            artworkUrl = (entry.artworkUrl600 ?: entry.artworkUrl100)?.takeIf { it.isNotBlank() },
            author = entry.artistName
        )
    }

    @Serializable
    private data class SearchPayload(val results: List<SearchEntry> = emptyList())

    @Serializable
    private data class SearchEntry(
        val collectionId: Long? = null,
        val collectionName: String? = null,
        val artistName: String? = null,
        val feedUrl: String? = null,
        val artworkUrl600: String? = null,
        val artworkUrl100: String? = null
    )

    @Serializable
    private data class ChartPayload(val feed: ChartFeed = ChartFeed())

    @Serializable
    private data class ChartFeed(val results: List<ChartEntry> = emptyList())

    @Serializable
    private data class ChartEntry(@SerialName("id") val id: String = "")
}
