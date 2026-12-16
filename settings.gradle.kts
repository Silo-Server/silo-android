pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal {
            content {
                // The portal now serves a repackaged copy of this artifact whose
                // checksums differ from the pinned ones in
                // gradle/verification-metadata.xml; Maven Central serves the
                // pinned files. Only the plugin marker comes from the portal.
                excludeModule("org.jetbrains.compose", "compose-gradle-plugin")
            }
        }
    }
}

// Where org.siloserver:direct-android comes from: a Maven repository URL, or a
// folder (absolute, or relative to this directory). gradle.properties holds
// the default; -PsiloDirectMavenRepo=... overrides it.
val siloDirectMavenRepo = providers.gradleProperty("siloDirectMavenRepo").orNull?.takeIf { it.isNotBlank() }
    ?: error("siloDirectMavenRepo is not set. gradle.properties names its default; see scripts/README-silo-direct-aar.md.")
// A folder nothing has filled yet fails later with only "Could not find
// org.siloserver:direct-android", so say now what fills it.
if ("://" !in siloDirectMavenRepo && !file(siloDirectMavenRepo).resolve("org/siloserver/direct-android").isDirectory) {
    logger.warn(
        "The Silo Direct bundle is not in '$siloDirectMavenRepo' (siloDirectMavenRepo). " +
            "scripts/build-silo-direct-aar.sh builds it; see scripts/README-silo-direct-aar.md.",
    )
}

dependencyResolutionManagement {
    repositories {
        // The Silo Direct bundle resolves only from this repository, and this
        // repository serves nothing else.
        exclusiveContent {
            forRepository {
                maven {
                    name = "SiloDirect"
                    url = uri(siloDirectMavenRepo)
                }
            }
            filter { includeModule("org.siloserver", "direct-android") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "SiloAndroid"
include(":shared")
include(":libass-bridge")
include(":android-shared")
include(":androidApp")
include(":androidTvApp")
include(":baselineprofile")
include(":baselineprofile-tv")
