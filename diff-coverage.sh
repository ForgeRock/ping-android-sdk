#!/usr/bin/env bash
#
# Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
#
# This software may be modified and distributed under the terms
# of the MIT license. See the LICENSE file for details.
#

# Coverage of the lines YOU changed (diff coverage), using JaCoCo reports and diff-cover.
# SDKS-5548 / PLAT-68. Settings (base branch, source roots, threshold) live in pyproject.toml.
#
# Usage:
#   ./diff-coverage.sh                run the unit tests of the changed modules, then check them
#   ./diff-coverage.sh --all          run the unit tests of every module
#   ./diff-coverage.sh --no-tests     reuse existing reports (<module>/build/coverage-report/)
#   ./diff-coverage.sh --base <ref>   compare against <ref> instead of compare_branch
#   ./diff-coverage.sh --committed-only   ignore staged, unstaged and untracked changes
#   ./diff-coverage.sh --report-dir D     also write diff-coverage.md / .html into D
#   ./diff-coverage.sh --ci           CI mode = --no-tests --committed-only (reports come from
#                                     the unit-test job; BASE_SHA / BASE_REPO select the base)
#
# Exit codes: 0 = at or above the threshold (or nothing to check), 1 = below it or a changed
# module has no coverage report, 2 = setup problem (tool missing, base not found, ...).
# Needs diff-cover (pinned in .github/diff-cover/requirements.txt):
#   pipx install diff-cover==10.6.0     or     python3 -m pip install --user diff-cover==10.6.0

set -euo pipefail

CONFIG="pyproject.toml"
REQUIREMENTS=".github/diff-cover/requirements.txt"
REPORT_FILE="testDebugUnitTest-test-coverage.xml" # written by testDebugUnitTestCoverage
JACOCO_MARKER="com.pingidentity.convention.jacoco"
SOURCE_ROOTS="src/main/kotlin src/main/java"
ZERO_SHA="0000000000000000000000000000000000000000"

BASE="${BASE_SHA:-}"
BASE_REPO="${BASE_REPO:-}"
RUN_TESTS=1
ALL=0
COMMITTED_ONLY=0
REPORT_DIR=""

usage() {
  sed -n '/^# Coverage of the lines/,/^#   pipx install/p' "$0" | sed 's/^# \{0,1\}//'
}

die() {
  echo "diff-coverage: $*" >&2
  exit 2
}

while [ $# -gt 0 ]; do
  case "$1" in
    --all) ALL=1 ;;
    --no-tests) RUN_TESTS=0 ;;
    --committed-only) COMMITTED_ONLY=1 ;;
    --ci) RUN_TESTS=0; COMMITTED_ONLY=1 ;;
    --base) shift; [ $# -gt 0 ] || die "--base needs a value"; BASE="$1" ;;
    --report-dir) shift; [ $# -gt 0 ] || die "--report-dir needs a value"; REPORT_DIR="$1" ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown option '$1' (try --help)" ;;
  esac
  shift
done

cd "$(git rev-parse --show-toplevel)"
[ -f "$CONFIG" ] || die "$CONFIG not found in $(pwd) (a branch that predates SDKS-5548? merge the base branch into it)"

# --- the tool ------------------------------------------------------------------------------
if ! command -v diff-cover >/dev/null 2>&1; then
  die "diff-cover is not installed. Install it once with:
    pipx install diff-cover==10.6.0
  or: python3 -m pip install --user diff-cover==10.6.0   (Python 3.9+; add ~/.local/bin to PATH)"
fi
PINNED="$(sed -n 's/^diff-cover==//p' "$REQUIREMENTS" 2>/dev/null | head -1 || true)"
INSTALLED="$(diff-cover --version 2>/dev/null | awk '{print $2}' || true)"
if [ -n "$PINNED" ] && [ "$INSTALLED" != "$PINNED" ]; then
  echo "diff-coverage: warning: diff-cover $INSTALLED is installed, $PINNED is pinned; output may differ." >&2
fi

# --- modules that produce JaCoCo reports -----------------------------------------------------
MODULES="$(grep -rl --include=build.gradle.kts "$JACOCO_MARKER" \
  --exclude-dir=build --exclude-dir=build-logic --exclude-dir=.git --exclude-dir=.gradle \
  --exclude-dir=node_modules . | sed 's#^\./##; s#/build\.gradle\.kts$##' | sort)"
[ -n "$MODULES" ] || die "no module applies $JACOCO_MARKER; nothing to measure"

# diff-cover silently reports "no lines with coverage information" (exit 0) when a source root is
# missing from pyproject.toml. Refuse to run instead, so the gate cannot pass by accident.
UNLISTED=""
for m in $MODULES; do
  for root in $SOURCE_ROOTS; do
    if [ -d "$m/$root" ] && ! grep -q "\"$m/$root\"" "$CONFIG"; then
      UNLISTED="$UNLISTED
  $m/$root"
    fi
  done
done
STALE=""
for r in $(grep -o '"[^"]*/src/main/[a-z]*"' "$CONFIG" | tr -d '"'); do
  [ -d "$r" ] || STALE="$STALE
  $r"
done
if [ -n "$UNLISTED$STALE" ]; then
  [ -z "$UNLISTED" ] || echo "diff-coverage: source roots of coverage-enabled modules missing from $CONFIG (src_roots):$UNLISTED" >&2
  [ -z "$STALE" ] || echo "diff-coverage: src_roots in $CONFIG that do not exist:$STALE" >&2
  die "fix src_roots in $CONFIG first"
fi

# --- the base of the diff ----------------------------------------------------------------------
[ "$BASE" != "$ZERO_SHA" ] || BASE=""
if [ -z "$BASE" ]; then
  BASE="$(sed -n 's/^compare_branch *= *"\(.*\)".*/\1/p' "$CONFIG" | head -1)"
  [ -n "$BASE" ] || die "no base: pass --base <ref> or set compare_branch in $CONFIG"
  # Local runs: refresh the base branch so the diff is not against a stale copy.
  if [ "$COMMITTED_ONLY" -eq 0 ]; then
    case "$BASE" in
      origin/*) git fetch --no-tags --quiet origin "${BASE#origin/}" \
                  || echo "diff-coverage: warning: could not fetch $BASE, using the local copy" >&2 ;;
    esac
  fi
fi
if ! git cat-file -e "$BASE^{commit}" 2>/dev/null; then
  if [ -n "$BASE_REPO" ]; then
    git fetch --no-tags --quiet "https://github.com/${BASE_REPO}.git" "$BASE" || true
  else
    case "$BASE" in origin/*) git fetch --no-tags --quiet origin "${BASE#origin/}" || true ;; esac
  fi
  git cat-file -e "$BASE^{commit}" 2>/dev/null || die "base '$BASE' not found (try: git fetch origin)"
fi
git merge-base "$BASE" HEAD >/dev/null 2>&1 \
  || die "no merge base between '$BASE' and HEAD. In CI this means a shallow checkout: use fetch-depth: 0."

# --- which coverage-enabled modules did the change touch? --------------------------------------
CHANGED_FILES="$(
  git diff --name-only "$BASE"...HEAD
  if [ "$COMMITTED_ONLY" -eq 0 ]; then
    git diff --name-only HEAD
    git ls-files --others --exclude-standard
  fi
)"
CHANGED_FILES="$(printf '%s\n' "$CHANGED_FILES" | sort -u)"

CHANGED_MODULES=""
while IFS= read -r f; do
  case "$f" in *.kt|*.java) ;; *) continue ;; esac
  for m in $MODULES; do
    case "$f" in
      "$m"/src/main/kotlin/*|"$m"/src/main/java/*)
        case " $CHANGED_MODULES " in *" $m "*) ;; *) CHANGED_MODULES="$CHANGED_MODULES $m" ;; esac
        break ;;
    esac
  done
done <<EOF
$CHANGED_FILES
EOF
CHANGED_MODULES="${CHANGED_MODULES# }"

write_report_note() {
  [ -z "$REPORT_DIR" ] || { mkdir -p "$REPORT_DIR"; printf '%s\n' "$1" > "$REPORT_DIR/diff-coverage.md"; }
}

if [ -z "$CHANGED_MODULES" ]; then
  echo "Diff coverage: no changed Kotlin/Java sources in coverage-enabled modules ($BASE...HEAD). Nothing to check."
  write_report_note "No changed Kotlin/Java sources in coverage-enabled modules. Nothing to check."
  exit 0
fi
echo "Diff coverage: base $BASE; changed modules: $CHANGED_MODULES"

# --- unit tests + coverage reports --------------------------------------------------------------
if [ "$RUN_TESTS" -eq 1 ]; then
  TEST_MODULES="$CHANGED_MODULES"
  [ "$ALL" -eq 0 ] || TEST_MODULES="$MODULES"
  # A report left over from an earlier run would be measured against code that has since changed.
  for m in $TEST_MODULES; do rm -f "$m/build/coverage-report/$REPORT_FILE"; done
  if [ "$ALL" -eq 1 ]; then
    TASKS=(testDebugUnitTestCoverage)
  else
    TASKS=()
    for m in $CHANGED_MODULES; do TASKS+=(":${m//\//:}:testDebugUnitTestCoverage"); done
  fi
  echo "Running: ./gradlew ${TASKS[*]} --continue"
  ./gradlew "${TASKS[@]}" --continue || {
    rc=$?
    echo "diff-coverage: unit tests failed (gradle exit $rc); coverage was not evaluated." >&2
    echo "  (:recognize is only part of the build when cloudsmithTokenRecognize is set in gradle.properties)" >&2
    exit "$rc"
  }
fi

REPORTS=()
NO_REPORT=""
for m in $CHANGED_MODULES; do
  r="$m/build/coverage-report/$REPORT_FILE"
  if [ -s "$r" ]; then REPORTS+=("$r"); else NO_REPORT="$NO_REPORT $m"; fi
done
NO_REPORT="${NO_REPORT# }"

# --- diff-cover ------------------------------------------------------------------------------------
ARGS=(-c "$CONFIG" --compare-branch "$BASE")
if [ "$COMMITTED_ONLY" -eq 1 ]; then ARGS+=(--ignore-staged --ignore-unstaged); else ARGS+=(--include-untracked); fi
if [ -n "$REPORT_DIR" ]; then
  mkdir -p "$REPORT_DIR"
  ARGS+=(--format "markdown:$REPORT_DIR/diff-coverage.md,html:$REPORT_DIR/diff-coverage.html,json:$REPORT_DIR/diff-coverage.json")
fi

RC=0
if [ "${#REPORTS[@]}" -gt 0 ]; then
  diff-cover "${REPORTS[@]}" "${ARGS[@]}" || RC=$?
fi

# A changed module with no report has no measurable lines at all: diff-cover would pass it silently.
# Its changed lines were not exercised by any unit test, so count that as below the threshold.
if [ -n "$NO_REPORT" ]; then
  MSG="No unit-test coverage report for: $NO_REPORT. Their changed lines are not covered by any unit test (does the module have unit tests?)."
  echo "" >&2
  echo "diff-coverage: FAILURE. $MSG" >&2
  if [ -n "$REPORT_DIR" ]; then
    mkdir -p "$REPORT_DIR"
    printf '\n**Not covered:** %s\n' "$MSG" >> "$REPORT_DIR/diff-coverage.md"
  fi
  RC=1
fi

exit "$RC"
