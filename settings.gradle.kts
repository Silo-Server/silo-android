pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        // The Silo Direct bundle resolves only from this repository, and this
        // repository serves nothing else: the files of silo-direct's GitHub
        // release, read as an Ivy layout, with the dependencies from the Gradle
        // module file.
        exclusiveContent {
            forRepository {
                ivy {
                    name = "SiloDirect"
                    url = uri("https://github.com/Silo-Server/silo-direct/releases/download")
                    patternLayout { artifact("v[revision]/[artifact]-[revision](-[classifier]).[ext]") }
                    metadataSources { gradleMetadata() }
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
