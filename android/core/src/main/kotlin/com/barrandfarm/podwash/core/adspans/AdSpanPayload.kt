package com.barrandfarm.podwash.core.adspans

import com.barrandfarm.podwash.core.TimedWord
import java.security.MessageDigest

/**
 * RSS metadata that may accompany a cloud request. Everything here is already public feed
 * text; [AdSpanPayload.request] strips markup and clips it to the backend's field limits.
 */
data class EpisodeMetadata(
    val showTitle: String = "",
    val showDescription: String = "",
    val episodeTitle: String = "",
    val episodeDescription: String = ""
)

/**
 * Builds the only thing PodWash ever uploads: timed transcript sentences plus bounded RSS
 * metadata, in the shape pinned by `contracts/phase0/ad-spans.v2.json`. The input is the
 * on-device transcript ([TimedWord]s); there is no audio parameter anywhere on this path.
 */
object AdSpanPayload {
    /** iOS `CloudAdSpanClient.sentences`: a silence gap this long starts a new sentence. */
    const val MAX_GAP_SECONDS = 18.0

    /** A sentence closes after this many words even without punctuation. */
    const val MAX_WORDS_PER_SENTENCE = 80

    /** A sentence closes once it spans this long. */
    const val MAX_SENTENCE_SECONDS = 18.0

    /** Backend `Sentence.text` max_length. */
    const val MAX_SENTENCE_CHARS = 8_000

    /** Backend `AdSpanRequest.sentences` max_length. */
    const val MAX_SENTENCES = 30_000

    /** iOS `SegmentationContext.trimmed(maxChars:)` for the two descriptions. */
    const val MAX_DESCRIPTION_CHARS = 800

    /** Backend `EpisodeContext.show` / `title` max_length. */
    const val MAX_TITLE_CHARS = 500

    /** Backend `AdSpanRequest.episode_id` max_length. */
    const val MAX_EPISODE_ID_CHARS = 512

    private val SENTENCE_END = charArrayOf('.', '?', '!')

    /**
     * Groups words into sentences exactly like iOS: words with non-finite or empty timing are
     * dropped; a sentence ends at `.`/`?`/`!`, after [MAX_WORDS_PER_SENTENCE] words, once it
     * spans [MAX_SENTENCE_SECONDS], or before a gap of [MAX_GAP_SECONDS]. IDs count from 0.
     */
    fun sentences(transcript: List<TimedWord>): List<Sentence> {
        val result = ArrayList<Sentence>()
        val words = ArrayList<TimedWord>()
        fun finish() {
            val first = words.firstOrNull() ?: return
            val last = words.last()
            val text = words.joinToString(" ") { it.word }.trim().take(MAX_SENTENCE_CHARS)
            words.clear()
            if (text.isEmpty() || result.size >= MAX_SENTENCES) return
            result += Sentence(id = result.size, start = first.start, end = last.end, text = text)
        }
        for (word in transcript) {
            if (!word.start.isFinite() || !word.end.isFinite() || word.end <= word.start || word.start < 0) continue
            words.lastOrNull()?.let { prior -> if (word.start - prior.end >= MAX_GAP_SECONDS) finish() }
            words += word
            val duration = word.end - words.first().start
            if (word.word.indexOfAny(SENTENCE_END) >= 0 || words.size >= MAX_WORDS_PER_SENTENCE ||
                duration >= MAX_SENTENCE_SECONDS
            ) {
                finish()
            }
        }
        finish()
        return result
    }

    /**
     * The full request body, or null when the transcript has no timed text (nothing is sent).
     *
     * @param requestId 16–160 characters; see [requestId] for a stable, idempotent value.
     * @param episodeId the listener-facing episode identity; IDs over 512 characters are
     *   replaced by `sha256:<hex>` so the backend never rejects them.
     */
    fun request(
        requestId: String,
        episodeId: String,
        transcript: List<TimedWord>,
        metadata: EpisodeMetadata = EpisodeMetadata()
    ): AdSpanRequest? {
        require(requestId.length in 16..160) { "request_id must have 16–160 characters" }
        require(episodeId.isNotEmpty()) { "episode_id must not be empty" }
        val sentences = sentences(transcript)
        if (sentences.isEmpty()) return null
        return AdSpanRequest(
            requestId = requestId,
            episodeId = boundedEpisodeId(episodeId),
            episode = EpisodeContext(
                show = clip(metadata.showTitle, MAX_TITLE_CHARS),
                showDescription = clip(metadata.showDescription, MAX_DESCRIPTION_CHARS),
                title = clip(metadata.episodeTitle, MAX_TITLE_CHARS),
                description = clip(metadata.episodeDescription, MAX_DESCRIPTION_CHARS)
            ),
            sentences = sentences
        )
    }

    /**
     * A request ID that is the same every time this transcript is submitted for this
     * episode, so a WorkManager retry or a relaunch resubmits an identical body. (The
     * backend's job key ignores `request_id`; the stable value keeps logs correlated.)
     */
    fun requestId(episodeKey: String, transcriptFingerprint: String): String =
        "android-" + sha256Hex("$episodeKey\n$transcriptFingerprint").take(40)

    /**
     * Identity of the uploaded transcript content: SHA-256 over the pipeline version and each
     * sentence's ID, millisecond times and text. A new transcript, a regrouping rule change
     * or a pipeline bump changes it, which invalidates cached ad spans.
     */
    fun fingerprint(sentences: List<Sentence>): String {
        val material = buildString {
            append(AdSpanContract.PIPELINE_VERSION).append('\n')
            append("schema:").append(AdSpanContract.SCHEMA_VERSION).append('\n')
            for (sentence in sentences) {
                append(sentence.id).append('\t')
                append(Math.round(sentence.start * 1000)).append('\t')
                append(Math.round(sentence.end * 1000)).append('\t')
                append(sentence.text).append('\n')
            }
        }
        return "sha256:" + sha256Hex(material)
    }

    fun transcriptFingerprint(transcript: List<TimedWord>): String = fingerprint(sentences(transcript))

    internal fun boundedEpisodeId(episodeId: String): String =
        if (episodeId.length <= MAX_EPISODE_ID_CHARS) episodeId else "sha256:" + sha256Hex(episodeId)

    /** Strips markup and collapses whitespace, then clips with a trailing ellipsis (iOS). */
    internal fun clip(raw: String, maxChars: Int): String {
        val stripped = raw.replace(TAG, " ").replace(WHITESPACE, " ").trim()
        if (stripped.length <= maxChars) return stripped
        return stripped.take(maxChars - 1) + "…"
    }

    internal fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private val TAG = Regex("<[^>]+>")
    private val WHITESPACE = Regex("\\s+")
}
