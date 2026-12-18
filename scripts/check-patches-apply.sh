#!/usr/bin/env bash
#
# Do the Android adaptations in patches/ still apply to upstream VS Code?
#
# The pinned commit is already covered: build-vscode-oss.sh applies every patch
# and set -e fails the build when one stops fitting. What nothing covered is the
# question this answers, which is about a version nobody has built yet: when the
# next bump happens, how much of patches/ survives it.
#
# Without this, the answer arrives all at once, in the middle of a bump, months
# after the upstream change that caused it. docs/08-RISK_MATRIX.md budgets five
# to ten days a month for exactly that, and lists "CI job that attempts to apply
# patches to latest VS Code" as its own mitigation.
#
# Applied cumulatively and in order, the way the build does it, rather than
# checked one at a time against a pristine tree. That is not a stylistic choice:
# two patches touch src/vs/server/node/remoteExtensionHostAgentServer.ts, so an
# independent --check would judge the second against source the first was
# supposed to have changed.
#
# Keeps going after a failure, because stopping there left every later patch
# unjudged: against 1.148.0 it reported "4 of 50 applied" and said nothing about
# the other 45, in a job that had been red nine Mondays running. `git apply` is all
# or nothing for one patch, so a patch that fails changes nothing, and any later
# patch is tried against a tree that lacks it. Each unapplied patch's touched files
# are recorded so later patches on disjoint files are still judged on their own,
# while patches overlapping an earlier unapplied file are flagged as consequential.
# What each outcome then means:
#
#   applied      the patch applied. Counted as applied also after a failure; it
#                went onto a tree without the failed patch, which the summary says.
#   failed       a patch that did not apply and touches no file from an earlier
#                unapplied patch. Every earlier patch touching its files ran on
#                the tree, so this is an independent failure the run can vouch for.
#   not judged   a patch that did not apply and shares at least one file with an
#                earlier unapplied patch. It may fail because that patch's changes
#                are missing, so it is reported as such and not counted as an
#                independent failure. Rebase the earlier failure and run again to
#                learn whether it was one.
#
# Keep both independent failures and later unapplied patches in
# patch-drift-expected.txt. Clear the file when updating the pin. An empty file
# means every patch must apply.
#
# Usage:
#   scripts/check-patches-apply.sh              # newest stable upstream tag
#   scripts/check-patches-apply.sh 1.134.0      # a specific tag
#   scripts/check-patches-apply.sh --check-expected  # offline, for lint
#
# UPSTREAM and PATCHES name another repository and patch directory, which is how the
# fixtures in test-maintenance-scripts.py run it without a network. PATCHES is the
# name build-vscode-oss.sh reads for the same directory.
#
# Exit codes: 0 no new drift, 1 an unlisted patch did not apply or a patch premise
# is gone (check-editcontext-sync.py, check-patch-premises.py), 2 the check could not run.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
PATCHES="${PATCHES:-$ROOT_DIR/patches}"
UPSTREAM="${UPSTREAM:-https://github.com/microsoft/vscode.git}"

fail() { echo "$*" >&2; exit 2; }

[ -d "$PATCHES" ] || fail "no patches directory at $PATCHES"
# `|| true` is load-bearing under `set -o pipefail`: with no match the glob is
# passed through literally, `ls` exits non-zero, and the whole assignment fails,
# so `set -e` aborts here with no output at all and an exit code this file
# documents as "a patch failed". Measured, before the `|| true` was added.
patch_count=$(ls -1 "$PATCHES"/*.patch 2>/dev/null | wc -l | tr -d ' ') || true
# An empty patches directory would otherwise make this report success while
# checking nothing, which is the failure mode this whole file exists to prevent
# elsewhere.
[ "${patch_count:-0}" -gt 0 ] || fail "no *.patch files in $PATCHES; nothing to check"

expected="$SCRIPT_DIR/patch-drift-expected.txt"
[ -f "$expected" ] && [ ! -L "$expected" ] || fail "missing or invalid $expected"
# Read the file once so the names used below are exactly the ones checked here.
# Space delimiters are unambiguous because only patch basenames are allowed.
names=$(cat "$expected") || fail "cannot read $expected"
known=" "
while IFS= read -r name; do
    [ -n "$name" ] || continue
    [[ $name =~ ^[0-9]{4}-[a-zA-Z0-9._-]+\.patch$ ]] || fail "$expected: invalid patch name: $name"
    [ -f "$PATCHES/$name" ] && [ ! -L "$PATCHES/$name" ] || fail "$expected: missing patch: $name"
    [[ $known != *" $name "* ]] || fail "$expected: duplicate patch: $name"
    known+="$name "
done <<< "$names"

if [ "$#" -eq 1 ] && [ "$1" = --check-expected ]; then
    echo "All names in $expected match existing patches."
    exit 0
fi
[ "${1:-}" != -- ] || shift
[ "$#" -le 1 ] || fail "expected at most one upstream tag"
TAG="${1:-}"
if [ -z "$TAG" ]; then
    echo "Resolving the newest stable tag from $UPSTREAM"
    TAG=$(git ls-remote --tags --refs "$UPSTREAM" \
        | awk '{print $2}' | sed 's|refs/tags/||' \
        | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' \
        | sort -V | tail -1) || fail "could not resolve the newest upstream tag"
    [ -n "$TAG" ] || fail "could not resolve any upstream tag; refusing to report success"
fi
case "$TAG" in
    *[!0-9.]*) fail "refusing a tag that is not plain digits and dots: $TAG" ;;
esac

PINNED=$(cat "$ROOT_DIR/VSCODE_VERSION") || fail "cannot read VSCODE_VERSION"
echo "  pinned  : $PINNED"
echo "  checking: $TAG"
echo "  patches : $patch_count"
if [ "$TAG" = "$PINNED" ]; then
    echo
    echo "Upstream has not moved past the pin. The build already asserts these apply"
    echo "to it, so there is nothing here this run can add."
    exit 0
fi

# Every step below is guarded with `fail`, which exits 2, and that is the whole
# point of guarding them. Left bare, `set -e` ends the script with the failing
# command's own status, which for git and mktemp is 1, and 1 is the code this
# file's header assigns to "a patch failed". A runner out of temp space, or with
# no network to reach github.com, would then report the one thing it had proved
# nothing about: that the Android adaptations no longer apply upstream. The
# distinction is the reason the workflow can be read at a glance, and it is worth
# nothing if only some of the ways to fail respect it.
SRC=$(mktemp -d) || fail "could not create a work directory"
trap 'rm -rf "$SRC"' EXIT

echo
echo "Fetching $TAG (shallow)"
git -C "$SRC" init -q || fail "could not init a git repository in $SRC"
git -C "$SRC" remote add origin "$UPSTREAM" || fail "could not add the upstream remote"
git -C "$SRC" fetch -q --depth 1 origin "refs/tags/$TAG" || fail "could not fetch tag $TAG"
git -C "$SRC" checkout -q FETCH_HEAD || fail "could not check out $TAG"
head=$(git -C "$SRC" rev-parse --short HEAD) || fail "could not resolve the fetched commit"
echo "  HEAD    : $head"

# Applying is not the whole question for 0022: it applies to 1.140.0, where the
# synchronous update its copy depends on is deferred. Asked of upstream's source
# before any patch, so a patch that stops applying first cannot hide it.
echo
premise=0
python3 "$SCRIPT_DIR/check-editcontext-sync.py" "$SRC" || premise=$?
[ "$premise" -le 1 ] || fail "check-editcontext-sync.py could not run (exit $premise)"
premises_status=0
python3 "$SCRIPT_DIR/check-patch-premises.py" "$SRC" "$PATCHES/premises.tsv" || premises_status=$?
[ "$premises_status" -le 1 ] || fail "check-patch-premises.py could not run (exit $premises_status)"

echo
echo "Applying"
applied=0
applied_after=0
first_failure=""
failed_first=0
not_judged=0
new_drift=()
: > "$SRC/.failed-files"
for patch in "$PATCHES"/*.patch; do
    name=${patch##*/}
    if git -C "$SRC" apply --verbose "$patch" >"$SRC/.apply.log" 2>&1; then
        applied=$((applied + 1))
        [ -z "$first_failure" ] || applied_after=$((applied_after + 1))
        echo "  ok      $name"
        continue
    else
        status=$?
        if [ "$status" -ne 1 ]; then
            cat "$SRC/.apply.log" >&2
            fail "git could not apply $name (exit $status)"
        fi
    fi
    if [[ $known != *" $name "* ]]; then
        new_drift+=("$name")
    fi
    numstat_files=$(git -C "$SRC" apply --numstat "$patch" | cut -f3-) || fail "could not inspect files touched by $name"
    rename_copy_files=$(sed -n 's/^rename from //p; s/^copy from //p' "$patch") || fail "could not inspect renamed or copied files in $name"
    touched_files=$(printf '%s\n%s\n' "$numstat_files" "$rename_copy_files")
    depends_on_failure=false
    while IFS= read -r path; do
        [ -n "$path" ] || continue
        if grep -Fqx -- "$path" "$SRC/.failed-files"; then
            depends_on_failure=true
            break
        fi
    done <<< "$touched_files"
    while IFS= read -r path; do
        [ -n "$path" ] || continue
        if ! grep -Fqx -- "$path" "$SRC/.failed-files"; then
            printf '%s\n' "$path" >> "$SRC/.failed-files"
        fi
    done <<< "$touched_files"
    if [ "$depends_on_failure" = true ]; then
        not_judged=$((not_judged + 1))
        echo "  NOT APPLIED  $name (not applied after an earlier failure, may be a consequence)"
        # One line of git's reason is enough here (the last error names the file); an
        # independent failure carries the whole of it.
        awk '/^error:/ { last = $0 } END { if (last != "") print "    " last }' "$SRC/.apply.log"
    else
        [ -n "$first_failure" ] || first_failure="$name"
        failed_first=$((failed_first + 1))
        echo "  FAILED  $name"
        echo
        sed 's/^/    /' "$SRC/.apply.log"
        echo
    fi
done

# The marker line below is what patch-drift.yml cuts the job summary at, so that the
# verdict comes first and the log after it. Keep the two in step.
echo
echo "=== Summary ==="
echo "  upstream tag          $TAG (pinned $PINNED)"
echo "  first failure         ${first_failure:-none}"
echo "  applied               $applied of $patch_count ($applied_after after the first failure, onto a tree without it)"
echo "  failed, first order   $failed_first"
echo "  not judged            $not_judged (not applied after an earlier failure, may be a consequence)"
echo "  new drift             ${#new_drift[@]}"
if [ "${#new_drift[@]}" -gt 0 ]; then
    printf '  new                   %s\n' "${new_drift[@]}"
fi
if [ "$premise" -ne 0 ]; then
    echo "  0022 premise          does not hold on $TAG; see the start of this output"
fi
if [ "$premises_status" -ne 0 ]; then
    echo "  patch premises        one or more rows in premises.tsv failed on $TAG; see the start of this output"
fi

echo
if [ "$failed_first" -ne 0 ]; then
    echo "The pin is still $PINNED. Before bumping to $TAG, rebase $first_failure first."
    if [ "$failed_first" -gt 1 ]; then
        echo "The other $((failed_first - 1)) patch(es) marked FAILED also failed on their own files."
    fi
    if [ "$not_judged" -ne 0 ]; then
        echo "The $not_judged patch(es) marked NOT APPLIED share a file with an earlier failure and may only be a consequence:"
        echo "rebase the earlier failure(s) and run this again to learn which of them fail for their own sake."
    fi
else
    echo "All $applied patches apply cleanly to $TAG."
fi
[ "${#new_drift[@]}" -eq 0 ] || exit 1
[ "$premise" -eq 0 ] || exit "$premise"
exit "$premises_status"
