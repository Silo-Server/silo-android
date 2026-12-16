# Building the Silo Direct bundle (`org.siloserver:direct-android`)

Both apps package the Silo Direct Android bundle: `SiloDirectClient`, a Kotlin
class over a Go library (`libgojni.so`). `android-shared` depends on it by
Maven coordinates. No AAR is checked in.

[Silo Direct](https://github.com/Silo-Server/silo-direct) has no release yet,
so there is nothing published to resolve. Until there is,
`scripts/build-silo-direct-aar.sh` builds the bundle from a pinned commit into a
local Maven folder, and Gradle resolves it from there.

You only need to run this script when:

- You build the apps on a machine that has no copy of the pinned build.
- You change the pinned commit in
  [gradle/libs.versions.toml](../gradle/libs.versions.toml).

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
relative to the repository root. To use a folder somewhere else, pass
`-PsiloDirectMavenRepo=/path/to/repo`, or export
`ORG_GRADLE_PROJECT_siloDirectMavenRepo=/path/to/repo` so every checkout on the
machine uses it.

---

## Prerequisites

| Tool | Version | Install |
|------|---------|---------|
| Go | Any release that can download the toolchain silo-direct's `go.mod` names (**1.27.5** at the pinned commit) | Homebrew: `brew install go` |
| Android NDK | The one silo-direct's `android/gradle.properties` names (**`30.0.16248370`** at the pinned commit) | `sdkmanager --install "ndk;30.0.16248370"` |
| Java | **JDK 21** | Homebrew: `brew install openjdk@21` |
| silo-direct source | The pinned commit | Cloned by the script |
| `git`, `unzip`, `shasum` | any recent | System tools |
| Build time | **Several minutes** the first time, **about 20 seconds** after | The first run compiles the Go module graph for three ABIs |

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
commit under `build/silo-direct/work`, so uncommitted changes are not built.

On completion the script prints:

```
  Maven folder: /path/to/build/silo-direct/repo
  .aar      16576539 bytes  sha256 <hex digest>
          DIFFERS from gradle/verification-metadata.xml (<pinned digest>)
  .module       2691 bytes  sha256 <hex digest>
          DIFFERS from gradle/verification-metadata.xml (<pinned digest>)
```

`DIFFERS` is the normal result. See "Checksums".

The AAR holds one `libgojni.so` per ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`),
about 14 to 16 MB each, linked for 16 KB pages.

---

## Checksums

Gradle verifies the bundle's AAR and module file against
`gradle/verification-metadata.xml`, like every other dependency. It reads the
POM only to find the module file and does not verify it, so the POM has no
entry.

**The checksums there are provisional.** They belong to one local build of the
pinned commit, and their `origin` attribute says so. A silo-direct release
replaces them.

**The bundle's build is not reproducible.** `libgojni.so` embeds the absolute
paths of the source checkout, the Go module cache and gomobile's temporary
directory, which has a random name. Every run of this script produces a
different AAR, and Gradle rejects any build but the pinned one:

```
Dependency verification failed for configuration ':android-shared:...'
  - direct-android-<version>.aar (org.siloserver:direct-android:<version>) from repository SiloDirect
```

So after running the script, do one of these:

- **Use the pinned build.** Point `siloDirectMavenRepo` at a folder that holds
  it. Nothing publishes that build: it exists only where it was built and
  where someone copied it.
- **Trust your own build locally.** Run
  `./gradlew resolveAndLockAll --write-verification-metadata sha256`. Gradle
  adds your build's checksums as `also-trust` lines next to the pinned ones.
  Do not commit that change.

---

## Changing the pinned commit

1. Set `silo-direct-commit` in `gradle/libs.versions.toml` to the full commit,
   and `silo-direct` to `0.0.0-` followed by its first seven characters. The
   script refuses a version that does not name its commit.
2. Run the script.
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
The folder holds a build other than the pinned one. See "Checksums".

**`FAIL build-android: NDK <version> is not installed`**
Install the NDK the message names with `sdkmanager`. The bundle pins its own
NDK, which is not the one the FFmpeg and Dolby Vision scripts use.
