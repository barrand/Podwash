#!/bin/sh
# PodWash Android verification — the sanctioned way to run the Android suites.
# Counterpart of scripts/verify.sh (iOS). PowerShell twin: scripts/verify-android.ps1.
#
# Usage:
#   scripts/verify-android.sh [TIER] [--device SERIAL] [extra Gradle args...]
#
# Tiers (default: unit; VERIFY_ANDROID_TIER also selects one):
#   focused  only the Gradle tasks/filters you pass, e.g.
#              scripts/verify-android.sh focused :core:test --tests '*AdSpan*'
#            → Implemented, never Done (filtered=1).
#   unit     every module's JVM tests (root `unitTests`: testDebugUnitTest for
#            Android modules incl. Robolectric/Compose JVM tests, `test` for
#            Kotlin JVM modules). The fast gate for every change.
#   ui       :app JVM UI tests (Robolectric/Compose); with --device SERIAL (or
#            ANDROID_SERIAL) also :app:connectedDebugAndroidTest on that device.
#   release  fixture-leak guard, assembleRelease, assembleInternal,
#            bundleRelease, lintRelease, ktlintCheck.
#
# Environment:
#   VERIFY_ALLOW_SKIPS=1   tolerate skipped tests (never for a Done gate)
#   VERIFY_DRY_RUN=1       print the resolved Gradle argv and exit 0
#   ANDROID_SERIAL=…       device for the ui tier (same as --device)
#
# Output: build/test-results/android-verify-<stamp>-<pid>/ with gradle.log,
# copied JUnit XML, report.md; build/test-results/android-latest.json and a
# copy-pastable "VERIFY RESULT" line. Exits nonzero on build or test failure,
# and on skipped tests unless VERIFY_ALLOW_SKIPS=1.

set -eu

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$REPO_ROOT"

TIER=${VERIFY_ANDROID_TIER:-unit}
case "${1:-}" in
    focused|unit|ui|release) TIER=$1; shift ;;
esac

DEVICE=${ANDROID_SERIAL:-}
EXTRA=""
while [ $# -gt 0 ]; do
    case "$1" in
        --device)
            [ $# -ge 2 ] || { echo "verify-android.sh: --device needs a serial" >&2; exit 2; }
            DEVICE=$2; shift 2 ;;
        --device=*) DEVICE=${1#--device=}; shift ;;
        *)
            # Keep each argument intact (quotes are re-added for the argv).
            EXTRA="$EXTRA '$(printf '%s' "$1" | sed "s/'/'\\\\''/g")'"
            shift ;;
    esac
done

FILTERED=0
case "$TIER" in
    focused)
        if [ -z "$EXTRA" ]; then
            echo "verify-android.sh: focused tier needs Gradle tasks, e.g. :core:test --tests '*Foo*'" >&2
            exit 2
        fi
        TASKS=""
        FILTERED=1
        ;;
    unit)
        TASKS="unitTests"
        ;;
    ui)
        TASKS=":app:testDebugUnitTest"
        if [ -n "$DEVICE" ]; then
            TASKS="$TASKS :app:connectedDebugAndroidTest"
        fi
        ;;
    release)
        TASKS=":app:verifyNoTestFixturesInRelease :app:assembleRelease :app:assembleInternal :app:bundleRelease :app:lintRelease ktlintCheck"
        ;;
    *)
        echo "verify-android.sh: unknown tier '$TIER' (focused|unit|ui|release)" >&2
        exit 2
        ;;
esac
[ "$TIER" = "focused" ] || [ -z "$EXTRA" ] || FILTERED=1

case "$(uname -s 2>/dev/null)" in
    MINGW*|MSYS*|CYGWIN*) GRADLEW="android/gradlew.bat" ;;
    *) GRADLEW="sh android/gradlew" ;;
esac
BUILD_DIR="build"
RESULTS_DIR="$BUILD_DIR/test-results"
STAMP=$(date +%Y%m%d-%H%M%S)
RUN_ID="android-verify-$STAMP-$$"
RUN_DIR="$RESULTS_DIR/$RUN_ID"
# The run id is a Test task input, so tests execute (and report) every run.
GRADLE_ARGS="-p android --console=plain --continue -Ppodwash.verifyRunId=$RUN_ID $TASKS$EXTRA"

echo "verify-android.sh: tier=$TIER filtered=$FILTERED device=${DEVICE:-none}"
if [ "${VERIFY_DRY_RUN:-0}" = "1" ]; then
    echo "verify-android.sh: DRY_RUN argv: $GRADLEW $GRADLE_ARGS"
    echo "VERIFY RESULT: exit=0 total=0 passed=0 failed=0 skipped=0 filtered=$FILTERED tier=$TIER platform=android class=tests elapsed_s=0"
    exit 0
fi

# --------------------------------------------------------------------- lock --
LOCK_DIR="$BUILD_DIR/.verify-android.lock"
mkdir -p "$RUN_DIR"
waited=0
until mkdir "$LOCK_DIR" 2>/dev/null; do
    [ "$waited" -eq 0 ] && echo "verify-android.sh: another run holds $LOCK_DIR; waiting..."
    waited=$((waited + 2))
    if [ "$waited" -ge 1800 ]; then
        echo "verify-android.sh: timed out after 30 min waiting for lock" >&2
        exit 1
    fi
    sleep 2
done
trap 'rmdir "$LOCK_DIR" 2>/dev/null || true' EXIT INT TERM

MARKER="$RUN_DIR/.started"
: > "$MARKER"
# Make sure the marker is strictly older than any report this run writes.
sleep 1
T0=$(date +%s)
echo "verify-android.sh: RUN $RUN_ID → $RUN_DIR"
echo "verify-android.sh: $GRADLEW $GRADLE_ARGS"

set +e
if [ -n "$DEVICE" ]; then export ANDROID_SERIAL="$DEVICE"; fi
eval "$GRADLEW $GRADLE_ARGS" > "$RUN_DIR/gradle.log" 2>&1
GRADLE_EXIT=$?
set -e
ELAPSED=$(( $(date +%s) - T0 ))
grep -E "^> Task .*(FAILED)|FAILURE:|BUILD (SUCCESSFUL|FAILED)|^e: |tests completed" "$RUN_DIR/gradle.log" | tail -n 40 || true

# ------------------------------------------------------------------- counts --
mkdir -p "$RUN_DIR/junit"
TOTAL=0; FAILED=0; SKIPPED=0
REPORTS=$(find android -path '*/build/*test-results/*' -name 'TEST-*.xml' -newer "$MARKER" 2>/dev/null || true)
for report in $REPORTS; do
    module=$(printf '%s' "$report" | cut -d/ -f2)
    cp "$report" "$RUN_DIR/junit/$module-$(basename "$report")"
    # First <testsuite ...> tag carries the counts.
    line=$(grep -m1 -o '<testsuite [^>]*>' "$report" || true)
    attr() { printf '%s' "$line" | sed -n "s/.* $1=\"\([0-9]*\)\".*/\1/p"; }
    t=$(attr tests); f=$(attr failures); e=$(attr errors); s=$(attr skipped)
    TOTAL=$((TOTAL + ${t:-0}))
    FAILED=$((FAILED + ${f:-0} + ${e:-0}))
    SKIPPED=$((SKIPPED + ${s:-0}))
done
PASSED=$((TOTAL - FAILED - SKIPPED))

FINAL_EXIT=$GRADLE_EXIT
if [ "$SKIPPED" -gt 0 ]; then
    if [ "${VERIFY_ALLOW_SKIPS:-0}" = "1" ]; then
        echo "verify-android.sh: WARNING: $SKIPPED skipped test(s) allowed by VERIFY_ALLOW_SKIPS=1"
    else
        echo "verify-android.sh: FAIL: $SKIPPED skipped test(s); mapped tests must run, not skip" >&2
        [ "$FINAL_EXIT" -eq 0 ] && FINAL_EXIT=1
    fi
fi
if [ "$TIER" != "release" ] && [ "$FINAL_EXIT" -eq 0 ] && [ "$TOTAL" -eq 0 ]; then
    echo "verify-android.sh: FAIL: no tests ran (stale or missing test reports)" >&2
    FINAL_EXIT=1
fi
CLASS="tests"
if [ "$FINAL_EXIT" -ne 0 ] && [ "$FAILED" -eq 0 ]; then
    CLASS="build"
fi

echo ""
echo "============ ANDROID VERIFY SUMMARY ============"
echo "  executed: $TOTAL   passed: $PASSED   failed: $FAILED   SKIPPED: $SKIPPED"
echo "  tier: $TIER   gradle exit: $GRADLE_EXIT   elapsed_s: $ELAPSED"
[ "$FILTERED" -eq 1 ] && echo "  NOTE: filtered run; a Done gate needs the unfiltered unit tier green."
echo "  log: $RUN_DIR/gradle.log"
echo "================================================"
RESULT="exit=$FINAL_EXIT total=$TOTAL passed=$PASSED failed=$FAILED skipped=$SKIPPED filtered=$FILTERED tier=$TIER platform=android class=$CLASS elapsed_s=$ELAPSED"
echo "VERIFY RESULT: $RESULT"

GIT_SHA=$(git rev-parse --short=12 HEAD 2>/dev/null || echo unknown)
printf '{"run_id":"%s","exit":%s,"total":%s,"passed":%s,"failed":%s,"skipped":%s,"filtered":%s,"tier":"%s","platform":"android","class":"%s","elapsed_s":%s,"git_sha":"%s","device":"%s","log":"%s"}\n' \
    "$RUN_ID" "$FINAL_EXIT" "$TOTAL" "$PASSED" "$FAILED" "$SKIPPED" "$FILTERED" "$TIER" "$CLASS" "$ELAPSED" "$GIT_SHA" "$DEVICE" "$RUN_DIR/gradle.log" \
    > "$RUN_DIR/result.json"
cp "$RUN_DIR/result.json" "$RESULTS_DIR/android-latest.json"
{
    echo "# PodWash Android verification"
    echo
    echo "- Run: \`$RUN_ID\` at \`$GIT_SHA\`"
    echo "- Result: \`$RESULT\`"
    echo "- Gradle: \`$GRADLEW $GRADLE_ARGS\`"
    echo "- Log: \`$RUN_DIR/gradle.log\`; JUnit XML: \`$RUN_DIR/junit/\`"
} > "$RUN_DIR/report.md"
cp "$RUN_DIR/report.md" "$RESULTS_DIR/android-latest.md"
rm -f "$MARKER"

exit "$FINAL_EXIT"
