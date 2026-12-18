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
# replacement key or the rewrite's log line, when an archive has no dex file,
# or when the sources no longer hold those marks (then this check needs them
# named anew).
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
direct="$root/android-shared/src/androidMain/kotlin/org/siloserver/silo/common/direct"
receiver="$root/android-shared/src/androidMain/kotlin/org/siloserver/silo/common/player/debug/PlaybackDebugReceiver.kt"

die() { echo "check-release-debug-switch: $*" >&2; exit 1; }

command_name='directUnreachable'
log_line='an API host key no host has'
key="$(grep -o 'nodekey:[0-9a-f]\{64\}' "$direct/DirectUnreachable.kt" | sort -u)"
[ "$(printf '%s\n' "$key" | grep -c .)" = 1 ] || die "DirectUnreachable.kt no longer holds exactly one replacement key"
grep -q "\"$command_name\"" "$receiver" || die "PlaybackDebugReceiver no longer names the $command_name command"
grep -q "$log_line" "$direct/SiloDirectCoordinator.kt" || die "SiloDirectCoordinator no longer logs \"$log_line\""

# Prints the marks found in the dex files of archive $1; returns 2 when it has none.
marks_in() {
  local archive=$1 entries entry mark found=""
  entries="$(unzip -Z1 "$archive" | grep -E '(^|/)classes[0-9]*\.dex$' || true)"
  [ -n "$entries" ] || return 2
  while IFS= read -r entry; do
    for mark in "$command_name" "$key" "$log_line"; do
      # Counted, not grep -q: a grep that stops at its first match ends unzip early, and with
      # pipefail that reads as "not found".
      if [ "$(unzip -p "$archive" "$entry" | grep -a -F -c -- "$mark" || true)" != 0 ]; then found="$found $entry:\"$mark\""; fi
    done
  done <<< "$entries"
  printf '%s' "$found"
}

check() {
  local archive=$1 found
  [ -f "$archive" ] || die "not found: $archive"
  found="$(marks_in "$archive")" || die "no dex file in $archive"
  [ -z "$found" ] || die "the debug-only switch is in $archive:$found"
  echo "check-release-debug-switch: $archive holds nothing of the debug switch"
}

self_test() {
  local tmp
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN
  mkdir -p "$tmp/clean/base/dex" "$tmp/marked/base/dex" "$tmp/empty"
  printf 'dex\n035\0capability handed over\0' > "$tmp/clean/base/dex/classes.dex"
  # The mark first and megabytes of lines after it, as in a real dex file: the search must read past a match.
  { printf 'dex\n035\0%s\0\n' "$key"; seq 1 1000000; } > "$tmp/marked/base/dex/classes2.dex"
  printf 'x' > "$tmp/empty/resources.pb"
  local name
  for name in clean marked empty; do (cd "$tmp/$name" && zip -q -r "$tmp/$name.aab" .); done
  [ -z "$(marks_in "$tmp/clean.aab")" ] || die "self-test: a clean archive was reported"
  [ -n "$(marks_in "$tmp/marked.aab")" ] || die "self-test: a marked archive passed"
  if marks_in "$tmp/empty.aab" >/dev/null; then die "self-test: an archive with no dex file passed"; fi
  echo "check-release-debug-switch: self-test passed"
}

[ $# -gt 0 ] || die "usage: $0 <release .aab or .apk>... | --self-test"
if [ "$1" = --self-test ]; then self_test; exit 0; fi
for archive in "$@"; do check "$archive"; done
