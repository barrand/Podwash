# Android Phase 2 foundation — items that need the user

The build, verification tiers, CI, and fixture isolation are in place (see
[android/README.md](../../../android/README.md)). These items need accounts,
secrets, or a device, so they are left for you.

## 1. Upload keystore (Play App Signing)

1. Create an upload key, outside the repository:
   `keytool -genkeypair -v -keystore podwash-upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000`
2. Local builds: put the file at `android/keystore/podwash-upload.jks` (or
   anywhere) and create `android/keystore.properties` (both gitignored):
   `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. `storeFile` is
   relative to `android/`.
3. Back the keystore and passwords up in a password manager. Losing the
   upload key means a Play Console key reset.
4. Check: `scripts/verify-android.sh release`, then confirm
   `BuildConfig.RELEASE_SIGNED` is true in
   `android/app/build/generated/source/buildConfig/release/.../BuildConfig.java`.

## 2. Play Console

1. Create the app with package `com.barrandfarm.podwash` and enroll in Play App
   Signing (Google holds the app signing key; you upload with the upload key).
2. Set up the Internal testing track and add testers (your account first).
3. Upload `app-release.aab` from the CI `android-release-<sha>` artifact or a
   local `bundleRelease`. The plan's internal build is the `internal` build
   type; Play needs an AAB, so build it with `:app:bundleInternal` when you
   want the App Check debug provider on the track. Each upload needs a higher
   `versionCode` (the commit count on main, or `-Ppodwash.versionCode=N`).
4. Complete the store listing, content rating, data safety, and target
   audience forms that Play requires before an internal release can roll out.
5. Install from the Play internal testing link on the OnePlus 9 (exit gate:
   "an internal build installs on the physical phone").

## 3. Firebase project and `google-services.json`

1. In the existing PodWash Firebase project (the one iOS uses), add an Android
   app with package `com.barrandfarm.podwash`. Add the SHA-256 of the upload
   key and of the Play app signing key (Play Console → App integrity).
2. Download `google-services.json` to `android/app/google-services.json`
   (gitignored). The Google Services plugin applies automatically when the
   file exists; `BuildConfig.FIREBASE_CONFIGURED` becomes true.
3. Enable Anonymous Auth (already on for iOS) and App Check with the Play
   Integrity provider for the Android app.
4. Debug App Check: after the Firebase SDK dependencies are added (not done
   yet; the plan lists Anonymous Auth, App Check, Crashlytics), run a debug or
   internal build once, copy the debug token it logs, and register it under
   App Check → Apps → Manage debug tokens.
5. Crashlytics: enabling it later needs the Crashlytics Gradle plugin and the
   R8 mapping upload; `proguard-rules.pro` already keeps line numbers.

## 4. GitHub Actions secrets

Repository → Settings → Secrets and variables → Actions:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `base64 -w0 podwash-upload.jks` (PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes('podwash-upload.jks'))`) |
| `ANDROID_KEYSTORE_PASSWORD` | store password |
| `ANDROID_KEY_ALIAS` | `upload` |
| `ANDROID_KEY_PASSWORD` | key password |
| `ANDROID_GOOGLE_SERVICES_JSON` | the full contents of `google-services.json` |

With `ANDROID_KEYSTORE_BASE64` set, the release job requires signing
(`PODWASH_REQUIRE_RELEASE_SIGNING=1`) and fails rather than produce a
debug-signed bundle. Without it the job still builds, debug-signed.

Automated Play upload (e.g. a Play Developer API service account) is not
wired; add it once manual internal releases work.

## 5. Things to check on the first push

- `android.yml`, `contracts.yml`, and the newly path-filtered `test.yml` have
  not run on GitHub yet. Watch the first run, especially the
  `android-actions/setup-android` step downloading platform 37 and the nightly
  API 34 emulator job (`workflow_dispatch` runs it on demand).
- The first push of the unpushed Android history: four pre-enforcement commits
  that mixed main and test sources are allowlisted in
  `scripts/test-isolation-allowlist.txt`. Any other branch merged before that
  push that commits Android main and test sources together fails
  `check-test-isolation`; split it (tests commit, then implementation) or, only
  for work that predates this rule, add its full SHA to the allowlist.
- ktlint: code merged from branches written before the baseline existed may
  fail `ktlintCheck`. Run
  `android\gradlew.bat -p android ktlintFormatPaths -PktlintPaths=<files>` on the
  merged files, or `ktlintBaseline` to accept what remains.

## 6. Deferred

- Gradle dependency verification (`gradle/verification-metadata.xml`): skipped
  while several sessions add dependencies in parallel, because every new
  dependency would fail the build until the metadata is regenerated. Add it
  once the module dependencies settle:
  `gradlew -p android --write-verification-metadata sha256 help`.
- A version catalog (`gradle/libs.versions.toml`) would remove the repeated
  coroutine/serialization/JUnit versions across modules; best done right after
  the parallel module work merges.
- Hilt is not added yet. The fixture contract (`:testing`) assumes a debug-only
  Hilt module will bind fixture-backed repositories (see
  `android/testing/README.md`).
