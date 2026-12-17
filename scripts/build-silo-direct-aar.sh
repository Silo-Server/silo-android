#!/usr/bin/env bash
#
# build-silo-direct-aar.sh — Build the Silo Direct Android bundle into a local
# Maven folder.
#
# Output: build/silo-direct/repo/org/siloserver/direct-android/<version>/
#         direct-android-<version>.{aar,pom,module}
#
# Why this script exists:
#   Silo Direct (https://github.com/Silo-Server/silo-direct) has no release, so
#   there is no published artifact to resolve. Until there is one, Gradle
#   resolves org.siloserver:direct-android from the folder this script writes:
#   the siloDirectMavenRepo property in gradle.properties names it. The folder
#   is gitignored, and nothing built here is checked in.
#
# Build design:
#   * The pin lives in gradle/libs.versions.toml. `silo-direct` is the version
#     Gradle asks for and `silo-direct-commit` is the silo-direct commit that
#     version is built from. This script reads both from there.
#   * The source is always a fresh clone at that commit. Pass a local
#     silo-direct checkout to clone from it instead of GitHub; the checkout is
#     only read, and its uncommitted changes are not built.
#   * The bundle builds itself. This script runs its scripts/build-aar.sh,
#     which binds the Go library with gomobile for arm64-v8a, armeabi-v7a and
#     x86_64 and publishes the AAR, POM and Gradle module file.
#   * The build is made repeatable from outside the bundle. Go records the
#     paths it builds from, so the script sets GOFLAGS=-trimpath, which leaves
#     only the source directory in libgojni.so, and clones into a fixed
#     directory so that path is the same on every machine. It also pins the Go
#     toolchain to the one the bundle's go.mod names and clears the variables
#     that would swap in other sources (SHUNPIKE_DIR, GOWORK).
#   * The Maven folder is replaced only by a build whose AAR and module file
#     match gradle/verification-metadata.xml. Any other build stays in the
#     work directory and the script exits 3, because Gradle would refuse it.
#     --force installs it anyway, for changing the pin.
#
# Required env:
#   ANDROID_HOME — Android SDK that holds the NDK the bundle pins
#                  (silodirect.ndkVersion in its android/gradle.properties).
#   Go and JDK 21 on PATH.
#
# Optional env:
#   JAVA_HOME               — the JDK to use instead of the one on PATH.
#   SILO_DIRECT_BUILD_ROOT  — where the clone and the build go; defaults to
#                             /tmp/silo-direct-aar. The clone's path is in
#                             the library, so a build made anywhere else does
#                             not match the pinned checksums.
#   SILO_DIRECT_MAVEN_DIR   — the Maven folder to fill; defaults to
#                             build/silo-direct/repo, which is also the
#                             default of siloDirectMavenRepo.
#
# Usage:
#   bash scripts/build-silo-direct-aar.sh [--force] [SILO_DIRECT_CHECKOUT_OR_URL]
#
# See scripts/README-silo-direct-aar.md for prereqs and for swapping in a
# release.

set -euo pipefail

# ---------------------------------------------------------------------------
# Config
# ---------------------------------------------------------------------------

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
CATALOG="$REPO_ROOT/gradle/libs.versions.toml"
VERIFICATION="$REPO_ROOT/gradle/verification-metadata.xml"
FORCE=0
if [[ "${1:-}" == "--force" ]]; then
    FORCE=1
    shift
fi
SOURCE=${1:-https://github.com/Silo-Server/silo-direct.git}
MAVEN_DIR=${SILO_DIRECT_MAVEN_DIR:-$REPO_ROOT/build/silo-direct/repo}
BUILD_ROOT=${SILO_DIRECT_BUILD_ROOT:-/tmp/silo-direct-aar}
ABIS=(arm64-v8a armeabi-v7a x86_64)

# ---------------------------------------------------------------------------
# Logging helpers
# ---------------------------------------------------------------------------

log() { printf "\n\033[1;34m[build-silo-direct-aar]\033[0m %s\n" "$*"; }
die() { printf "\n\033[1;31m[build-silo-direct-aar] ERROR:\033[0m %s\n" "$*" >&2; exit 1; }

# The value of `<key> = "<value>"` in the version catalog.
catalog_value() {
    sed -n "s/^$1 = \"\([^\"]*\)\".*/\1/p" "$CATALOG"
}

# The SHA-256 that gradle/verification-metadata.xml pins for an artifact name.
pinned_sha256() {
    awk -v artifact="<artifact name=\"$1\">" '
        index($0, artifact) { found = 1; next }
        found && match($0, /sha256 value="[0-9a-f]+"/) {
            print substr($0, RSTART + 14, RLENGTH - 15)
            exit
        }
    ' "$VERIFICATION"
}

# ---------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------

log "Preflight"

(($# <= 1)) || die "usage: $0 [--force] [SILO_DIRECT_CHECKOUT_OR_URL]"

VERSION=$(catalog_value silo-direct)
COMMIT=$(catalog_value silo-direct-commit)
[[ "$COMMIT" =~ ^[0-9a-f]{40}$ ]] \
    || die "silo-direct-commit in $CATALOG must be a full 40-character commit. Got: '$COMMIT'"
# A local build's version names its commit, so bumping one line without the
# other fails here instead of building a version Gradle does not ask for.
[[ "$VERSION" == *-"${COMMIT:0:7}" ]] \
    || die "silo-direct version '$VERSION' does not end in -${COMMIT:0:7}, the start of silo-direct-commit."

[[ -n "${ANDROID_HOME:-}" ]] || die "ANDROID_HOME is not set. Export ANDROID_HOME pointing to the Android SDK."
[[ -d "$ANDROID_HOME" ]]      || die "ANDROID_HOME ($ANDROID_HOME) does not exist."

if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
for bin in git go javac javap unzip shasum; do
    command -v "$bin" >/dev/null || die "Required tool not on PATH: $bin"
done

log "  Version:  $VERSION"
log "  Commit:   $COMMIT"
log "  Source:   $SOURCE"
# One directory per commit, so two pins never share a clone. The path ends up
# in the library, which is why it is fixed and not under this checkout.
WORKDIR="$BUILD_ROOT/$COMMIT"
log "  Workdir:  $WORKDIR"
log "  Output:   $MAVEN_DIR"

# ---------------------------------------------------------------------------
# Clone silo-direct at the pinned commit
# ---------------------------------------------------------------------------

SRC="$WORKDIR/src"
OUT="$WORKDIR/out"

log "Cloning silo-direct at $COMMIT"
# The default build root is in a directory other users can write to. Only a
# directory this user owns, and no symlink, is cleared and built in.
mkdir -p "$BUILD_ROOT"
[[ -O "$BUILD_ROOT" && ! -L "$BUILD_ROOT" ]] \
    || die "$BUILD_ROOT is a symlink or belongs to another user. Remove it or set SILO_DIRECT_BUILD_ROOT."
chmod 700 "$BUILD_ROOT"
rm -rf "$WORKDIR"
mkdir -p "$WORKDIR"
git clone --quiet --no-checkout -- "$SOURCE" "$SRC"
git -C "$SRC" cat-file -e "$COMMIT^{commit}" 2>/dev/null \
    || die "Commit $COMMIT is not in $SOURCE."
git -C "$SRC" checkout --quiet --detach "$COMMIT"

[[ -x "$SRC/scripts/build-aar.sh" ]] \
    || die "Bundle build script missing at $SRC/scripts/build-aar.sh — silo-direct layout changed?"

# ---------------------------------------------------------------------------
# Build the AAR and its Maven folder with the bundle's own script
# ---------------------------------------------------------------------------

# What goes into the library must come from the pinned commit and from
# nothing in the caller's shell. SHUNPIKE_DIR is the bundle's own override for
# its Kotlin glue, and a go.work file above the clone would replace Go modules.
unset SHUNPIKE_DIR
export GOWORK=off
export GOFLAGS=-trimpath
GO_VERSION=$(sed -n 's/^go \([0-9][0-9.]*\)$/\1/p' "$SRC/go.mod")
[[ -n "$GO_VERSION" ]] || die "Could not read the Go version from $SRC/go.mod"
export GOTOOLCHAIN="go$GO_VERSION"

log "  Go:       $(cd "$SRC" && go version)"
log "  Java:     $(javac -version 2>&1)"
log "  NDK:      $(sed -n 's/^silodirect\.ndkVersion=//p' "$SRC/android/gradle.properties")"

log "Running the bundle's scripts/build-aar.sh (three Go cross-compiles, then Gradle; several minutes on a cold Go build cache)"
# From the clone's own path as typed, not a resolved one: on macOS /tmp is a
# symlink, and the path Go records has to be the same as on Linux.
(cd "$SRC" && ./scripts/build-aar.sh "$OUT" "$VERSION")

ARTIFACT_DIR="org/siloserver/direct-android/$VERSION"
ARTIFACT="direct-android-$VERSION"
for extension in aar pom module; do
    [[ -f "$OUT/repo/$ARTIFACT_DIR/$ARTIFACT.$extension" ]] \
        || die "Bundle build did not produce $ARTIFACT_DIR/$ARTIFACT.$extension"
done
aar_listing=$(unzip -l "$OUT/repo/$ARTIFACT_DIR/$ARTIFACT.aar")
for abi in "${ABIS[@]}"; do
    grep -q "jni/$abi/libgojni.so" <<<"$aar_listing" \
        || die "AAR is missing jni/$abi/libgojni.so"
done

# ---------------------------------------------------------------------------
# Check the build against the pinned checksums, then install it
# ---------------------------------------------------------------------------

log "Build complete."
printf "\n"
mismatched=0
# Gradle verifies the AAR and the module file. It checks the POM only when
# the module file is absent, so the POM has no pinned checksum.
for extension in aar module; do
    file="$OUT/repo/$ARTIFACT_DIR/$ARTIFACT.$extension"
    size=$(stat -f '%z' "$file" 2>/dev/null || stat -c '%s' "$file")
    actual=$(shasum -a 256 "$file" | awk '{print $1}')
    pinned=$(pinned_sha256 "$ARTIFACT.$extension")
    if [[ "$actual" == "$pinned" ]]; then
        verdict="matches gradle/verification-metadata.xml"
    else
        verdict="DIFFERS from gradle/verification-metadata.xml (${pinned:-no entry})"
        mismatched=1
    fi
    printf "  %-7s %10s bytes  sha256 %s\n          %s\n" ".$extension" "$size" "$actual" "$verdict"
done
printf "\n"

if ((mismatched && !FORCE)); then
    cat <<EOF
This build is not the one gradle/verification-metadata.xml pins, so Gradle
would refuse it. It was left in:

  $OUT/repo

and $MAVEN_DIR was not changed.

A different Go, JDK or NDK than scripts/README-silo-direct-aar.md lists, or a
SILO_DIRECT_BUILD_ROOT other than the default, changes the bytes. To install
this build anyway, as when changing the pinned commit, run again with --force
and follow "Changing the pinned commit" in that README.

EOF
    exit 3
fi

# Stage beside the destination, then swap, so a failed copy never leaves the
# Maven folder empty.
mkdir -p "$(dirname "$MAVEN_DIR")"
STAGED="$MAVEN_DIR.new.$$"
rm -rf "$STAGED"
cp -R "$OUT/repo" "$STAGED"
rm -rf "$MAVEN_DIR"
mv "$STAGED" "$MAVEN_DIR"

printf "  Maven folder: %s\n\n" "$MAVEN_DIR"
if ((mismatched)); then
    cat <<'EOF'
Installed with --force. Gradle will refuse this build until
gradle/verification-metadata.xml pins its checksums. See "Changing the pinned
commit" in scripts/README-silo-direct-aar.md.

EOF
fi
