package com.barrandfarm.podwash.core.adspans

/**
 * The listener's decision about sending transcript text to the cloud ad detector.
 *
 * [rawValue] is the persisted form. Anything unknown reads as [NOT_ASKED], so a corrupted
 * value can only ever ask again, never upload.
 */
enum class CloudConsentStatus(val rawValue: String) {
    /** Never prompted. Nothing is uploaded; the app may show the disclosure. */
    NOT_ASKED("notAsked"),

    /** Explicit opt-in from the disclosure. The only state that permits an upload. */
    GRANTED("granted"),

    /** Declined at the disclosure. Not prompted again automatically. */
    DECLINED("declined"),

    /** Turned off after granting. Behaves like [DECLINED]; kept separate for diagnostics. */
    WITHDRAWN("withdrawn")
    ;

    companion object {
        fun fromRaw(raw: String?): CloudConsentStatus = entries.firstOrNull { it.rawValue == raw } ?: NOT_ASKED
    }
}

/**
 * Persisted consent. [revision] increases on every change so a job started under an older
 * grant can tell that consent was withdrawn and granted again meanwhile.
 */
data class CloudConsentState(val status: CloudConsentStatus = CloudConsentStatus.NOT_ASKED, val revision: Long = 0) {
    /** True only after an explicit opt-in that has not been withdrawn. */
    val canUpload: Boolean get() = status == CloudConsentStatus.GRANTED

    /** iOS `cloudTranscriptProcessingConsentPrompted == false`. */
    val shouldPrompt: Boolean get() = status == CloudConsentStatus.NOT_ASKED

    /** A job tagged with [jobRevision] may keep uploading only while this still holds. */
    fun permits(jobRevision: Long): Boolean = canUpload && revision == jobRevision
}

sealed interface CloudConsentEvent {
    /** "Enable cloud ad detection" on the disclosure, or turning the setting on and accepting. */
    data object Accept : CloudConsentEvent

    /** "Not now" on the disclosure. */
    data object Decline : CloudConsentEvent

    /** Turning cloud ad detection off in Settings, including while a job is processing. */
    data object Withdraw : CloudConsentEvent
}

/**
 * Result of one consent event.
 *
 * @property cancelInFlight queued and running cloud jobs must stop and pending transcripts
 *   be discarded; set whenever uploads go from permitted to not permitted.
 * @property changed false when the event left the state as it was (no write needed).
 */
data class CloudConsentTransition(val state: CloudConsentState, val cancelInFlight: Boolean, val changed: Boolean)

/**
 * Pure consent state machine (iOS `SettingsView.enableCloudAdDetection`,
 * `declineCloudAdDetection` and the `cloudAdDetectionBinding` withdrawal).
 *
 * Consent only gates the cloud upload. Local profanity cleaning never reads it: declining
 * or withdrawing leaves transcription, muting and cached results on the device untouched.
 */
object CloudConsentMachine {
    fun reduce(current: CloudConsentState, event: CloudConsentEvent): CloudConsentTransition {
        val next = when (event) {
            CloudConsentEvent.Accept -> CloudConsentStatus.GRANTED
            CloudConsentEvent.Decline -> CloudConsentStatus.DECLINED
            CloudConsentEvent.Withdraw -> when (current.status) {
                CloudConsentStatus.GRANTED -> CloudConsentStatus.WITHDRAWN
                // Turning off something never enabled records nothing new.
                else -> current.status
            }
        }
        if (next == current.status) return CloudConsentTransition(current, cancelInFlight = false, changed = false)
        val state = CloudConsentState(next, current.revision + 1)
        return CloudConsentTransition(state, cancelInFlight = current.canUpload && !state.canUpload, changed = true)
    }
}
