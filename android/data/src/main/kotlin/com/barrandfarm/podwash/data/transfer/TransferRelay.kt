package com.barrandfarm.podwash.data.transfer

import com.barrandfarm.podwash.core.adspans.CloudCredentialException
import com.barrandfarm.podwash.core.adspans.CloudCredentialProvider
import com.barrandfarm.podwash.core.adspans.CredentialFailure
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** A word the server handed out for this phone's library. */
data class CreatedTransfer(val word: String, val expiresAt: Long, val ownerToken: String) {
    override fun toString() = "CreatedTransfer($word, expiresAt=$expiresAt, ownerToken=<redacted>)"
}

enum class SendStatus { Waiting, Downloaded, Completed, Expired, Cancelled }

data class TransferStatus(val status: SendStatus, val expiresAt: Long)

/** Every outcome of a relay call (contracts/transfer/relay.v1.json). */
sealed interface RelayResult<out T> {
    data class Success<T>(val value: T) : RelayResult<T>

    /** Unknown, expired, used or cancelled: the server answers all of them the same way. */
    data object NotFound : RelayResult<Nothing>
    data class TooManyTries(val retryAfterSeconds: Long?) : RelayResult<Nothing>
    data class TooManyTransfers(val retryAfterSeconds: Long?) : RelayResult<Nothing>
    data object TooLarge : RelayResult<Nothing>
    data object NoWordFree : RelayResult<Nothing>

    /** Firebase isn't set up in this build, or its tokens can't be had right now. */
    data class Unavailable(val failure: CredentialFailure) : RelayResult<Nothing>
    data class NetworkFailure(val cause: IOException) : RelayResult<Nothing>
    data class ServerError(val httpStatus: Int) : RelayResult<Nothing>
}

/** The code handoff on the Cloud Run gateway (docs/specs/device-transfer.md §6). */
interface TransferRelay {
    suspend fun create(payload: ByteArray): RelayResult<CreatedTransfer>
    suspend fun fetch(word: String): RelayResult<ByteArray>
    suspend fun complete(word: String): RelayResult<Unit>
    suspend fun status(word: String, ownerToken: String): RelayResult<TransferStatus>
    suspend fun cancel(word: String, ownerToken: String): RelayResult<Unit>
}

class OkHttpTransferRelay(
    private val baseUrl: HttpUrl,
    private val credentials: CloudCredentialProvider,
    private val client: OkHttpClient = OkHttpClient()
) : TransferRelay {
    override suspend fun create(payload: ByteArray): RelayResult<CreatedTransfer> =
        execute(Request.Builder().url(url()).post(payload.toRequestBody(OCTET))) { response ->
            val body = json.decodeFromString(CreatedBody.serializer(), response.body?.string().orEmpty())
            CreatedTransfer(body.word, body.expiresAt, body.ownerToken)
        }

    override suspend fun fetch(word: String): RelayResult<ByteArray> =
        execute(Request.Builder().url(url(word)).get()) { it.body?.bytes() ?: ByteArray(0) }

    override suspend fun complete(word: String): RelayResult<Unit> =
        execute(Request.Builder().url(url(word, "complete")).post(ByteArray(0).toRequestBody(null))) {}

    override suspend fun status(word: String, ownerToken: String): RelayResult<TransferStatus> = execute(
        Request.Builder().url(url(word, "status")).header(OWNER_HEADER, ownerToken).get()
    ) { response ->
        val body = json.decodeFromString(StatusBody.serializer(), response.body?.string().orEmpty())
        val status = SendStatus.entries.firstOrNull { it.name.equals(body.status, ignoreCase = true) }
            ?: SendStatus.Expired
        TransferStatus(status, body.expiresAt)
    }

    override suspend fun cancel(word: String, ownerToken: String): RelayResult<Unit> =
        execute(Request.Builder().url(url(word)).header(OWNER_HEADER, ownerToken).delete()) {}

    private fun url(vararg segments: String): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(PATH)
        .apply { segments.forEach { addPathSegment(it.trim().lowercase()) } }
        .build()

    private suspend fun <T> execute(builder: Request.Builder, read: (Response) -> T): RelayResult<T> {
        val tokens = try {
            credentials.credentials()
        } catch (e: CloudCredentialException) {
            return RelayResult.Unavailable(e.failure)
        }
        val request = builder
            .header("Authorization", "Bearer ${tokens.idToken}")
            .header("X-Firebase-AppCheck", tokens.appCheckToken)
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response -> classify(response, read) }
            } catch (e: IOException) {
                RelayResult.NetworkFailure(e)
            }
        }
    }

    private fun <T> classify(response: Response, read: (Response) -> T): RelayResult<T> {
        val retryAfter = response.header("Retry-After")?.toLongOrNull()
        return when (val code = response.code) {
            in 200..299 -> try {
                RelayResult.Success(read(response))
            } catch (_: Exception) {
                RelayResult.ServerError(code)
            }
            404 -> RelayResult.NotFound
            413 -> RelayResult.TooLarge
            429 -> if (detail(response) == TOO_MANY_TRANSFERS) {
                RelayResult.TooManyTransfers(retryAfter)
            } else {
                RelayResult.TooManyTries(retryAfter)
            }
            503 -> if (detail(response) == NO_WORD_FREE) RelayResult.NoWordFree else RelayResult.ServerError(code)
            401, 403 -> RelayResult.Unavailable(CredentialFailure.UNAVAILABLE)
            else -> RelayResult.ServerError(code)
        }
    }

    private fun detail(response: Response): String? = try {
        json.decodeFromString(ErrorBody.serializer(), response.body?.string().orEmpty()).detail
    } catch (_: Exception) {
        null
    }

    @Serializable
    private data class CreatedBody(
        val word: String,
        @SerialName("expires_at") val expiresAt: Long,
        @SerialName("owner_token") val ownerToken: String
    )

    @Serializable
    private data class StatusBody(val status: String, @SerialName("expires_at") val expiresAt: Long)

    @Serializable
    private data class ErrorBody(val detail: String? = null)

    companion object {
        const val PATH = "v1/transfers"
        const val OWNER_HEADER = "X-Transfer-Owner"
        const val TOO_MANY_TRANSFERS = "Too many transfers"
        const val NO_WORD_FREE = "No transfer words are free"
        private val OCTET = "application/octet-stream".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }
    }
}
