package com.barrandfarm.podwash.core.adspans

import com.barrandfarm.podwash.core.model.CloudFailureCategory

/** Maps detector failures onto the stable iOS diagnostic categories. */
val AdDetectionFailure.category: CloudFailureCategory
    get() = when (this) {
        AdDetectionFailure.CREDENTIALS -> CloudFailureCategory.CREDENTIALS
        AdDetectionFailure.NOT_CONFIGURED -> CloudFailureCategory.CONFIGURATION
        AdDetectionFailure.FIREBASE_AUTH -> CloudFailureCategory.FIREBASE_AUTH
        AdDetectionFailure.APP_CHECK -> CloudFailureCategory.APP_CHECK
        AdDetectionFailure.UNAUTHORIZED -> CloudFailureCategory.UNAUTHORIZED
        AdDetectionFailure.NETWORK -> CloudFailureCategory.NETWORK
        AdDetectionFailure.RATE_LIMITED -> CloudFailureCategory.RATE_LIMITED
        AdDetectionFailure.SERVICE_UNAVAILABLE -> CloudFailureCategory.SERVICE_UNAVAILABLE
        AdDetectionFailure.REJECTED -> CloudFailureCategory.INVALID_RESPONSE
        AdDetectionFailure.INVALID_RESPONSE -> CloudFailureCategory.INVALID_RESPONSE
        AdDetectionFailure.TIMEOUT -> CloudFailureCategory.TIMEOUT
    }

/**
 * Whether a background job should try again later. Network, rate-limit, outage and
 * still-processing failures are transient; credential, configuration and contract failures
 * are not. App Check and Firebase Auth failures are transient too: tokens can recover.
 */
val AdDetectionFailure.isRetryable: Boolean
    get() = category.isRetryableAutomatically ||
        this == AdDetectionFailure.APP_CHECK ||
        this == AdDetectionFailure.FIREBASE_AUTH
