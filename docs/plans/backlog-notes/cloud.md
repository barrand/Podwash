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

### First production smoke test (December 8, 2026)

Debug build of `claude/cloud-test` (the cloud, playback, housekeeping and UI-fix branches
merged) with `google-services.json`, on the OnePlus 9 against the production endpoint. There
is no staging backend, so step 2's synthetic request was skipped.

Passed:

- Firebase starts, the debug App Check provider logs its token, and anonymous Auth signs in.
- Turning on Skip ads shows the first-use disclosure; accepting it queues a check right away
  for the planned, already-cleaned episode (Up First, December 7). Played episodes are not
  checked, by design.
- With the debug token registered, the check completed in about 10 s (job
  `jev-1.13.0:typed-blocks-v7.1:2:…`) and was cached under `files/cloud/ad-spans`.
- Returned segments: 765.11–783.23 s (`network_id`, `production_credit`, `signoff`) and
  783.23–785.36 s (`signoff`), the episode's closing credits. Neither counts under Obvious
  or More, so nothing is skipped by default, which is correct.
- Under **Skip most interruptions**, playback from 12:36 jumped from 12:41 to 13:05: the
  span is skipped in the player. The preset was set back to Obvious afterwards.

Found:

1. **Before the token was registered,** App Check returned 403 `App attestation failed`; the
   job used its 5 attempts (about 8 min) and was dropped. Registering the token later does
   not revive it. The only way to re-queue was turning cloud ad detection off and on (which
   shows the disclosure again). There is no per-episode retry in the row or its menu.
   **Fixed in `31e1a86e`:** the background check is now followed, so its terminal failure
   becomes `NeedsAttention(Cloud)` and the row's Retry runs only the ad check again.
2. **The row did not show the failure.** After the process restarted, the episode read
   "Ready to play offline" with no sign that the ad check failed (`NeedsAttention(Cloud)` is
   expected). Cause: checks started when consent is granted after preparation
   (`checkAdsForPlanned`) dropped their status. **Fixed in `31e1a86e`** (same change as 1).
3. **Row summaries never count cloud ads.** `CleaningSummaries` builds the
   "N profanity · N ads · N min ads" line from local intervals only, so Android always says
   "0 ads", even with an active, skipped cloud span. **Fixed in `31e1a86e`:** the summary
   merges the segments the skip preset removes, as the player does.
4. **Not flagged by the backend (its call, not an app bug):** the December 7 episode's
   promo for The Sunday Story (about 12:05–12:40) came back without a
   `cross_show_promo` or `publisher_promo` segment.

Re-checked on the phone with `31e1a86e`: under Skip most interruptions the December 7 row
reads "11 profanity · 1 ad · 0.3 min ads" (the two adjacent segments merge into one 20 s
span); under Obvious it reads 0 ads, as it should. The December 6 episode went through the
normal path untouched: automatic download, local cleaning, then a cloud check (one
`production_credit`/`signoff` segment, 1256.5–1274.8 s). The failure-and-retry fix is
covered by `CloudAdsIntegrationTest` only; it was not reproduced on the phone.

Not checked: a `paid_ad` or `underwriting` span (neither episode's audio had one; NPR's
sponsor break starts after the transcript ends), Play Integrity from a Play Internal build,
and withdrawal.

## 5. Integration into `:app` — done

`:app` depends on `:cloud` and cloud ad detection works end to end in code. JVM tests use a fake
(`FakeCloudAds`); nothing here has run on a device or against the backend (that is §4).

What is wired:

- **Creation.** `di/AppModule` provides one `CloudAdDetection` per process with
  `CloudConfig(BuildConfig.FIREBASE_CONFIGURED, BuildConfig.APP_CHECK_DEBUG_PROVIDER)`.
  `PodWashApplication.onCreate` creates it first in the main process, so `AdDetectionWorker`
  finds `installedEngine`. `AppGraph` sees it through the `app.CloudAds` port
  (`FacadeCloudAds`; `NoCloudAds` when there is no cloud). R8 checks now also require
  `AdDetectionWorker` and its `(Context, WorkerParameters)` constructor.
- **Consent (decided).** The UI reads and writes only `CloudAdDetection`. `:data`'s
  `cloudProcessingEnabled` / `cloudConsentPrompted` / `cloudConsentGranted` are no longer read
  or written by the app. They stay in `SettingsRepository` unused (removing them is a `:data`
  change for later). There is no migration because no Android build has shipped.
  - Settings toggle on → disclosure → **Turn On Ad Skips** = `accept()` and Skip Ads on;
    **Not now** = `decline()`. Toggle off = `withdraw()` (in-flight checks stop, cached spans
    stay usable, Skip Ads turns off).
  - First-use disclosure (iOS `requestCloudConsentBeforeDownload`): while
    `consent.shouldPrompt`, an explicit Download / Prepare waits for the answer
    (`CloudConsentGate`), and either answer releases it. It is not shown when the build has no
    Firebase configuration, because nothing could be sent.
- **Upload after analysis.** When local analysis commits, `PreparationCoordinator` submits
  the committed timed transcript and RSS metadata, but only when Skip Ads is on, the build is
  configured and consent is granted. Turning consent or Skip Ads on later checks the planned
  episodes and the current episode that are already prepared, without holding back their
  readiness.
- **Preparation states** (`CloudAdStatus.toPreparation()`): Queued, Submitting, Polling and
  RateLimited map to `CheckingAds`; `Delayed` maps to `AdCheckDelayed`; `Failed(category)` maps
  to `NeedsAttention(Cloud(category))`. `Complete`, `ConsentRequired`, `Unavailable` and
  `CloudDisabled` map to `Ready`, so local cleaning alone is never held back. Retry on a cloud
  failure re-runs only the ad check. Cancel during a check stops it and leaves the episode
  Ready. After a relaunch, checks that were in progress re-attach (the request is idempotent).
- **Playback.** `AnalysisCensorSpans` combines the committed intervals with the ad segments
  (`AdSkipSpans.intervals` under the current skip preset, then `AdSkipSpans.combine`), and
  `playbackIntervals` then applies the Skip Ads switch, its Mute or Skip action, and Play
  Original / Without Ad Skipping. Changing the preset never calls the cloud.
- **Replay.** The player screen shows iOS's "Skipped ~Ns — tap to play" banner for 15 s after
  an ad skip. Tapping it calls `PlaybackController.replayLastSkip()`. **Deviation:** the app
  does not use `core.adspans.SkipOverrides`. `:playback`'s `SkipEnforcer` already enforces
  skips and keeps overrides with the same rules inside the service, and the app may not change
  `:playback` internals. A second override list in the app would never be consulted.
  `SkipOverrides` stays available if skip enforcement ever moves out of the service.
- **UI.** The yellow ad bands on the player's super seek bar and the ad highlighting in the
  transcript (accent colour, like iOS) now show cloud ads. A muted word inside an ad stays
  marked muted (iOS: red over yellow).
- **Invalidate.** `invalidate(episode)` is called on Remove Download and for every episode of
  an unsubscribed feed. A changed audio file always passes through Remove Download or produces
  a new transcript, and the transcript fingerprint already makes a new transcript miss the
  cache, so there is no separate audio-revision hook.
- **Declined consent changes nothing.** `CloudAdsIntegrationTest` checks that preparation and
  playback intervals equal a graph with no cloud at all. It also covers accept, withdraw
  mid-check, delayed and failed checks and retry, the first-use disclosure, invalidation,
  replay and the status mapping. `AppGraphHiltTest` checks the production wiring and the
  worker factory.

Still to check on a device (after §1–§4):

1. First explicit Download asks the disclosure once. **Not now** downloads and cleans
   normally, with no network request to the Cloud Run endpoint.
2. Accept, then download and prepare: the row shows Checking for ads, then Ready. Yellow
   bands appear on the player bar, and the transcript highlights the ad.
3. Playback jumps the ad. The banner offers it, tapping plays the ad, and the next pass over
   it also plays it (it stays overridden for the rest of the episode).
4. Settings → turn cloud ad detection off during a check: the episode becomes Ready at once
   and WorkManager has no `ad-detection:*` work left.
5. Airplane mode during a check: Ad check delayed, then it completes when the network returns.
6. Kill the app during a check and relaunch: the check resumes and no duplicate job runs.

Open items:

- **Fixture launches** (debug) use the real consent store and cache under `files/cloud`; they
  are not namespaced per fixture run.
- **Retroactive checks** (consent granted later) only cover the planned and current episodes,
  to stay inside the backend's 20 requests per hour.
- **`AdCheckDelayed.retryAt`** is null: `CloudAdStatus.Delayed` does not carry WorkManager's
  next run time, so rows show "delayed" without a time.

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
