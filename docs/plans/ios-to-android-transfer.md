# iOS → Android transfer implementation plan

**Status:** A, B and C built on `claude/ios-android-transfer` (2026-12-09). The Android unit tier is green. The iOS exporter is compiled and tested only by iOS CI (no Mac in this session). D is still open.

**Spec:** [ios-to-android-transfer.md](../specs/ios-to-android-transfer.md).

A listener moving from iPhone to Android exports one file from iOS and imports it on
Android. This is a one-time, one-way move. There are no accounts, no server
storage and no ongoing sync.

## Decisions (2026-12-08)

- **A file, not cloud sync.** The move happens once, so there is nothing to merge
  and no account system to build. A code-based cloud handoff (spec §9) can reuse the
  same file later.
- **Matching uses the shared episode identity.** Both platforms identify episodes by
  `(feedUrl, guid → link → title|unixSeconds)`. As a fallback, the importer matches
  on the audio URL, then on title + date.
- **Audio and analysis are not moved.** Android downloads again and re-analyzes.
  iOS and Android use different speech-recognition models and different audio
  fingerprints, so imported caches would fail Android's checks anyway.
- **Cloud consent is not carried over.** Android asks for it again at the end of
  the import.
- **Re-importing is safe.** Every write is an upsert or a union by key. Nothing on
  Android is deleted.

## Work packages

### A. Contract fixture

- Add `contracts/transfer/transfer.v1.json` and a README entry.
- The fixture covers every section, an undated history entry, a replay queue entry,
  an episode that only matches by audio URL, an unknown category and an unknown key.

### B. Android importer (`android/data`, `android/app`)

**Core logic:**
- `TransferFile` models.
- A parser with version checks.
- Settings mapping.
- Episode matching.
- A single Room transaction that applies the state.
- A result report.

**Steps:** subscribe through `RoomFeedRepository.subscribe` (at most 4 at a time),
apply state, then queue re-downloads.

**Screens:** Settings → **Import from iPhone**, using the system file picker, then a
preview, progress, and a result screen with **Retry** for failed feeds. Finish with
the consent dialog when the iPhone had cloud processing on.

**Tests:**
- Robolectric import of the fixture against canned RSS.
- Importing twice changes nothing.
- Failed-feed and unmatched-episode reporting.

### C. iOS exporter (`PodWash/PodWash`)

**Core logic:** `TransferExporter` reads Core Data, `SettingsStore` and
`EpisodePreparationPreferencesStore`. It writes Unix epoch ms, never the default
`JSONEncoder` dates.

**Screen:** Settings → **Move to Android** → **Export**. It shows counts, a privacy
line and a `ShareLink`.

**Test:** an in-memory store seeded to match the fixture exports the fixture. Order
is ignored.

### D. Device check

Export the real iPhone library and import it on the OnePlus 9. Record the matched
and unmatched counts here.

## Known gaps

- **Per-show ad toggle.** iOS has `channelUnrelatedContentEnabled` per show; Android
  has no equivalent. v1 exports it and ignores it on import.
- **Per-episode cleaning toggle on iOS.** iOS resets it on every feed upsert, so it
  is not exported.
