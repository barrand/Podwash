#!/bin/sh
# PodWash test-isolation check — anti-cheat gate for the dark factory.
#
# Fails if a commit (or the working tree) changes BOTH production app sources
# and test sources in the same change set. Agents must not bend tests while
# implementing, or implement while rewriting tests.
#
# Usage:
#   scripts/check-test-isolation.sh              # check HEAD commit
#   scripts/check-test-isolation.sh --staged      # check index (pre-commit)
#   scripts/check-test-isolation.sh --working     # check unstaged + staged + untracked
#   scripts/check-test-isolation.sh <sha>         # check one commit
#   scripts/check-test-isolation.sh <base>..<tip> # check every commit in range (CI)
#
# Neutral paths (docs, scripts, xcodeproj, Gradle build files, proguard rules,
# manifests outside src/) may appear with either side. App and test classes are
# mutually exclusive within one commit / change set, across both platforms:
#   app:  PodWash/PodWash/
#         android/<module>/src/{main,debug,internal,release}/
#   test: PodWash/{PodWashTests,PodWashUITests,PodWashSlowTests}/
#         android/<module>/src/{test,androidTest}*/  (incl. testDebug, androidTestDebug…)
#
# Commits that predate enforcement can be listed by full SHA in
# scripts/test-isolation-allowlist.txt (one per line; text after the SHA and
# lines starting with # are ignored). Never add new commits there.

set -eu

# Allow tests / alternate checkouts to override (default: repo containing this script).
if [ -n "${PODWASH_REPO_ROOT:-}" ]; then
    REPO_ROOT=$PODWASH_REPO_ROOT
else
    REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
fi
cd "$REPO_ROOT"

is_app() {
    case "$1" in
        PodWash/PodWash/*) return 0 ;;
        android/*/src/main/*|android/*/src/debug/*|android/*/src/internal/*|android/*/src/release/*) return 0 ;;
        *) return 1 ;;
    esac
}

is_test() {
    case "$1" in
        PodWash/PodWashTests/*|PodWash/PodWashUITests/*|PodWash/PodWashSlowTests/*) return 0 ;;
        android/*/src/test/*|android/*/src/test[A-Z]*/*) return 0 ;;
        android/*/src/androidTest/*|android/*/src/androidTest[A-Z]*/*) return 0 ;;
        *) return 1 ;;
    esac
}

ALLOWLIST="scripts/test-isolation-allowlist.txt"

is_allowlisted() {
    [ -f "$ALLOWLIST" ] || return 1
    full=$(git rev-parse --verify "$1^{commit}" 2>/dev/null) || return 1
    # First field of each non-comment line is a full commit SHA.
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            ''|'#'*) continue ;;
        esac
        set -- $line
        [ "$1" = "$full" ] && return 0
    done < "$ALLOWLIST"
    return 1
}

check_commit() {
    sha=$1
    SHORT=$(git rev-parse --short "$sha")
    SUBJ=$(git log -1 --format=%s "$sha")
    if is_allowlisted "$sha"; then
        echo "check-test-isolation: OK — commit $SHORT ($SUBJ) allowlisted (pre-enforcement)"
        return 0
    fi
    PATHS=$(git diff-tree --no-commit-id --name-only -r "$sha")
    check_paths "commit $SHORT ($SUBJ)" "$PATHS"
}

fail_mixed() {
    label=$1
    echo "check-test-isolation: FAIL — $label touches BOTH app and tests" >&2
    echo "  App and tests must land in separate commits (slice-NN: test spec vs slice-NN: implement)." >&2
    echo "  This blocks the common cheat of editing tests to make implementation pass." >&2
    exit 1
}

check_paths() {
    label=$1
    paths=$2
    has_app=0
    has_test=0
    # Use a here-doc so the loop is not in a pipe subshell (flags must stick).
    while IFS= read -r path || [ -n "$path" ]; do
        [ -z "$path" ] && continue
        if is_app "$path"; then has_app=1; fi
        if is_test "$path"; then has_test=1; fi
    done <<EOF
$paths
EOF
    if [ "$has_app" -eq 1 ] && [ "$has_test" -eq 1 ]; then
        fail_mixed "$label"
    fi
    shown=
    [ "$has_app" -eq 1 ] && shown="${shown} app"
    [ "$has_test" -eq 1 ] && shown="${shown} test"
    echo "check-test-isolation: OK — $label (classes:${shown:- none})"
}

MODE=${1:-HEAD}

case "$MODE" in
    --staged)
        PATHS=$(git diff --cached --name-only --diff-filter=ACDMR)
        check_paths "staged changes" "$PATHS"
        ;;
    --working)
        PATHS=$(
            {
                git diff --name-only --diff-filter=ACDMR
                git diff --cached --name-only --diff-filter=ACDMR
                git ls-files --others --exclude-standard
            } | sort -u
        )
        check_paths "working tree" "$PATHS"
        ;;
    *..*)
        # Range: check each commit individually (merge commits skipped if empty tree diff)
        BASE=${MODE%%..*}
        TIP=${MODE#*..}
        [ -z "$BASE" ] && BASE=HEAD
        [ -z "$TIP" ] && TIP=HEAD
        COMMITS=$(git rev-list --reverse "${BASE}..${TIP}")
        if [ -z "$COMMITS" ]; then
            echo "check-test-isolation: OK — empty range ${BASE}..${TIP}"
            exit 0
        fi
        # No pipe: a failing check_paths must exit this script (set -e).
        for sha in $COMMITS; do
            check_commit "$sha"
        done
        ;;
    *)
        # Single ref (default HEAD) or explicit SHA
        REF=$MODE
        if [ "$REF" = "HEAD" ] || git rev-parse --verify "$REF" >/dev/null 2>&1; then
            check_commit "$REF"
        else
            echo "check-test-isolation: unknown mode or ref: $MODE" >&2
            echo "Usage: $0 [--staged|--working|HEAD|<sha>|<base>..<tip>]" >&2
            exit 2
        fi
        ;;
esac
