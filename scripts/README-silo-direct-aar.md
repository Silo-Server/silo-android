# Building the Silo Direct bundle (`org.siloserver:direct-android`)

Both apps package the Silo Direct Android bundle: `SiloDirectClient`, a Kotlin
class over a Go library (`libgojni.so`). `android-shared` depends on it by
Maven coordinates. No AAR is checked in.

[Silo Direct](https://github.com/Silo-Server/silo-direct) has no release yet,
so there is nothing published to resolve. Until there is,
`scripts/build-silo-direct-aar.sh` builds the bundle from a pinned commit into a
local Maven folder, and Gradle resolves it from there.

Run this script once on a machine that builds the apps, and again when the
pinned commit in [gradle/libs.versions.toml](../gradle/libs.versions.toml)
changes. Continuous integration does not run it, so a branch with this
dependency cannot build there until silo-direct has a release (see "Swapping in
a release").

---

## How Gradle finds the bundle

| What | Where |
|------|-------|
| Version and source commit | `silo-direct` and `silo-direct-commit` in `gradle/libs.versions.toml` |
| Repository | `siloDirectMavenRepo` in `gradle.properties`, default `build/silo-direct/repo` |
| Repository scope | `settings.gradle.kts`: `exclusiveContent`, so `org.siloserver:direct-android` resolves only from there and nothing else does |
| Checksums | `org.siloserver` / `direct-android` in `gradle/verification-metadata.xml` |
| Locks | Every `gradle.lockfile` that lists `org.siloserver:direct-android` |

`siloDirectMavenRepo` takes a Maven repository URL or a folder, absolute or
relative to the repository root. To keep one folder for every checkout on a
machine, export `ORG_GRADLE_PROJECT_siloDirectMavenRepo=/path/to/repo` for
Gradle and `SILO_DIRECT_MAVEN_DIR=/path/to/repo` for this script, which
otherwise fills `build/silo-direct/repo`.

---

## Prerequisites

| Tool | Version | Install |
|------|---------|---------|
| Go | The version silo-direct's `go.mod` names (**1.27.5** at the pinned commit), or any release that can download it. The script sets `GOTOOLCHAIN` to that version. | Homebrew: `brew install go` |
| Android NDK | The one silo-direct's `android/gradle.properties` names (**`30.0.16248370`** at the pinned commit) | `sdkmanager --install "ndk;30.0.16248370"` |
| Java | **JDK 21** | Homebrew: `brew install openjdk@21` |
| silo-direct source | The pinned commit | Cloned by the script |
| `git`, `unzip`, `shasum` | any recent | System tools |
| Build time | **Several minutes** the first time, **under a minute** after | The first run compiles the Go module graph for three ABIs |

---

## Usage

From the repo root:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools

bash scripts/build-silo-direct-aar.sh
```

The script clones silo-direct from GitHub. To clone from a local checkout
instead, pass its path:

```sh
bash scripts/build-silo-direct-aar.sh ~/src/silo-direct
```

The script only reads that checkout. It builds a fresh clone of the pinned
commit under `/tmp/silo-direct-aar/<commit>`, so uncommitted changes are not
built. It clears `SHUNPIKE_DIR` and sets `GOWORK=off`, so nothing in your shell
replaces the bundle's sources.

On completion the script prints:

```
  .aar      16568344 bytes  sha256 <hex digest>
          matches gradle/verification-metadata.xml
  .module       2691 bytes  sha256 <hex digest>
          matches gradle/verification-metadata.xml

  Maven folder: /path/to/build/silo-direct/repo
```

When either line says `DIFFERS`, the script leaves the Maven folder as it was
and exits 3. See "Checksums".

The AAR holds one `libgojni.so` per ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`),
about 14 to 16 MB each, linked for 16 KB pages.

---

## Checksums

Gradle verifies the bundle's AAR and module file against
`gradle/verification-metadata.xml`, like every other dependency. It checks the
POM only when the module file is absent, so the POM has no entry.

**The checksums there are provisional.** They belong to this script's build of
the pinned commit, and their `origin` attribute says so. A silo-direct release
replaces them.

**The script makes the build repeatable; the bundle's own build is not.** Left
alone, `libgojni.so` records the absolute paths of the Go module cache, the
source checkout and gomobile's temporary directory, which has a random name, so
no two builds match. The script sets `GOFLAGS=-trimpath`, which leaves only the
source directory, and always clones into `/tmp/silo-direct-aar/<commit>/src`,
so that path is the same everywhere. Two runs on one macOS machine produce the
same AAR. Whether a Linux machine, another JDK or another machine produces the
same bytes has not been tested.

A build that does not match is left under `/tmp/silo-direct-aar/<commit>/out`,
and the Maven folder is not changed, because Gradle would reject it:

```
Dependency verification failed for configuration ':android-shared:...'
  - direct-android-<version>.aar (org.siloserver:direct-android:<version>) from repository SiloDirect
```

If your build differs, compare your Go, JDK and NDK with "Prerequisites", and
leave `SILO_DIRECT_BUILD_ROOT` unset. Do not add your own build's checksum to
`gradle/verification-metadata.xml`.

---

## Changing the pinned commit

1. Set `silo-direct-commit` in `gradle/libs.versions.toml` to the full commit,
   and `silo-direct` to `0.0.0-` followed by its first seven characters. The
   script refuses a version that does not name its commit.
2. Run the script with `--force`. The new commit's build matches no pinned
   checksum yet, and without `--force` the script would not install it.
3. Regenerate the locks and checksums:

   ```sh
   ./gradlew resolveAndLockAll --write-locks
   ./gradlew resolveAndLockAll --write-verification-metadata sha256
   ```

4. In `gradle/verification-metadata.xml`, delete the previous version's
   `direct-android` component and copy its `origin` text to the new
   checksums. Use the `origin` attribute, not an XML comment: Gradle deletes
   comments when it rewrites the file.
5. Update the commit in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

---

## Swapping in a release

When silo-direct publishes `org.siloserver:direct-android`:

1. `gradle/libs.versions.toml`: set `silo-direct` to the released version and
   delete the `silo-direct-commit` line.
2. `gradle.properties`: set `siloDirectMavenRepo` to the URL of the Maven
   repository that holds the release, for example
   `https://repo.maven.apache.org/maven2` for Maven Central.
3. Regenerate the locks and checksums with the two commands above, and delete
   the local build's `direct-android` component from
   `gradle/verification-metadata.xml`.
4. Delete this script and this README, and replace the Silo Direct section of
   `THIRD_PARTY_NOTICES.md` with the release's license and notices.

---

## Troubleshooting

**`Could not find org.siloserver:direct-android:<version>`**
The folder `siloDirectMavenRepo` names does not hold that version. Run the
script, or point the property at a folder that does.

**`Dependency verification failed ... from repository SiloDirect`**
The folder holds a build other than the pinned one. Run the script again
without `--force`. See "Checksums".

**The script exits 3 with `DIFFERS`**
Your build is not the pinned one, and the Maven folder was left alone. See
"Checksums".

**`packageRelease` fails with `OutOfMemoryError: Java heap space`**
Each APK now stores a 14 to 16 MB native library, and packaging the release
splits can exceed the 2 GB heap `gradle.properties` gives a local build. Pass
`-Dorg.gradle.jvmargs="-Xmx4g -Dfile.encoding=UTF-8"`, as the CI workflows do.

**`FAIL build-android: NDK <version> is not installed`**
Install the NDK the message names with `sdkmanager`. The bundle pins its own
NDK, which is not the one the FFmpeg and Dolby Vision scripts use.
