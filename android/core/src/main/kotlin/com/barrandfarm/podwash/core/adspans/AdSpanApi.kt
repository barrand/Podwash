package com.barrandfarm.podwash.core.adspans

import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Firebase ID and App Check tokens, supplied by the app layer. */
data class CloudCredentials(val idToken: String, val appCheckToken: String) {
    override fun toString() = "CloudCredentials(<redacted>)"
}

/** Why credentials could not be produced; maps to the iOS diagnostic categories. */
enum class CredentialFailure {
    /** The build carries no Firebase configuration (`google-services.json`); cloud is unavailable. */
    NOT_CONFIGURED,
    FIREBASE_AUTH,
    APP_CHECK,
    UNAVAILABLE
}

class CloudCredentialException(
    message: String,
    cause: Throwable? = null,
    val failure: CredentialFailure = CredentialFailure.UNAVAILABLE
) : Exception(message, cause)

/** Injected by the app (Firebase Auth + App Check); core has no Firebase dependency. */
fun interface CloudCredentialProvider {
    /** @throws CloudCredentialException when either token cannot be produced. */
    suspend fun credentials(): CloudCredentials
}

sealed interface AdSpanApiResult {
    data class Success(val response: AdSpanResponse) : AdSpanApiResult

    /** HTTP 429. The backend sends no `Retry-After` today; honor one if it appears. */
    data class RateLimited(val retryAfter: Duration?) : AdSpanApiResult

    /** HTTP 503 with the backend's kill-switch detail. */
    data object CloudDisabled : AdSpanApiResult

    data class ServiceUnavailable(val httpStatus: Int) : AdSpanApiResult
    data class Unauthorized(val httpStatus: Int) : AdSpanApiResult
    data class Rejected(val httpStatus: Int) : AdSpanApiResult
    data object InvalidResponse : AdSpanApiResult
    data class CredentialsUnavailable(val failure: CredentialFailure = CredentialFailure.UNAVAILABLE) : AdSpanApiResult
    data class NetworkFailure(val cause: IOException) : AdSpanApiResult
}

interface AdSpanApi {
    suspend fun submit(request: AdSpanRequest): AdSpanApiResult
    suspend fun poll(jobId: String): AdSpanApiResult
}

class OkHttpAdSpanApi(
    private val baseUrl: HttpUrl,
    private val credentials: CloudCredentialProvider,
    private val client: OkHttpClient = OkHttpClient()
) : AdSpanApi {
    override suspend fun submit(request: AdSpanRequest): AdSpanApiResult {
        val body = AdSpanJson.encodeToString(AdSpanRequest.serializer(), request).toRequestBody(JSON)
        return execute(Request.Builder().url(url()).post(body))
    }

    override suspend fun poll(jobId: String): AdSpanApiResult =
        // Job IDs contain ':'; addPathSegment keeps the ID as one encoded segment.
        execute(Request.Builder().url(url { addPathSegment(jobId) }).get())

    private fun url(extra: HttpUrl.Builder.() -> Unit = {}): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(AdSpanContract.SUBMIT_PATH.trimStart('/'))
        .apply(extra)
        .build()

    private suspend fun execute(builder: Request.Builder): AdSpanApiResult {
        val tokens = try {
            credentials.credentials()
        } catch (error: CloudCredentialException) {
            return AdSpanApiResult.CredentialsUnavailable(error.failure)
        }
        val request = builder
            .header("Authorization", "Bearer ${tokens.idToken}")
            .header("X-Firebase-AppCheck", tokens.appCheckToken)
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use(::classify)
            } catch (error: IOException) {
                AdSpanApiResult.NetworkFailure(error)
            }
        }
    }

    private fun classify(response: Response): AdSpanApiResult {
        val text = response.body?.string().orEmpty()
        return when (val code = response.code) {
            in 200..299 -> try {
                AdSpanApiResult.Success(AdSpanJson.decodeFromString(AdSpanResponse.serializer(), text))
            } catch (_: SerializationException) {
                AdSpanApiResult.InvalidResponse
            } catch (_: IllegalArgumentException) {
                AdSpanApiResult.InvalidResponse
            }
            401, 403 -> AdSpanApiResult.Unauthorized(code)
            429 -> AdSpanApiResult.RateLimited(
                response.header("Retry-After")?.toLongOrNull()?.takeIf {
                    it >= 0
                }?.seconds
            )
            503 -> if (detail(text) ==
                CLOUD_DISABLED_DETAIL
            ) {
                AdSpanApiResult.CloudDisabled
            } else {
                AdSpanApiResult.ServiceUnavailable(code)
            }
            in 500..599 -> AdSpanApiResult.ServiceUnavailable(code)
            else -> AdSpanApiResult.Rejected(code)
        }
    }

    private fun detail(text: String): String? = try {
        (AdSpanJson.parseToJsonElement(text).jsonObject["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: Exception) {
        null
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()

        /** Distinguishes the backend kill switch from a Cloud Run outage. */
        const val CLOUD_DISABLED_DETAIL = "Cloud ad detection is disabled"
    }
}
