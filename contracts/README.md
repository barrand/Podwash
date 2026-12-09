# PodWash behavior contracts

The rules here describe observable behavior shared by iOS and Android. Each
rule has a stable ID, starting state, event, expected result, and source or
test references. The initial parity baseline is `82f2da5`.

- [`phase0/core-loop.v1.json`](phase0/core-loop.v1.json) separates the known
  transcript from speech recognition. It defines the word and expected mute
  interval, then the persisted position for the pause and relaunch scenario.
  Kotlin and Swift matching tests consume the same fixture. The paused
  position and relaunch behavior were verified on the OnePlus 9 5G.
- [`phase0/history-replay.v1.json`](phase0/history-replay.v1.json) records the
  queue and persistence transitions for replay from Listening History. It is a
  parity specification for a later slice.
- [`phase0/ad-spans.v2.json`](phase0/ad-spans.v2.json) pins examples of the
  backend's FastAPI submit and poll contract. The backend tests run these
  examples with an in-memory cache and a fake provider. The Android client in
  `android/core` (`com.barrandfarm.podwash.core.adspans`) uses the same fixture.
  Its JVM tests run against MockWebServer. They cover the exact request body
  and the Firebase Auth and App Check headers, decoding of the processing and
  complete responses, and polling with the server job ID. They also cover
  resubmitting after a 429 and treating the 503 kill switch as final without a
  retry. With consent off, the client sends nothing. The client rejects
  segments that do not match the submitted sentences. The backend sends no
  `Retry-After` header, so the client honors one if present and otherwise waits
  30 s and then 120 s.

## Cleaning domain (`cleaning/`)

The Android port lives in `android/core` under
`com.barrandfarm.podwash.core.cleaning` and `.transcript`. Its JVM tests read
these files and the iOS unit-test fixtures in `PodWash/PodWashTests/Fixtures/`
(`transcripts/spec-section8.*`, `transcripts/clamp-expansion.*` and
`cleaning/cleaning-summary-pinned.intervals.json`). The goldens were computed by
hand from the specs and ADRs, not by either implementation. The Swift tests do
not read the `cleaning/` files yet.

- [`cleaning/word-categories.v1.json`](cleaning/word-categories.v1.json) holds the
  category IDs, default profile, titles and seed lists, extracted verbatim from
  `WordCategories.swift`. A Kotlin test also checks the Swift source. When you
  add a word, change iOS, this file and the Kotlin list together.
- [`cleaning/matching.v1.json`](cleaning/matching.v1.json) covers
  normalization, exact matching, padding with the t=0 quirk, merging, and
  building intervals with an action ([matching spec](../docs/specs/matching-spec.md)).
- [`cleaning/cache-invalidation.v1.json`](cleaning/cache-invalidation.v1.json)
  defines the interval cache key material, file names and episode stems. It
  records, for each configuration change, whether the cached intervals, the
  transcript for reuse and the transcript for display still apply. It also
  pins the decoding of interval and transcript records. Android adds an audio
  revision token that iOS does not have.
- [`cleaning/transcript-display.v1.json`](cleaning/transcript-display.v1.json)
  covers listened, skipped-ad and muted classification and the scroll anchor
  (ADR-022). It also covers the active word (ADR-028), paragraphs, render
  blocks and timestamps.
- [`cleaning/cleaning-summary.v1.json`](cleaning/cleaning-summary.v1.json)
  covers summary counts, durations, rounding and labels (ADR-025).

The short test episode is the [existing synthetic pangram](../PodWash/PodWashTests/Fixtures/asr/asr-README.md).
`brown` is a test-only custom match word. The annotated transcript is the
independent timing reference. The [offline device run](../android/README.md#benchmark-device)
obtained the word and its timing directly from the on-device recognizer.

## Device transfer (`transfer/`)

The [device transfer spec](../docs/specs/device-transfer.md) moves a library between
phones with a one-word code.

- [`transfer/transfer.v1.json`](transfer/transfer.v1.json) is a hand-written
  transfer document. The iOS exporter test seeds a store from it, exports, and
  compares the result with it, leaving out the `expected` key. Both importers
  import it against canned feeds and check the `expected` goldens: an episode
  matched by its audio URL after its GUID changed, an episode no longer in its
  feed, a feed that fails, an undated history entry and a replay queue entry.
- [`transfer/relay.v1.json`](transfer/relay.v1.json) is the server API for the
  code handoff: paths, status codes, error details, limits and lifetimes.
- [`transfer/words.v1.txt`](transfer/words.v1.txt) is the word list. The server
  and both apps ship a copy, and each has a test that it matches.
