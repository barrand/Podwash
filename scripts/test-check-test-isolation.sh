#!/bin/sh
# Tests for scripts/check-test-isolation.sh (no Xcode).
#
# Usage: scripts/test-check-test-isolation.sh

set -eu

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CHECK="$REPO_ROOT/scripts/check-test-isolation.sh"

PASS=0
FAIL=0

assert_exit() {
    want=$1
    shift
    set +e
    out=$(PODWASH_REPO_ROOT="$WORK" "$@" 2>&1)
    got=$?
    set -e
    if [ "$got" -eq "$want" ]; then
        PASS=$((PASS + 1))
        echo "PASS: $* → exit $got"
    else
        FAIL=$((FAIL + 1))
        echo "FAIL: $* → exit $got (want $want)" >&2
        echo "$out" >&2
    fi
}

WORK=$(mktemp -d "${TMPDIR:-/tmp}/check-test-isolation.XXXXXX")
trap 'rm -rf "$WORK"' EXIT INT TERM

cd "$WORK"
git init -q
git config user.email "test@example.com"
git config user.name "Test"
# Avoid depending on global defaultBranch.
git checkout -q -b main

mkdir -p PodWash/PodWash PodWash/PodWashTests docs
echo "app" > PodWash/PodWash/App.swift
echo "test" > PodWash/PodWashTests/AppTests.swift
echo "doc" > docs/note.md
git add .
git commit -q -m "seed"

# Mixed commit must fail.
echo "app2" > PodWash/PodWash/App.swift
echo "test2" > PodWash/PodWashTests/AppTests.swift
git add .
git commit -q -m "mixed bad"
assert_exit 1 "$CHECK" HEAD

# Reset to seed and make app-only commit — must pass.
git reset -q --hard HEAD~1
echo "app3" > PodWash/PodWash/App.swift
git add PodWash/PodWash/App.swift
git commit -q -m "app only"
assert_exit 0 "$CHECK" HEAD

# Test-only commit — must pass.
echo "test3" > PodWash/PodWashTests/AppTests.swift
git add PodWash/PodWashTests/AppTests.swift
git commit -q -m "test only"
assert_exit 0 "$CHECK" HEAD

# Docs + app — must pass (docs are neutral).
echo "doc2" > docs/note.md
echo "app4" > PodWash/PodWash/App.swift
git add docs/note.md PodWash/PodWash/App.swift
git commit -q -m "docs and app"
assert_exit 0 "$CHECK" HEAD

# Range with a mixed commit — must fail.
echo "app5" > PodWash/PodWash/App.swift
echo "test5" > PodWash/PodWashTests/AppTests.swift
git add .
git commit -q -m "mixed in range"
BASE=$(git rev-parse HEAD~3)
assert_exit 1 "$CHECK" "${BASE}..HEAD"

# Staged mixed — must fail.
git reset -q --hard HEAD~1
echo "app6" > PodWash/PodWash/App.swift
echo "test6" > PodWash/PodWashTests/AppTests.swift
git add .
assert_exit 1 "$CHECK" --staged
git reset -q --hard HEAD

# ------------------------------------------------------------------ Android --
mkdir -p android/core/src/main/kotlin android/core/src/test/kotlin \
    android/app/src/main/java android/app/src/debug/java \
    android/app/src/androidTest/java android/app/src/testDebug/java
echo "core" > android/core/src/main/kotlin/Core.kt
echo "coretest" > android/core/src/test/kotlin/CoreTest.kt
echo "app" > android/app/src/main/java/Main.kt
echo "debug" > android/app/src/debug/java/Debug.kt
echo "itest" > android/app/src/androidTest/java/ITest.kt
echo "vtest" > android/app/src/testDebug/java/VTest.kt
echo "rules" > android/app/proguard-rules.pro
git add android
git commit -q -m "android seed"

# Android main + Android unit test in one commit — must fail.
echo "core2" > android/core/src/main/kotlin/Core.kt
echo "coretest2" > android/core/src/test/kotlin/CoreTest.kt
git add android
git commit -q -m "android mixed"
assert_exit 1 "$CHECK" HEAD
git reset -q --hard HEAD~1

# Android debug source set counts as app; androidTest counts as test.
echo "debug2" > android/app/src/debug/java/Debug.kt
echo "itest2" > android/app/src/androidTest/java/ITest.kt
git add android
git commit -q -m "android debug + instrumented"
assert_exit 1 "$CHECK" HEAD
git reset -q --hard HEAD~1

# Variant unit-test source sets (src/testDebug) count as test.
echo "app2" > android/app/src/main/java/Main.kt
echo "vtest2" > android/app/src/testDebug/java/VTest.kt
git add android
git commit -q -m "android variant test mixed"
assert_exit 1 "$CHECK" HEAD
git reset -q --hard HEAD~1

# Cross-platform mix (iOS app + Android test) — must fail.
echo "app7" > PodWash/PodWash/App.swift
echo "coretest3" > android/core/src/test/kotlin/CoreTest.kt
git add .
git commit -q -m "ios app android test"
assert_exit 1 "$CHECK" HEAD
git reset -q --hard HEAD~1

# Android main + build files (neutral) — must pass.
echo "core3" > android/core/src/main/kotlin/Core.kt
echo "rules2" > android/app/proguard-rules.pro
git add android
git commit -q -m "android main and build"
assert_exit 0 "$CHECK" HEAD

# Android test only — must pass.
echo "coretest4" > android/core/src/test/kotlin/CoreTest.kt
git add android
git commit -q -m "android test only"
assert_exit 0 "$CHECK" HEAD

# Allowlisted pre-enforcement commit — a mixed commit listed by SHA passes,
# in single-ref and range modes; an unlisted mixed commit still fails.
echo "core5" > android/core/src/main/kotlin/Core.kt
echo "coretest5" > android/core/src/test/kotlin/CoreTest.kt
git add android
git commit -q -m "legacy mixed"
LEGACY=$(git rev-parse HEAD)
mkdir -p scripts
printf '# comment line\n%s legacy mixed\n' "$LEGACY" > scripts/test-isolation-allowlist.txt
assert_exit 0 "$CHECK" HEAD
assert_exit 0 "$CHECK" "${LEGACY}~1..${LEGACY}"
git add scripts/test-isolation-allowlist.txt
git commit -q -m "allowlist"
echo "core6" > android/core/src/main/kotlin/Core.kt
echo "coretest6" > android/core/src/test/kotlin/CoreTest.kt
git add android
git commit -q -m "new mixed"
assert_exit 1 "$CHECK" "${LEGACY}~1..HEAD"

echo ""
echo "check-test-isolation tests: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
