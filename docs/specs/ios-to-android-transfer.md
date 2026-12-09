# PodWash iOS → Android transfer spec

> **Status:** Draft, 2026-12-08. Not implemented.
>
> **Scope:** a **one-time, one-way move** from an iPhone to an Android phone. The
> iPhone writes one export file. The user moves it to the Android phone (Google
> Drive, email to self, USB). Android imports it once.
>
> **Out of scope:**
> - Ongoing or two-way sync between devices.
> - Accounts, and anything stored on the server.
> - Moving audio files or analysis caches.
>
> A cloud handoff using a short code (§9) can come later on top of the same file.

## 1. Why a file, and what makes it work

Both apps already identify everything the same way, which makes this mostly
straightforward:

- **Podcast:** its feed URL string. iOS `CDPodcast.feedURLString`, Android
  `podcasts.feedUrl`.
- **Episode:** `(feedUrl, episodeId)`. The `episodeId` is the trimmed `<guid>`,
  else the trimmed `<link>`, else `"<title>|<pubDate unix seconds>"`. iOS implements
  this in `RSSParser.swift:228-236` and Android in `Library.kt:30` (ADR-004).
- **Times:** positions and durations are seconds (Double) on both platforms.

The importer subscribes to each feed, which fetches it fresh. It then attaches the
exported state to episodes by key. The match hints in §4.3 handle the few feeds
where the IDs don't line up.

## 2. File

- **Name:** `PodWash-Transfer-YYYY-MM-DD.podwash.json`
- **Encoding:** UTF-8 JSON, not compressed. Even a large library is well under 1 MB.
- **Privacy:** the file holds listening history and is not encrypted. The iOS
  export screen says so in one line.

### 2.1 Encoding rules (normative)

| Kind | Encoding |
|------|----------|
| Timestamps | **Integer Unix epoch milliseconds, UTC.** iOS must convert from `Date` itself. Do **not** use Swift's default `JSONEncoder` date strategy: it writes seconds since 2001-01-01. |
| Positions and durations | Double, seconds |
| Enums | lowercase camelCase strings, as listed in this spec. Android maps them to its capitalized names (`mute` → `Mute`). |
| Unknown keys | The importer ignores them. |
| Missing optional keys | The importer uses Android's default. |

## 3. Top-level shape

```json
{
  "format": "podwash.transfer",
  "version": 1,
  "exportedAt": 1765200000000,
  "source": { "platform": "ios", "appVersion": "1.4 (212)" },
  "settings": { },
  "podcasts": [ ],
  "episodes": [ ],
  "queue": [ ],
  "history": [ ],
  "nowPlaying": null
}
```

- The importer **rejects** a file when `format` is wrong or `version` is greater
  than the highest it knows.
- A new field that older importers can safely ignore does not need a new
  `version`. Anything that changes meaning does.

## 4. Sections

### 4.1 `settings`

| Export key | iOS source (`podwash.settings.*`) | Android target (`podwash_settings`) | Notes |
|------------|-----------------------------------|-------------------------------------|-------|
| `enabledWordCategories` | `enabledCategories` | `enabledWordCategories` | Category IDs are the same on both platforms (`contracts/cleaning/word-categories.v1.json`). The importer drops unknown IDs. |
| `customWords` | `customWords` | `customWords` | Keeps order. Android normalizes again when writing. |
| `cleaningAction` | `defaultCleaningAction` | `cleaningAction` | `mute` \| `skip` |
| `unrelatedContentEnabled` | `unrelatedContentEnabled` | same | |
| `unrelatedContentAction` | `unrelatedContentAction` | same | `mute` \| `skip` |
| `skipPreset` | `skipPreset` | same | `obvious` \| `more` \| `most` |
| `muteOverlay` | `muteOverlayMode` | `muteOverlay` | `off` \| `beep` \| `quack` |
| `defaultPlaybackSpeed` | `defaultPlaybackRate` | `defaultPlaybackSpeed` | Android snaps the value to its supported list. |
| `smartAutoplayEnabled` | same | same | |
| `autoDownloadEnabled` | same | same | |
| `cloudProcessingWanted` | `cloudTranscriptProcessingEnabled` **and** `…ConsentGranted` | **not written** | See below. |

- **Consent is not transferred.** If `cloudProcessingWanted` is true, Android ends
  the import by showing its own consent dialog (`CloudConsentDialog`). Consent
  stays explicit and per device.
- **Not exported:**
  - Android-only settings, such as `autoDownloadRequiresWifi`. They keep their
    Android defaults.
  - iOS migration markers, such as `automaticPreparationMigrationVersion`.
  - UI notice flags.

### 4.2 `podcasts`

```json
{ "feedUrl": "https://…", "title": "…", "collectionId": 12345,
  "subscribedAt": 1700000000000, "isBinge": false, "lastHeardAt": 1765100000000,
  "cleaningEnabled": true, "unrelatedContentEnabled": true }
```

- **Skipped on export:** the legacy `feedURLString == ""` row.
- `title` is only a fallback. The fresh feed fetch replaces it.
- **Parity gap:** iOS has a per-show `channelUnrelatedContentEnabled` toggle, and
  Android has only `cleaningEnabled`. v1 exports the field and Android ignores it
  until it has a per-show ad toggle. Impact is low: an iOS launch migration turned
  both flags on for every show, and turning cleaning on also turns ads on.

### 4.3 `episodes`

One entry for each episode that differs from its defaults. That means any of:
position > 0, played, dismissed from autoplay, downloaded, explicitly prepared, or
automatic preparation suppressed.

```json
{ "feedUrl": "https://…", "episodeId": "…",
  "positionSeconds": 1234.5, "isPlayed": false, "dismissedFromAutoplay": false,
  "wasDownloaded": true,
  "preparation": "explicit",
  "match": { "audioUrl": "https://…", "title": "…", "pubDate": 1764000000000 } }
```

- **`feedUrl` on iOS:** iOS episode IDs are globally unique, so the exporter takes
  the feed from `CDEpisode.podcast`. Stub rows with no podcast are dropped unless
  history refers to them.
- **`preparation`** comes from `EpisodePreparationPreferencesStore`:
  `"explicit"` if the episode is in `explicitEpisodeIDs`, `"suppressed"` if it is in
  `automaticallySuppressedEpisodeIDs`, otherwise omitted.
- **`wasDownloaded`** is a request, not state: Android queues a fresh download for
  unplayed episodes. It is a listener download (`automatic = false`), because the
  "keep two ready" window cancels automatic downloads outside it. So it does not
  wait for Wi-Fi. iOS `"failed"` is exported as false.
- **`episodeCleaningEnabled` is not exported.** iOS resets it on every feed upsert
  (`PodcastStore.swift:313`), so it isn't durable intent.
- **`match`** is used only when `(feedUrl, episodeId)` finds nothing. The importer
  then tries:
  1. the same `audioUrl`;
  2. the same `title` with a `pubDate` within 24 h.

  It accepts a match only if exactly one episode qualifies. Otherwise the episode
  is listed as unmatched.

### 4.4 `queue`

```json
[ { "feedUrl": "…", "episodeId": "…", "intent": "play" },
  { "feedUrl": "…", "episodeId": "…", "intent": "replay" } ]
```

- Array order is queue order: iOS `sortIndex`, Android `sortOrder`.
- `intent` is `replay` when iOS `replayFeedURLString` is set, otherwise `play`.
  Android maps these to `PLAY` / `REPLAY` (`contracts/phase0/history-replay.v1.json`).

### 4.5 `history`

```json
{ "feedUrl": "…", "episodeId": "…", "episodeTitle": "…", "showTitle": "…",
  "publishedAt": 1764000000000, "audioUrl": "…",
  "completedAt": 1765000000000, "completedRunId": "…" }
```

- This is a direct copy of `CDListeningEntry` to `listening_history`.
- `completedAt: null` is valid: it marks a "Previously marked played" entry, and
  Android already supports it.
- History survives unsubscribe on both platforms, and `listening_history` has no
  foreign key. Entries are imported **whether or not** the feed is subscribed or
  fetched.

### 4.6 `nowPlaying`

`{ "feedUrl": "…", "episodeId": "…" }` or `null`.

- Android restores it only if the episode matched. The resume position comes from
  §4.3.
- `playbackRunID` is not exported. Android starts a new run.

## 5. Explicitly not transferred

| Data | Why |
|------|-----|
| Audio files | Gigabytes. Android downloads again (§4.3 `wasDownloaded`). |
| Transcripts, interval cache, analysis artifacts, cloud ad spans | They are tied to device-specific inputs. iOS and Android use different ASR models, Android's reuse check needs its own audio fingerprint, and the cloud ad cache needs Android's own transcript fingerprint. Imported copies would fail those checks and be thrown away. Android analyzes again. |
| Analysis jobs, feed refresh / ETag state, download progress | Process state and HTTP cache. |
| Firebase identity, cloud consent | Tied to the device; consent must be explicit (§4.1). |
| CarPlay | No state of its own. |

## 6. iOS export

- **Entry point:** Settings → **Move to Android** → **Export**, which opens a
  share sheet (`ShareLink`) with the file.
- **Data access:** reads straight from the Core Data context and the
  `UserDefaults` stores listed above. Changes nothing.
- **Screen copy:**
  - Show counts before sharing: "12 shows · 340 history entries · 4 in Up Next".
  - Add one line saying the file holds listening history.
  - Explain how to move the file: Google Drive, Files, email.

## 7. Android import

- **Entry point:** Settings → **Import from iPhone**. It uses the system file
  picker (`ACTION_OPEN_DOCUMENT`) for `application/json` and `*/*`.

### 7.1 Steps

1. **Parse and validate** (§3). A bad file changes nothing.
2. **Preview** the counts, with an **Import** button. If Android already has
   subscriptions, the preview says that imported values win for the episodes in the
   file and that nothing else is removed.
3. **Subscribe** to each feed with `RoomFeedRepository.subscribe(feedUrl, from =
   null)`, at most 4 at a time, with progress shown.
   - A failure (Network / Timeout / MalformedFeed) is recorded and the import
     continues.
   - Failed feeds get a **Retry** on the result screen. Their history still
     imports.
4. **Apply state** in one Room transaction:
   - **Podcasts:** keep the imported `subscribedAt`, `isBinge`, `lastHeardAt` and
     `cleaningEnabled`. `subscribe` set `subscribedAt = now`, so overwrite it.
   - **Episodes:** match them (§4.3) and upsert `episode_state`: position, played,
     dismissed, `explicitPreparationRequested` and `automaticPreparationSuppressed`.
   - **History:** union by key. If a row already exists, keep the later
     `completedAt`.
   - **Queue:** if the Android queue is empty, replace it. Otherwise append the
     entries that are not already in it. Drop unmatched entries.
   - **Now playing:** see §4.6.
5. **Write settings** (§4.1).
6. **Queue re-downloads** for matched, unplayed episodes with `wasDownloaded`, as
   listener downloads (§4.3). The normal preparation pipeline then analyzes them.
7. **Show the result:**
   - counts imported;
   - failed feeds, with **Retry**;
   - unmatched episodes, by show and title;
   - then the cloud consent dialog, if `cloudProcessingWanted` (§4.1).

### 7.2 Re-running the import

Importing the same file twice gives the same result as importing it once. Every
step is an upsert or a union by key.

## 8. Tests and contract

- **Golden fixture:** `contracts/transfer/transfer.v1.json`, a small hand-written
  export. It covers:
  - all sections;
  - a `completedAt: null` history entry;
  - a `replay` queue entry;
  - an episode that only matches by `audioUrl`;
  - an unknown category ID;
  - an unknown top-level key.
- **Swift test:** builds an in-memory Core Data store and settings that match the
  fixture, exports them, and compares the result with the fixture. Field order and
  set order are ignored.
- **Kotlin test (Robolectric):** imports the fixture into an in-memory Room
  database, using a fake `FeedFetcher` that serves canned RSS. It asserts every
  row, checks that importing twice changes nothing, and checks the result report.
- **Device check:** export your real iPhone library and import it on the OnePlus
  9. Record the matched and unmatched counts in the parity notes.

## 9. Later: cloud handoff using a code (not v1)

- The iPhone uploads the same file, encrypted on the device, to the existing Cloud
  Run gateway (Firebase anonymous auth + App Check). It then shows a 6-digit code
  or QR code.
- Android enters the code and downloads and decrypts the file. The server deletes
  it on first download or after 10 minutes.
- The encryption key is carried in the code or QR code, so the server never sees
  the plaintext.
- No accounts and no merge logic. It replaces only the step of moving the file
  (§6) by hand.

## 10. Build order

1. This spec and the `contracts/transfer/transfer.v1.json` fixture.
2. The iOS exporter and its test.
3. The Android importer, its result screen, and its test.
4. The device check on your real library.
