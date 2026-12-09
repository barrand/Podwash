# Device transfer implementation plan

**Status:** 2026-12-09. A–D built on `claude/ios-android-transfer`. The backend
tests (32), the Android unit tier (586) and the iOS unit tier on CI (372) pass. E (deploy)
needs Bryce's go-ahead; F (device check) needs the deployed server.

**Spec:** [device-transfer.md](../specs/device-transfer.md).

A listener switching phones taps **Send to another device** on the old phone. It
shows one 6-letter word for 15 minutes. On the new phone they tap **Get from another
device** and type the word. Works iPhone ↔ Android and same-platform.

## Decisions

### 2026-12-08
- **No sync, no accounts.** The move happens once, so there is nothing to merge.
- **Matching uses the shared episode identity**
  `(feedUrl, guid → link → title|unixSeconds)`. As a fallback, the receiver
  matches on the audio URL, then on title + date.
- **Audio and analysis are not moved.** The receiver downloads and analyzes again.
- **Cloud consent is not carried over.** The receiver asks again.
- **Re-importing is safe.** Every write is an upsert or a union by key.

### 2026-12-09
- **A word instead of a file.** The sender uploads to the existing Cloud Run
  gateway and shows one word from a list of about 1,000 six-letter words. No file
  export or import in the UI.
- **15 minutes**, then the word stops working. A used word rests for 24 hours
  before it's handed out again.
- **Guess limits:** 5 wrong words per phone per 15 minutes, 30 across all phones
  per hour. Every miss gets the same answer.
- **The server can read the library for those 15 minutes** (encrypted at rest by
  Google). Accepted: one short word can't carry an encryption key.
- **Generic names in both apps:** Settings → **Switch devices** → **Send to another
  device** / **Get from another device**.
- **Every direction**, so Android needs a sender and iOS needs a receiver.

## Work packages

### A. Contracts (`contracts/transfer/`)
- Keep `transfer.v1.json` (the document, with import goldens).
- Add `relay.v1.json` (server API) and `words.v1.txt` (the word list).

### B. Server (`backend/app/transfer.py`)
- The five endpoints, the word allocation, the guess limits, and chunked Firestore
  storage with an in-memory store for tests.
- Tests in `backend/tests/test_transfer.py`.

### C. Android (`android/data`, `android/app`)
- `TransferExporter` (Room + settings → document).
- DEFLATE codec.
- `TransferRelay` client (OkHttp, Firebase credentials).
- Screens: the Switch devices section, the send screen with word, countdown and
  status, and the get dialog with word suggestions, feeding the existing import
  dialogs.
- Remove the file picker.

### D. iOS (`PodWash/PodWash`)
- `TransferImporter`: the Swift version of the Android importer — subscribe,
  match, apply state, settings, re-download.
- DEFLATE codec and `TransferRelayClient` (URLSession, `FirebaseCloudCredentials`).
- Screens: the Switch devices section, `SendToDeviceView` and `GetFromDeviceView`.
- Remove `MoveToAndroidView`.

### E. Deploy (needs Bryce's go-ahead)
- Firestore TTL policies, the Cloud Run deploy and the privacy page (spec §12).

### F. Device check
- Send the real iPhone library to the OnePlus 9. Record the matched and unmatched
  counts here.

## Known gaps
- **Per-show ad toggle.** iOS has `channelUnrelatedContentEnabled` per show; Android
  has none. iOS → Android drops it, and Android → iOS leaves it on.
- **Per-episode cleaning toggle on iOS.** iOS resets it on every feed upsert, so it
  isn't sent.
- **Android-only settings** such as Wi-Fi-only downloads aren't sent.
