package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.adspans.AdSpanApiResult
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.CloudConsentStatus
import com.barrandfarm.podwash.core.adspans.CloudCredentialException
import com.barrandfarm.podwash.core.adspans.CloudCredentials
import com.barrandfarm.podwash.core.adspans.CredentialFailure
import com.barrandfarm.podwash.core.adspans.OkHttpAdSpanApi
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudConsentAndCredentialsTest {
    @get:Rule val temp = TemporaryFolder()
    private val files by lazy { ConsentFiles(temp.newFolder()) }

    @After fun close() = files.close()

    @Test fun consentPersistsAcrossRelaunch() = runBlocking {
        assertTrue(files.store.current().shouldPrompt)
        files.store.dispatch(CloudConsentEvent.Accept)
        val relaunched = files.relaunch().current()
        assertEquals(CloudConsentStatus.GRANTED, relaunched.status)
        assertTrue(relaunched.canUpload)

        val withdrawn = files.store.dispatch(CloudConsentEvent.Withdraw)
        assertTrue(withdrawn.cancelInFlight)
        val afterWithdraw = files.relaunch().current()
        assertEquals(CloudConsentStatus.WITHDRAWN, afterWithdraw.status)
        assertFalse(afterWithdraw.canUpload)
        assertFalse(afterWithdraw.shouldPrompt)
    }

    @Test fun declinePersistsAndIsNotPromptedAgain() = runBlocking {
        files.store.dispatch(CloudConsentEvent.Decline)
        val state = files.relaunch().current()
        assertEquals(CloudConsentStatus.DECLINED, state.status)
        assertFalse(state.shouldPrompt)
        assertFalse(state.canUpload)
    }

    @Test fun corruptConsentFileNeverUploads() = runBlocking {
        val dir = temp.newFolder()
        File(dir, "cloud_consent.preferences_pb").writeBytes(byteArrayOf(0x7f, 0x01, 0x02, 0x03))
        val corrupt = ConsentFiles(dir)
        try {
            assertFalse(corrupt.store.current().canUpload)
        } finally {
            corrupt.close()
        }
    }

    // region Credentials

    @Test fun firebaseProviderCombinesBothTokens() = runBlocking {
        val provider = FirebaseCredentialProvider({ "id" }, { "check" })
        assertEquals(CloudCredentials("id", "check"), provider.credentials())
    }

    @Test fun credentialFailuresAreTyped() = runBlocking {
        val authFails = FirebaseCredentialProvider(
            { throw CloudCredentialException("auth", failure = CredentialFailure.FIREBASE_AUTH) },
            { "check" }
        )
        assertFailure(CredentialFailure.FIREBASE_AUTH) { authFails.credentials() }
        val appCheckFails = FirebaseCredentialProvider(
            { "id" },
            { throw CloudCredentialException("check", failure = CredentialFailure.APP_CHECK) }
        )
        assertFailure(CredentialFailure.APP_CHECK) { appCheckFails.credentials() }
        assertFailure(CredentialFailure.NOT_CONFIGURED) { NotConfiguredCredentialProvider.credentials() }
    }

    @Test fun notConfiguredBuildSendsNothingAndReportsCloudUnavailable() = runBlocking {
        val provider = CloudFirebase.credentialProvider(
            context = throwingContext(),
            firebaseConfigured = false,
            useDebugAppCheck = true
        )
        assertTrue(provider === NotConfiguredCredentialProvider)
        // The transport never opens a connection without credentials.
        val client = OkHttpClient.Builder().addInterceptor { error("no request may be sent") }.build()
        val api = OkHttpAdSpanApi("https://example.invalid".toHttpUrl(), provider, client)
        assertEquals(
            AdSpanApiResult.CredentialsUnavailable(CredentialFailure.NOT_CONFIGURED),
            api.poll("job")
        )
    }

    // endregion

    private suspend fun assertFailure(expected: CredentialFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $expected")
        } catch (error: CloudCredentialException) {
            assertEquals(expected, error.failure)
        }
    }

    /** firebaseConfigured = false must return before touching the context. */
    private fun throwingContext(): android.content.Context = android.content.ContextWrapper(null)
}
