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
#   * The source is always a fresh clone at that commit, under the work
#     directory. Pass a local silo-direct checkout to clone from it instead of
#     GitHub; the checkout is only read, and its uncommitted changes are not
#     built.
#   * The bundle builds itself. This script runs its scripts/build-aar.sh,
#     which binds the Go library with gomobile for arm64-v8a, armeabi-v7a and
#     x86_64 and publishes the AAR, POM and Gradle module file.
#   * A failed build leaves the previous Maven folder in place.
#   * The build is not reproducible: libgojni.so embeds the build's paths, so
#     every run produces a different AAR. The script reports whether the AAR
#     and module file match the checksums in gradle/verification-metadata.xml.
#
# Required env:
#   ANDROID_HOME — Android SDK that holds the NDK the bundle pins
#                  (silodirect.ndkVersion in its android/gradle.properties).
#   Go and JDK 21 on PATH. The bundle's go.mod names the Go toolchain it
#   needs, and Go downloads that toolchain unless GOTOOLCHAIN=local forbids it.
#
# Optional env:
#   JAVA_HOME    — the JDK to use instead of the one on PATH.
#   WORKDIR      — scratch dir for the clone and the build; defaults to
#                  build/silo-direct/work.
#
# Usage:
#   bash scripts/build-silo-direct-aar.sh [SILO_DIRECT_CHECKOUT_OR_URL]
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
SOURCE=${1:-https://github.com/Silo-Server/silo-direct.git}
MAVEN_DIR="$REPO_ROOT/build/silo-direct/repo"
WORKDIR=${WORKDIR:-$REPO_ROOT/build/silo-direct/work}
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

(($# <= 1)) || die "usage: $0 [SILO_DIRECT_CHECKOUT_OR_URL]"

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
log "  Workdir:  $WORKDIR"
log "  Output:   $MAVEN_DIR"

# ---------------------------------------------------------------------------
# Clone silo-direct at the pinned commit
# ---------------------------------------------------------------------------

SRC="$WORKDIR/src"
OUT="$WORKDIR/out"

log "Cloning silo-direct at $COMMIT"
rm -rf "$SRC" "$OUT"
mkdir -p "$WORKDIR"
git clone --quiet --no-checkout "$SOURCE" "$SRC"
git -C "$SRC" cat-file -e "$COMMIT^{commit}" 2>/dev/null \
    || die "Commit $COMMIT is not in $SOURCE."
git -C "$SRC" checkout --quiet --detach "$COMMIT"

[[ -x "$SRC/scripts/build-aar.sh" ]] \
    || die "Bundle build script missing at $SRC/scripts/build-aar.sh — silo-direct layout changed?"

log "  Go:       $(cd "$SRC" && go version)"
log "  Java:     $(javac -version 2>&1)"
log "  NDK:      $(sed -n 's/^silodirect\.ndkVersion=//p' "$SRC/android/gradle.properties")"

# ---------------------------------------------------------------------------
# Build the AAR and its Maven folder with the bundle's own script
# ---------------------------------------------------------------------------

log "Running the bundle's scripts/build-aar.sh (three Go cross-compiles, then Gradle; several minutes on a cold Go build cache)"
"$SRC/scripts/build-aar.sh" "$OUT" "$VERSION"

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
# Replace the Maven folder + report SHA-256
# ---------------------------------------------------------------------------

rm -rf "$MAVEN_DIR"
mkdir -p "$(dirname "$MAVEN_DIR")"
cp -R "$OUT/repo" "$MAVEN_DIR"

log "Build complete."
printf "\n"
printf "  Maven folder: %s\n" "$MAVEN_DIR"
mismatched=0
# Gradle verifies the AAR and the module file. It reads the POM only to find
# the module file and never checks it, so the POM has no pinned checksum.
for extension in aar module; do
    file="$MAVEN_DIR/$ARTIFACT_DIR/$ARTIFACT.$extension"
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

if ((mismatched)); then
    cat <<'EOF'
Gradle will reject this build: its checksums are not the ones
gradle/verification-metadata.xml pins. That is expected, because the
bundle's build is not reproducible. See scripts/README-silo-direct-aar.md
"Checksums" for the next step.

EOF
fi
