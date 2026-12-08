#!/bin/sh
# Tests for scripts/verify-android.sh tier selection (VERIFY_DRY_RUN; no Gradle).
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
VERIFY="$ROOT/scripts/verify-android.sh"
FAIL=0

check() {
    label=$1; needle=$2; haystack=$3
    if printf '%s' "$haystack" | grep -qF -- "$needle"; then
        echo "ok — $label"
    else
        echo "FAIL — $label (missing: $needle)" >&2
        printf '%s\n' "$haystack" >&2
        FAIL=1
    fi
}
check_not() {
    label=$1; needle=$2; haystack=$3
    if printf '%s' "$haystack" | grep -qF -- "$needle"; then
        echo "FAIL — $label (unexpected: $needle)" >&2
        FAIL=1
    else
        echo "ok — $label"
    fi
}
run() { env -u ANDROID_SERIAL VERIFY_DRY_RUN=1 "$VERIFY" "$@" 2>&1; }

out=$(run)
check "default tier is unit" "tier=unit" "$out"
check "unit runs unitTests" " unitTests" "$out"
check "unit is unfiltered" "filtered=0" "$out"
check "unit runs every module" "--continue" "$out"
check "unit forces test execution per run" "-Ppodwash.verifyRunId=android-verify-" "$out"

out=$(run unit)
check "explicit unit" "tier=unit" "$out"

out=$(VERIFY_ANDROID_TIER=release run)
check "env selects tier" "tier=release" "$out"

out=$(run ui)
check "ui runs app JVM UI tests" ":app:testDebugUnitTest" "$out"
check_not "ui without device skips instrumented" "connectedDebugAndroidTest" "$out"

out=$(run ui --device ABC123)
check "ui with device runs instrumented" ":app:connectedDebugAndroidTest" "$out"
check "ui reports device" "device=ABC123" "$out"

out=$(env VERIFY_DRY_RUN=1 ANDROID_SERIAL=XYZ "$VERIFY" ui 2>&1)
check "ANDROID_SERIAL selects device" ":app:connectedDebugAndroidTest" "$out"

out=$(run release)
for task in :app:verifyNoTestFixturesInRelease :app:assembleRelease :app:assembleInternal :app:bundleRelease :app:lintRelease ktlintCheck; do
    check "release runs $task" "$task" "$out"
done

out=$(run focused :core:test --tests '*AdSpan*')
check "focused passes tasks through" "':core:test' '--tests' '*AdSpan*'" "$out"
check "focused is filtered" "filtered=1" "$out"
check_not "focused adds no tier tasks" "unitTests" "$out"

out=$(run unit --tests '*Foo*')
check "extra args on a tier mark filtered" "filtered=1" "$out"

if run focused >/dev/null; then
    echo "FAIL — focused without tasks must fail" >&2; FAIL=1
else
    echo "ok — focused without tasks fails"
fi
if run bogus-tier-name --device >/dev/null; then
    echo "FAIL — --device without serial must fail" >&2; FAIL=1
else
    echo "ok — --device without serial fails"
fi

[ "$FAIL" -eq 0 ] && echo "verify-android tier tests: all passed"
exit "$FAIL"
