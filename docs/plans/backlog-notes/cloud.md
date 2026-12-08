# Android Phase 5 cloud ad detection — items that need you

The code is in `android/cloud` (consent store, Firebase credentials, WorkManager job,
`CloudAdDetection` facade) and `android/core` `core.adspans` (payload builder, consent
state machine, typed presets → skip intervals, replay override, cache rules). Tests run
without Firebase, network, or a device. The items below need accounts, consoles, a
device, or a decision from you.

## 1. Register the Android app in Firebase

1. In the existing PodWash Firebase project, add an Android app with package
   `com.barrandfarm.podwash`.
2. Add the SHA-256 fingerprints of the **upload key** and of the **Play App Signing key**
   (Play Console → Test and release → App integrity). Add the debug keystore's SHA-256 too
   if you want App Check from debug builds.
3. Download `google-services.json` to `android/app/google-services.json` (gitignored).
   `:app` then applies the Google Services plugin and sets
   `BuildConfig.FIREBASE_CONFIGURED = true`. Without the file, cloud requests report
   `CloudAdStatus.Unavailable(CONFIGURATION)` and nothing is sent.
4. For CI release builds, store the file as a secret and write it before building.

## 2. Anonymous Auth

Firebase console → Authentication → Sign-in method → enable **Anonymous** (it is already
on for iOS; confirm it applies to the project, not per app).

## 3. App Check

1. App Check → Apps → the Android app → register **Play Integrity**. Link the Play Console
   app to the same Google Cloud project when prompted.
2. Debug and Play Internal builds (`BuildConfig.APP_CHECK_DEBUG_PROVIDER = true`) use the
   debug provider. On first run the app logs
   `Enter this debug secret into the allow list in the Firebase Console…`; add that token
   under App Check → Apps → Manage debug tokens. Each install of an internal build has its
   own token, so register testers' tokens or switch the internal track to Play Integrity
   once production App Check works from Play Internal Testing (Phase 5 exit gate).
3. Enforcement: the backend verifies App Check tokens itself (Cloud Run, not a Firebase
   product), so console "enforce" is not what gates requests. Confirm the backend's App
   Check verification accepts the new Android app ID (it verifies against the project,
   so no backend change is expected). Do not change the backend for this.

## 4. Staging backend test (needs a device and the configured build)

1. Build `:app:assembleDebug` with `google-services.json` and the debug token registered.
2. With cloud consent accepted, request detection for a synthetic transcript (for
   example the fixture in `contracts/phase0/ad-spans.v2.json`) against a staging
   endpoint: pass `CloudConfig(endpoint = "<staging url>".toHttpUrl(), …)`.
3. Expect `Submitting → Polling → Complete` and one `paid_ad` span 1.0–3.0 s.
4. Then a bounded production smoke request from a Play Internal build (Play Integrity).

## 5. Integration (owned by the `:app` session)

- `:app` does not depend on `:cloud` yet. Add `implementation(project(":cloud"))`, create
  the facade once in `Application.onCreate`:
  `CloudAdDetection.create(this, CloudConfig(BuildConfig.FIREBASE_CONFIGURED, BuildConfig.APP_CHECK_DEBUG_PROVIDER))`.
  The worker finds it through `CloudAdDetection.installedEngine`.
- Consent UI: the disclosure calls `accept()` / `decline()`; the Settings toggle calls
  `withdraw()`. `consent.shouldPrompt` replaces iOS `cloudTranscriptProcessingConsentPrompted`.
- **Two consent sources exist.** `:data` `SettingsRepository` already persists iOS-shaped
  `cloudProcessingEnabled` / `cloudConsentPrompted` / `cloudConsentGranted`. `:cloud`'s
  `CloudConsentStore` is the one the upload path reads. Decide: make the UI read and write
  only `CloudAdDetection` and retire the `:data` flags, or mirror them. Until then they can
  disagree.
- Playback: `skipIntervals(episode, preset)` + `AdSkipSpans.combine(profanity, ads)`;
  replay uses `SkipOverrides.override(interval)` then a seek to its start.
- Call `invalidate(episode)` when the audio revision changes, the download is deleted, or
  the feed is removed. Preset changes need no call: filtering is local.
- Map `CloudAdStatus.Delayed` → `PreparationState.AdCheckDelayed`, `Failed(category)` →
  `NeedsAttention(Cloud(category))`.

## 6. Decisions I made that you may want to revisit

- **Kill switch memory:** after HTTP 503 "Cloud ad detection is disabled", new jobs are not
  sent for 1 hour in the same process (iOS does not remember it at all).
- **Retry bound:** WorkManager exponential backoff from 30 s, at most 5 attempts, network
  constraint; inside an attempt the detector keeps its 30 s / 120 s rate-limit waits and
  1–20 s polls. App Check and Firebase Auth failures count as transient.
- **Withdrawal keeps cached spans.** They never leave the device, so ad skipping from
  earlier results keeps working; pending transcripts are deleted.
- **Debug App Check provider ships in release.** It is only installed when
  `APP_CHECK_DEBUG_PROVIDER` is true, but the class is in the release APK. Moving it to an
  `internalImplementation`/`debugImplementation` dependency needs the provider choice to
  move into `:app`.
- **Episode ID sent** is the RSS episode ID (as iOS), hashed to `sha256:…` only when over
  512 characters. The backend's job key ignores `request_id` and `episode_id`.
