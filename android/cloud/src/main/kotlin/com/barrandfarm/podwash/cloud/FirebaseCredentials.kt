package com.barrandfarm.podwash.cloud

import android.content.Context
import android.util.Log
import com.barrandfarm.podwash.core.adspans.CloudCredentialException
import com.barrandfarm.podwash.core.adspans.CloudCredentialProvider
import com.barrandfarm.podwash.core.adspans.CloudCredentials
import com.barrandfarm.podwash.core.adspans.CredentialFailure
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.google.firebase.auth.FirebaseAuth
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await

/** A Firebase ID token for the (anonymous) installation user. */
fun interface IdTokenSource {
    /** @throws CloudCredentialException with [CredentialFailure.FIREBASE_AUTH]. */
    suspend fun idToken(): String
}

/** An App Check token attesting this is the genuine app. */
fun interface AppCheckTokenSource {
    /** @throws CloudCredentialException with [CredentialFailure.APP_CHECK]. */
    suspend fun appCheckToken(): String
}

/**
 * Anonymous Auth + App Check credentials for the Cloud Run gateway (iOS
 * `FirebaseCloudCredentials`). Neither token identifies the listener; the anonymous UID is
 * only a stable installation identity for abuse protection. Both are fetched concurrently.
 */
class FirebaseCredentialProvider(private val idTokens: IdTokenSource, private val appCheckTokens: AppCheckTokenSource) :
    CloudCredentialProvider {
    override suspend fun credentials(): CloudCredentials = coroutineScope {
        val appCheck = async { appCheckTokens.appCheckToken() }
        val idToken = async { idTokens.idToken() }
        CloudCredentials(idToken = idToken.await(), appCheckToken = appCheck.await())
    }
}

/** Used when the build has no Firebase configuration: every request is typed "not configured". */
object NotConfiguredCredentialProvider : CloudCredentialProvider {
    override suspend fun credentials(): CloudCredentials = throw CloudCredentialException(
        "Firebase is not configured in this build",
        failure = CredentialFailure.NOT_CONFIGURED
    )
}

/** Firebase Auth, signing in anonymously on first use. */
class FirebaseAnonymousIdTokens(private val auth: FirebaseAuth) : IdTokenSource {
    override suspend fun idToken(): String = guarded(CredentialFailure.FIREBASE_AUTH) {
        val user = auth.currentUser ?: auth.signInAnonymously().await().user
        user?.getIdToken(false)?.await()?.token?.takeIf { it.isNotEmpty() }
    }
}

/** Firebase App Check with whichever provider [CloudFirebase.credentialProvider] installed. */
class FirebaseAppCheckTokens(private val appCheck: FirebaseAppCheck) : AppCheckTokenSource {
    override suspend fun appCheckToken(): String = guarded(CredentialFailure.APP_CHECK) {
        appCheck.getAppCheckToken(false).await().token.takeIf { it.isNotEmpty() }
    }
}

private suspend fun guarded(failure: CredentialFailure, block: suspend () -> String?): String {
    val token = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: CloudCredentialException) {
        throw error
    } catch (error: Exception) {
        throw CloudCredentialException("$failure token failed", error, failure)
    }
    return token ?: throw CloudCredentialException("$failure token missing", failure = failure)
}

/**
 * Firebase bootstrap for cloud ad detection (iOS `FirebaseCloudBootstrap`).
 *
 * The repository has no `google-services.json`. Without it the app must still build, run
 * and clean locally, so this returns [NotConfiguredCredentialProvider] instead of failing.
 */
object CloudFirebase {
    private const val TAG = "PodWashCloud"

    /**
     * @param firebaseConfigured the app's `BuildConfig.FIREBASE_CONFIGURED`.
     * @param useDebugAppCheck the app's `BuildConfig.APP_CHECK_DEBUG_PROVIDER`: the debug
     *   provider for debug and Play Internal builds, Play Integrity for release.
     */
    fun credentialProvider(
        context: Context,
        firebaseConfigured: Boolean,
        useDebugAppCheck: Boolean
    ): CloudCredentialProvider {
        if (!firebaseConfigured) return NotConfiguredCredentialProvider
        return try {
            val app = FirebaseApp.getApps(context).firstOrNull()
                ?: FirebaseApp.initializeApp(context)
                ?: return NotConfiguredCredentialProvider
            val appCheck = FirebaseAppCheck.getInstance(app)
            appCheck.installAppCheckProviderFactory(
                if (useDebugAppCheck) {
                    DebugAppCheckProviderFactory.getInstance()
                } else {
                    PlayIntegrityAppCheckProviderFactory.getInstance()
                }
            )
            FirebaseCredentialProvider(
                FirebaseAnonymousIdTokens(FirebaseAuth.getInstance(app)),
                FirebaseAppCheckTokens(appCheck)
            )
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Firebase unavailable; cloud ad detection disabled", error)
            NotConfiguredCredentialProvider
        }
    }
}
