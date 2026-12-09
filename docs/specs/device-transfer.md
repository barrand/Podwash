# PodWash device transfer spec

> **Status:** Draft, 2026-12-09. Replaces the file-based iOS → Android spec of
> 2026-12-08.
>
> **Scope:** a **one-time move** of a listener's library from one phone to another,
> in any direction: iPhone → Android, Android → iPhone, iPhone → iPhone,
> Android → Android. The sending phone uploads its library to the PodWash server
> and shows **one 6-letter word**, such as `castle`. The receiving phone types the
> word, downloads the library, and imports it. The word works for **15 minutes**.
>
> **Out of scope:**
> - Ongoing or two-way sync. Accounts. Merging two libraries into one shared one.
> - Moving audio files or analysis caches.
> - Moving a file by hand. There is no file export or file import in the UI.

## 1. Why this works, and what makes it simple

Both apps already identify everything the same way:

- **Podcast:** its feed URL string. iOS `CDPodcast.feedURLString`, Android
  `podcasts.feedUrl`.
- **Episode:** `(feedUrl, episodeId)`. The `episodeId` is the trimmed `<guid>`,
  else the trimmed `<link>`, else `"<title>|<pubDate unix seconds>"`. iOS implements
  this in `RSSParser.swift` and Android in `Library.kt` (ADR-004).
- **Times:** positions and durations are seconds (Double) on both platforms.

The receiver subscribes to each feed, which fetches it fresh. It then attaches the
sent state to episodes by key. The match hints in §4.3 handle the few feeds where
the IDs don't line up.

The **transfer document** (§2–§4) is the library as JSON. Both apps write it and
both apps read it. The server never looks inside it (§6).

## 2. Transfer document

- **Encoding:** UTF-8 JSON.
- **On the wire:** raw DEFLATE (RFC 1951, no zlib or gzip header) of the UTF-8
  bytes. iOS uses `NSData.compressed(using: .zlib)` /
  `decompressed(using: .zlib)`, which are raw DEFLATE. Android uses
  `Deflater(level, nowrap = true)` / `Inflater(nowrap = true)`.
- **Size limit:** 4 MiB after compression. A large library is far below this.

### 2.1 Encoding rules (normative)

| Kind | Encoding |
|------|----------|
| Timestamps | **Integer Unix epoch milliseconds, UTC.** iOS must convert from `Date` itself. Do **not** use Swift's default `JSONEncoder` date strategy: it writes seconds since 2001-01-01. |
| Positions and durations | Double, seconds |
| Enums | lowercase camelCase strings, as listed in this spec. Android maps them to its capitalized names (`mute` → `Mute`). |
| Unknown keys | The receiver ignores them. |
| Missing optional keys | The receiver keeps its own default. |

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

- `source.platform` is `ios` or `android`. It is informational only.
- The receiver **rejects** a document when `format` is wrong or `version` is greater
  than the highest it knows. It then shows "Update PodWash on this phone, then try
  again."
- A new field that older receivers can safely ignore does not need a new
  `version`. Anything that changes meaning does.

## 4. Sections

### 4.1 `settings`

| Key | iOS (`podwash.settings.*`) | Android (`podwash_settings`) | Notes |
|-----|----------------------------|------------------------------|-------|
| `enabledWordCategories` | `enabledCategories` | `enabledWordCategories` | Category IDs are the same on both platforms (`contracts/cleaning/word-categories.v1.json`). The receiver drops unknown IDs. |
| `customWords` | `customWords` | `customWords` | Keeps order. The receiver normalizes again when writing. |
| `cleaningAction` | `defaultCleaningAction` | `cleaningAction` | `mute` \| `skip` |
| `unrelatedContentEnabled` | `unrelatedContentEnabled` | same | |
| `unrelatedContentAction` | `unrelatedContentAction` | same | `mute` \| `skip` |
| `skipPreset` | `skipPreset` | same | `obvious` \| `more` \| `most` |
| `muteOverlay` | `muteOverlayMode` | `muteOverlay` | `off` \| `beep` \| `quack` |
| `defaultPlaybackSpeed` | `defaultPlaybackRate` | `defaultPlaybackSpeed` | The receiver snaps the value to its supported list. |
| `smartAutoplayEnabled` | same | same | |
| `autoDownloadEnabled` | same | same | |
| `cloudProcessingWanted` | `cloudTranscriptProcessingEnabled` **and** `…ConsentGranted` | consent state `Accepted` | **Never written** by the receiver. See below. |

- **Consent is not transferred.** If `cloudProcessingWanted` is true, the receiver
  ends the import by showing its own cloud ad detection consent prompt. Consent
  stays explicit and per device.
- **Not sent:**
  - Settings only one platform has, such as Android `autoDownloadRequiresWifi`.
    They keep the receiver's defaults.
  - Migration markers, such as iOS `automaticPreparationMigrationVersion`.
  - UI notice flags.

### 4.2 `podcasts`

```json
{ "feedUrl": "https://…", "title": "…", "collectionId": 12345,
  "subscribedAt": 1700000000000, "isBinge": false, "lastHeardAt": 1765100000000,
  "cleaningEnabled": true, "unrelatedContentEnabled": true }
```

- **iOS sender skips** the legacy `feedURLString == ""` row.
- `title` is only a fallback. The fresh feed fetch replaces it.
- **Per-show ad toggle:** iOS has `channelUnrelatedContentEnabled`; Android has none.
  The Android sender omits `unrelatedContentEnabled`, and the iOS receiver then
  keeps its default (on). The Android receiver ignores it.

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

- **`feedUrl` on iOS:** iOS episode IDs are globally unique, so the iOS sender takes
  the feed from `CDEpisode.podcast`. Rows with no podcast are dropped.
- **`preparation`:** `"explicit"` if the listener asked to prepare it, `"suppressed"`
  if automatic preparation was turned off for it, otherwise omitted. iOS:
  `EpisodePreparationPreferencesStore` (`explicitEpisodeIDs`,
  `automaticallySuppressedEpisodeIDs`). Android: `episode_state`
  `explicitPreparationRequested`, `automaticPreparationSuppressed`.
- **`wasDownloaded`** is a request, not state. The receiver queues a fresh download
  for unplayed episodes, as a listener download (Android `automatic = false`), so
  the "keep two ready" window doesn't cancel it. A failed download is sent as
  false.
- **iOS `episodeCleaningEnabled` is not sent.** iOS resets it on every feed upsert,
  so it isn't durable intent.
- **`match`** is used only when `(feedUrl, episodeId)` finds nothing. The receiver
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
- `intent` is `replay` for a replay entry (iOS `replayFeedURLString` set, Android
  `REPLAY`), otherwise `play` (`contracts/phase0/history-replay.v1.json`).

### 4.5 `history`

```json
{ "feedUrl": "…", "episodeId": "…", "episodeTitle": "…", "showTitle": "…",
  "publishedAt": 1764000000000, "audioUrl": "…",
  "completedAt": 1765000000000, "completedRunId": "…" }
```

- A direct copy of iOS `CDListeningEntry` / Android `listening_history`.
- `completedAt: null` is valid: it marks a "Previously marked played" entry.
- History survives unsubscribe on both platforms. Entries are imported **whether
  or not** the feed is subscribed or fetched.

### 4.6 `nowPlaying`

`{ "feedUrl": "…", "episodeId": "…" }` or `null`.

- The receiver restores it only if the episode matched and it has no session of
  its own. The resume position comes from §4.3.
- The playback run ID is not sent. The receiver starts a new run.

## 5. Not transferred

| Data | Why |
|------|-----|
| Audio files | Gigabytes. The receiver downloads again (§4.3 `wasDownloaded`). |
| Transcripts, interval cache, analysis artifacts, cloud ad spans | Tied to device-specific inputs: different speech models and audio fingerprints. Copies would fail the receiver's reuse checks. The receiver analyzes again. |
| Analysis jobs, feed refresh / ETag state, download progress | Process state and HTTP cache. |
| Firebase identity, cloud consent | Tied to the device; consent must be explicit (§4.1). |
| CarPlay | No state of its own. |

## 6. Server: the code handoff

The Cloud Run gateway in `backend/` gains a transfer relay. The ad detection
endpoints are unchanged.

### 6.1 Requests

Every request carries the same credentials as ad detection: `Authorization: Bearer
<Firebase anonymous ID token>` and `X-Firebase-AppCheck`. The anonymous UID is the
"phone" for the guess limits in §6.3. Transfers do **not** need cloud ad detection
consent: the listener starts each one by hand.

| Method and path | Who | Body | Success | Errors |
|---|---|---|---|---|
| `POST /v1/transfers` | Sender | The DEFLATE bytes (`application/octet-stream`) | `200 {"word", "expires_at", "owner_token"}` | `413` too large · `429` too many sends · `503` no word free |
| `GET /v1/transfers/{word}` | Receiver | — | `200`, the DEFLATE bytes | `404` · `429` |
| `POST /v1/transfers/{word}/complete` | Receiver, after importing | — | `204` | `404` · `429` |
| `GET /v1/transfers/{word}/status` | Sender, header `X-Transfer-Owner: <owner_token>` | — | `200 {"status", "expires_at"}` | `404` |
| `DELETE /v1/transfers/{word}` | Sender, header `X-Transfer-Owner` | — | `204` | `404` |

- `expires_at` is Unix epoch ms. `owner_token` is 32 random bytes, base64url. The
  server stores only its SHA-256.
- `status` is `waiting` (not downloaded yet), `downloaded`, `completed`, `expired`
  or `cancelled`.
- The receiver may download more than once while the word is live, so a failed
  import can be retried. `complete` deletes the payload.
- **One answer for every miss.** A word that is not in the list, never used,
  expired, completed or cancelled all get `404 {"detail": "No transfer with that
  word"}`. A guesser learns nothing.
- Words are matched case-insensitively after trimming spaces.

### 6.2 Words

- **List:** `contracts/transfer/words.v1.txt`, one lowercase word per line, each
  exactly 6 letters a–z. About 1,000 common, friendly English words: no rude
  words, no words with a well-known rude meaning, no near-duplicates that are easy
  to confuse when read aloud.
- **Copies:** the server (`backend/app/transfer_words.txt`), Android
  (`android/data/src/main/resources/transfer_words.txt`) and iOS
  (`PodWash/PodWash/TransferWords.txt`) each ship a copy. A test on each platform
  fails if its copy differs from the contract.
- **Picking a word:** the server picks at random among words that are free: no
  live transfer uses it, and it has rested for **24 hours** since its last
  transfer ended. A late typer then gets "No transfer with that word", never
  someone else's library.
- **Lifetime:** a word is live for **15 minutes** from upload, or until
  `complete` or `DELETE`, whichever comes first.

### 6.3 Guess limits

| Limit | Value | Response |
|---|---|---|
| Wrong words per phone (anonymous UID) | 5 in 15 minutes | `429 {"detail": "Too many tries"}`, `Retry-After` in seconds |
| Wrong words across all phones | 30 in 1 hour | same |
| Sends per phone | 10 in 1 hour | `429 {"detail": "Too many transfers"}` |

- A wrong word is any `GET` or `complete` that gets the `404` above.
- The limits are checked **before** the lookup, so a locked phone can't test words.
- With about 1,000 words, the app-wide limit caps a guesser at about 8 tries per
  15-minute window, under a 1% chance of reaching any one live transfer.

### 6.4 Storage

Firestore, which the gateway already uses:

- `transfer_codes/{word}`:
  - `status`, `owner_hash`, `created_at`, `expires_at`, `ended_at`, `rest_until`;
  - `chunk_count`, `size`;
  - `purge_at` (= `rest_until`), for the TTL policy.
- `transfer_codes/{word}/chunks/{index}`: `data` (bytes, at most 900,000 per chunk,
  under Firestore's 1 MiB document limit) and `purge_at` (= `expires_at`).
- `transfer_guards/{key}`: recent failure times for `uid:<uid>`, `global` and
  `send:<uid>`, and `purge_at`.

**Deletion:**
- The payload is deleted on `complete` or `DELETE`.
- After 15 minutes the server refuses to serve it. The next request that touches
  the word, and every new upload (a sweep of up to 20 expired words), deletes its
  chunks.
- Firestore TTL policies on `purge_at` remove anything left over, usually within a
  day.

**Logging:** no payload bytes, words or tokens. Only an event name, size, and
outcome.

## 7. Sending (both apps)

**Settings → Switch devices → Send to another device.**

1. Build the transfer document from local data (§4). Nothing local changes.
2. Compress and `POST`. While it uploads: "Getting a code…".
3. Show the word large, with "Expires in mm:ss" and a progress bar. The copy:
   "On your other device, open PodWash → Settings → Get from another device and
   enter". Under it: the counts ("42 shows · 1,318 history entries · 7 in Up
   Next").
4. While the screen is open, poll `status` every 3 seconds.
   - `downloaded`: "Your other device is importing…".
   - `completed`: "Moved" with a check mark: "Your library is on your other
     device. The copy on the server is deleted." and a Done button.
   - `expired`: "This code expired." with **Get a new code**.
5. **Cancel code** sends `DELETE` and closes the screen. Leaving the screen any
   other way leaves the word live until it expires.

**Errors:**
- No network, or the server unreachable: "Couldn't reach PodWash. Check your
  connection and try again."
- `429`: "You've made several codes in a row. Try again in a few minutes."
- `503`: "No codes are free right now. Try again in a few minutes."
- Firebase not set up in this build: "Switching devices isn't available in this
  build."

## 8. Getting (both apps)

**Settings → Switch devices → Get from another device.**

1. A field: "Enter the word shown on your other phone." It suggests matching words
   from the list after 2 letters, and Continue accepts only list words. Text
   outside the list shows "That isn't one of PodWash's words. Check the spelling."
   locally, without asking the server and without using up a try.
2. `GET` the word: "Getting your library…".
   - `404`: "No transfer with that word. Check the word on your other phone." with
     the tries left (counted on the phone, from 5).
   - `429`: "Too many tries. Wait 15 minutes, then try again."
3. Inflate and parse (§3). A bad or newer document changes nothing and shows its
   error.
4. **Preview:** the counts and **Import**. If this phone already has
   subscriptions: "For episodes in the transfer, the other phone's progress
   replaces what is here. Nothing else is removed."
5. **Import:**
   1. **Subscribe** to each feed, at most 4 at a time, with progress ("Adding
      shows (12 of 42)…").
      - A failure is recorded and the import continues.
      - Failed shows get **Retry** on the result screen. Their history still
        imports.
   2. **Apply state** in one transaction:
      - **Podcasts:** keep the sent `subscribedAt` (the earlier one if the show
        was already here), `isBinge`, `lastHeardAt` (the later one) and
        `cleaningEnabled`.
      - **Episodes:** match them (§4.3) and write position, played, dismissed and
        preparation.
      - **History:** union by key. When both have a row, keep the later
        `completedAt`.
      - **Queue:** if this phone's queue is empty, replace it. Otherwise append
        the entries that aren't already in it. Drop unmatched entries.
      - **Now playing:** §4.6.
   3. **Write settings** (§4.1).
   4. **Queue re-downloads** for matched, unplayed episodes with
      `wasDownloaded`, as listener downloads (§4.3).
6. `POST complete`, which deletes the copy on the server. If that fails, the
   import still counts; the word simply expires.
7. **Result:** counts imported, "Downloading 5 episodes again.", failed shows with
   **Retry**, and unmatched episodes by show and title. Then the cloud consent
   prompt if `cloudProcessingWanted` (§4.1).

### 8.1 Importing twice

Importing the same document twice gives the same result as importing it once.
Every step is an upsert or a union by key. Retry re-runs only the failed feeds.

## 9. Screens and copy

- **Settings section:** "Switch devices", after "Episode behavior" on iOS and in the
  matching place on Android. Two rows:
  - "Send to another device" — "Shows, progress, Up Next, history and settings"
  - "Get from another device" — "Enter a word from your other phone"
- **Privacy line** on the send screen: "Your library is kept on PodWash's server
  for up to 15 minutes, until your other device imports it."
- The public privacy page (`site/privacy/`) gains a paragraph on this.

## 10. Security and privacy

- **What the server holds:** the listener's subscriptions, progress, queue,
  history and settings, for up to 15 minutes, encrypted at rest by Google. Anyone
  with access to the Google Cloud project could read it in that window. This is an
  accepted trade-off for a 6-letter word (decided 2026-12-09); end-to-end
  encryption would need a longer code.
- **Guessing:** §6.3.
- **Abuse as free storage:** App Check, Firebase Auth, the 4 MiB limit, 10 sends
  per hour per phone, and the 15-minute life.
- **The owner token** stops anyone but the sender from reading the status or
  cancelling.

## 11. Tests and contracts

- **`contracts/transfer/transfer.v1.json`:** the golden transfer document, with an
  `expected` block of import results. It covers every section, a `completedAt:
  null` history entry, a `replay` queue entry, an episode that only matches by
  `audioUrl`, an unknown category ID and an unknown top-level key.
- **`contracts/transfer/relay.v1.json`:** the server API: paths, status codes,
  `detail` strings, limits and lifetimes. The backend tests and both clients' tests
  read it.
- **`contracts/transfer/words.v1.txt`:** the word list. Each platform's copy is
  checked against it.
- **Backend (Python unittest):** the in-memory store. Covers upload → get →
  complete; expiry at 15 minutes; the 24-hour rest; every miss being the same
  `404`; the guess limits, including that a locked phone can't test words; owner
  status and cancel; the size limit; chunking.
- **Android (Robolectric):**
  - The existing import test of the fixture.
  - A send test: import the fixture, export, and check the result round-trips.
  - DEFLATE round trip.
  - The relay client against `MockWebServer` and `relay.v1.json`.
- **iOS (XCTest, CI only):**
  - The existing export test.
  - An import test of the fixture against canned feeds, checking the `expected`
    goldens.
  - DEFLATE round trip.
  - The relay client against a stub `URLProtocol` and `relay.v1.json`.
- **Device check:** send the real iPhone library to the OnePlus 9 and record the
  matched and unmatched counts.

## 12. Deploying

These steps change shared cloud settings and need Bryce's go-ahead:

1. Firestore TTL policies on `transfer_codes.purge_at`, the `chunks` collection
   group's `purge_at`, and `transfer_guards.purge_at`.
2. Deploy the gateway to Cloud Run.
3. Publish the privacy page update (Firebase Hosting).
4. Ship both apps. The rows work only after step 2.
