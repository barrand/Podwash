package com.barrandfarm.podwash.ui.components

import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.Readiness
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class PrimaryAction { Download, Prepare, Play, Pause, Retry }

enum class StatusTone { Neutral, Active, Ready, Warning, Error }

/** What the trailing primary-state slot shows. Exactly one per row. */
sealed interface PrimarySlot {
    data class Action(val action: PrimaryAction) : PrimarySlot
    data object Waiting : PrimarySlot
    data class Progress(val fraction: Float?) : PrimarySlot
}

data class ReadinessPresentation(val status: String, val tone: StatusTone, val slot: PrimarySlot)

/** Normalizes measured progress: finite values clamp to 0..1, others are indeterminate. */
fun normalizedProgress(value: Double?): Float? = value?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat()

/** Readiness → status copy and primary slot (queue-screen-ux-redesign §2; iOS EpisodeRowView). */
fun presentReadiness(readiness: Readiness, now: Instant = Instant.now()): ReadinessPresentation = when (readiness) {
    Readiness.NotDownloaded -> ReadinessPresentation(
        "Not downloaded",
        StatusTone.Neutral,
        PrimarySlot.Action(PrimaryAction.Download)
    )
    Readiness.WaitingToDownload -> ReadinessPresentation(
        "Queued · Waiting to download",
        StatusTone.Neutral,
        PrimarySlot.Waiting
    )
    is Readiness.Downloading -> {
        val p = normalizedProgress(readiness.progress)
        val status = if (p == null) "Downloading" else "Downloading · ${(p * 100).roundToInt()}%"
        ReadinessPresentation(status, StatusTone.Active, PrimarySlot.Progress(p))
    }
    Readiness.DownloadedNotPrepared -> ReadinessPresentation(
        "Downloaded · Not prepared",
        StatusTone.Neutral,
        PrimarySlot.Action(PrimaryAction.Prepare)
    )
    Readiness.WaitingToPrepare -> ReadinessPresentation(
        "Downloaded · Queued for preparation",
        StatusTone.Neutral,
        PrimarySlot.Waiting
    )
    Readiness.Preparing -> ReadinessPresentation(
        "Preparing clean playback",
        StatusTone.Active,
        PrimarySlot.Progress(null)
    )
    Readiness.CheckingAds -> ReadinessPresentation("Checking for ads", StatusTone.Active, PrimarySlot.Progress(null))
    Readiness.ReadyOffline -> ReadinessPresentation(
        "Ready to play offline",
        StatusTone.Ready,
        PrimarySlot.Action(PrimaryAction.Play)
    )
    is Readiness.AdCheckDelayed -> ReadinessPresentation(
        "Ad check delayed · ${retryText(readiness.retryAt, now)}",
        StatusTone.Warning,
        PrimarySlot.Waiting
    )
    Readiness.DownloadFailed -> ReadinessPresentation(
        "Download failed",
        StatusTone.Error,
        PrimarySlot.Action(PrimaryAction.Retry)
    )
    Readiness.PreparationFailed -> ReadinessPresentation(
        "Local preparation failed",
        StatusTone.Error,
        PrimarySlot.Action(PrimaryAction.Retry)
    )
}

/**
 * The row's Play becomes Pause while that episode is the one playing (on-device run,
 * December 8); every other slot is unchanged.
 */
fun ReadinessPresentation.forPlayback(isPlayingThis: Boolean): ReadinessPresentation =
    if (isPlayingThis && slot == PrimarySlot.Action(PrimaryAction.Play)) {
        copy(slot = PrimarySlot.Action(PrimaryAction.Pause))
    } else {
        this
    }

internal fun retryText(retryAt: Instant?, now: Instant): String {
    if (retryAt == null) return "Retrying automatically"
    val seconds = Duration.between(now, retryAt).seconds
    return when {
        seconds <= 0 -> "Retrying now"
        seconds < 60 -> "Retrying in under 1 min"
        seconds < 3_600 -> "Retrying in ~${ceil(seconds / 60.0).toInt()} min"
        else -> "Retrying in ~${ceil(seconds / 3_600.0).toInt()} hr"
    }
}

/** "4 profanity · 2 ads · 1.5 min ads" (ADR-025). */
fun cleaningSummaryText(episode: Episode): String? {
    val summary = episode.cleaningSummary ?: return null
    val ads = if (summary.adCount == 1) "ad" else "ads"
    return "${summary.mutedWordCount} profanity · ${summary.adCount} $ads · ${summary.formattedAdMinutes} ads"
}

enum class MenuAction(val label: String, val destructive: Boolean = false) {
    PlayNext("Play Next"),
    RemoveFromUpNext("Remove from Up Next", destructive = true),
    CancelDownload("Cancel Download"),
    CancelPreparation("Cancel Preparation"),
    RetryNow("Retry now"),
    PlayWithoutAdSkipping("Play without ad skipping"),
    PlayOriginal("Play original audio"),
    ViewTranscript("View Transcript"),
    MarkPlayed("Mark as Played"),
    RemoveDownload("Remove Download", destructive = true)
}

enum class RowContext { Library, Queue, History }

/** Menu rules mirroring iOS `EpisodeMenuPolicy`; inapplicable items are omitted, not disabled. */
fun menuActions(episode: Episode, context: RowContext, isNowPlaying: Boolean = false): List<MenuAction> = buildList {
    if (!(context == RowContext.History && isNowPlaying)) add(MenuAction.PlayNext)
    if (episode.inUpNext) add(MenuAction.RemoveFromUpNext)
    if (episode.isCancellable && !isNowPlaying) {
        when (episode.readiness) {
            is Readiness.Downloading, Readiness.WaitingToDownload -> add(MenuAction.CancelDownload)
            Readiness.Preparing, Readiness.CheckingAds, Readiness.WaitingToPrepare -> add(MenuAction.CancelPreparation)
            else -> Unit
        }
    }
    val r = episode.readiness
    if (r is Readiness.AdCheckDelayed) {
        add(MenuAction.RetryNow)
        if (episode.hasLocalAudio && episode.canPlayWithoutAdSkipping) add(MenuAction.PlayWithoutAdSkipping)
    }
    if ((r == Readiness.PreparationFailed || r == Readiness.DownloadFailed) && episode.hasLocalAudio) {
        when {
            episode.canPlayWithoutAdSkipping -> add(MenuAction.PlayWithoutAdSkipping)
            episode.canPlayOriginal -> add(MenuAction.PlayOriginal)
        }
    }
    if (episode.hasTranscript) add(MenuAction.ViewTranscript)
    if (context != RowContext.History) {
        if (!episode.isPlayed) add(MenuAction.MarkPlayed)
        if (episode.hasLocalAudio && !isNowPlaying && !episode.isPlayed) add(MenuAction.RemoveDownload)
    }
}

fun formatClock(seconds: Double): String {
    val total = if (seconds.isFinite()) seconds.coerceAtLeast(0.0).toLong() else 0L
    val h = total / 3_600
    val m = (total % 3_600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

/** Spoken duration for TalkBack, e.g. "1 hour 2 minutes 5 seconds". */
fun spokenDuration(seconds: Double): String {
    val total = if (seconds.isFinite()) seconds.coerceAtLeast(0.0).toLong() else 0L
    val parts = mutableListOf<String>()
    val h = total / 3_600
    val m = (total % 3_600) / 60
    val s = total % 60
    if (h > 0) parts += "$h ${if (h == 1L) "hour" else "hours"}"
    if (m > 0) parts += "$m ${if (m == 1L) "minute" else "minutes"}"
    if (s > 0 || parts.isEmpty()) parts += "$s ${if (s == 1L) "second" else "seconds"}"
    return parts.joinToString(" ")
}

val SupportedSpeeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

fun speedLabel(speed: Float): String {
    val text = if (speed == 0.75f || speed == 1.25f) speed.toString() else String.format(Locale.US, "%.1f", speed)
    return "$text×"
}
