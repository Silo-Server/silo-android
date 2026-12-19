#!/usr/bin/env bash
# check-release-debug-switch: a release bundle or APK holds nothing of the
# debug-only switch that keeps the Silo Direct path from coming up
# (PlaybackDebugReceiver's directUnreachable command, DirectUnreachable.kt).
# The switch is kept out of release builds by BuildConfig.DEBUG and R8 alone,
# so a call outside a debug branch or a broad keep rule would bring it back
# without any test noticing. This looks in the built output.
#
#   scripts/check-release-debug-switch.sh <release .aab or .apk>...
#   scripts/check-release-debug-switch.sh --self-test
#
# Fails when a dex file of an archive contains the command's name, the
# replacement key or the rewrite's log line, when an archive has no dex file
# or one that cannot be read whole, or when the sources no longer hold those
# marks (then this check needs them named anew).
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
direct="$root/android-shared/src/androidMain/kotlin/org/siloserver/silo/common/direct"
receiver="$root/android-shared/src/androidMain/kotlin/org/siloserver/silo/common/player/debug/PlaybackDebugReceiver.kt"

die() { echo "check-release-debug-switch: $*" >&2; exit 1; }

command_name='directUnreachable'
log_line='an API host key no host has'
key="$(grep -o 'nodekey:[0-9a-f]\{64\}' "$direct/DirectUnreachable.kt" | sort -u || true)"
[ "$(printf '%s\n' "$key" | grep -c .)" = 1 ] || die "DirectUnreachable.kt no longer holds exactly one replacement key"
grep -q "\"$command_name\"" "$receiver" || die "PlaybackDebugReceiver no longer names the $command_name command"
grep -q "$log_line" "$direct/SiloDirectCoordinator.kt" || die "SiloDirectCoordinator no longer logs \"$log_line\""

# Prints the marks found in the dex files of archive $1. Returns 2 when it has no
# dex file and 3 when one could not be read whole: an entry that did not extract
# cleanly proves nothing.
marks_in() {
  local archive=$1 entries entry mark found="" dex
  entries="$(unzip -Z1 "$archive" | grep -E '(^|/)classes[0-9]*\.dex$' || true)"
  [ -n "$entries" ] || return 2
  dex="$(mktemp)"
  while IFS= read -r entry; do
    if ! unzip -p "$archive" "$entry" > "$dex" 2>/dev/null; then rm -f "$dex"; return 3; fi
    for mark in "$command_name" "$key" "$log_line"; do
      if grep -a -F -q -- "$mark" "$dex"; then found="$found $entry:\"$mark\""; fi
    done
  done <<< "$entries"
  rm -f "$dex"
  printf '%s' "$found"
}

check() {
  local archive=$1 found
  [ -f "$archive" ] || die "not found: $archive"
  local status=0
  found="$(marks_in "$archive")" || status=$?
  [ "$status" != 2 ] || die "no dex file in $archive"
  [ "$status" = 0 ] || die "a dex file in $archive could not be read"
  [ -z "$found" ] || die "the debug-only switch is in $archive:$found"
  echo "check-release-debug-switch: $archive holds nothing of the debug switch"
}

self_test() {
  local tmp name mark n=0
  tmp="$(mktemp -d)"
  # On every way out: a failed case ends the script from inside this function.
  trap "rm -rf '$tmp'" EXIT
  mkdir -p "$tmp/clean/base/dex" "$tmp/empty"
  printf 'dex\n035\0capability handed over\0' > "$tmp/clean/base/dex/classes.dex"
  printf 'x' > "$tmp/empty/resources.pb"
  for name in clean empty; do (cd "$tmp/$name" && zip -q -r "$tmp/$name.aab" .); done
  [ -z "$(marks_in "$tmp/clean.aab")" ] || die "self-test: a clean archive was reported"
  if marks_in "$tmp/empty.aab" >/dev/null; then die "self-test: an archive with no dex file passed"; fi
  ( check "$tmp/clean.aab" ) >/dev/null 2>&1 || die "self-test: the check failed a clean archive"
  if ( check "$tmp/empty.aab" ) >/dev/null 2>&1; then die "self-test: the check passed an archive with no dex file"; fi

  # Each mark on its own, first in the file with megabytes of lines after it, as in a
  # real dex file: the search must look for every mark and read past a match.
  for mark in "$command_name" "$key" "$log_line"; do
    n=$((n + 1))
    mkdir -p "$tmp/marked$n/base/dex"
    { printf 'dex\n035\0%s\0\n' "$mark"; seq 1 1000000; } > "$tmp/marked$n/base/dex/classes2.dex"
    (cd "$tmp/marked$n" && zip -q -r "$tmp/marked$n.aab" .)
    [ -n "$(marks_in "$tmp/marked$n.aab")" ] || die "self-test: an archive holding \"$mark\" passed"
    if ( check "$tmp/marked$n.aab" ) >/dev/null 2>&1; then die "self-test: the check passed an archive holding \"$mark\""; fi
  done

  # A dex entry whose bytes no longer match its checksum: the mark is gone from it, and so is the proof.
  mkdir -p "$tmp/stored/base/dex"
  printf 'dex\n035\0%s\0\n' "$key" > "$tmp/stored/base/dex/classes.dex"
  (cd "$tmp/stored" && zip -q -0 -r "$tmp/damaged.aab" .)
  LC_ALL=C perl -pi -e 's/nodekey:[0-9a-f]{64}/"x" x 72/e' "$tmp/damaged.aab"
  if marks_in "$tmp/damaged.aab" >/dev/null; then die "self-test: an archive with an unreadable dex file passed"; fi
  if ( check "$tmp/damaged.aab" ) >/dev/null 2>&1; then die "self-test: the check passed an archive with an unreadable dex file"; fi
  echo "check-release-debug-switch: self-test passed"
}

[ $# -gt 0 ] || die "usage: $0 <release .aab or .apk>... | --self-test"
if [ "$1" = --self-test ]; then self_test; exit 0; fi
for archive in "$@"; do check "$archive"; done
