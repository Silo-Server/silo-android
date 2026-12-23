import com.android.build.api.variant.HasHostTestsBuilder
import com.android.build.api.variant.HostTestBuilder
import com.android.build.api.variant.LibraryAndroidComponentsExtension

plugins {
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.compiler) apply false
    // Pinned once here so the :baselineprofile macrobenchmark module can apply
    // com.android.test (shares the AGP artifact with com.android.application)
    // without Gradle failing to reconcile their versions across modules.
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.baselineprofile) apply false
}

allprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        // Source-policy tests read workflows, manifests and sibling source trees
        // directly. Until all those inputs are declared, always execute tests;
        // compilation, resource, lint and R8 outputs can still use the cache.
        outputs.cacheIf("Tests inspect files outside their runtime classpath") { false }
        outputs.upToDateWhen { false }
    }

    // Keep Android Guava in the apps and JRE Guava in the host tools. Limit
    // overrides to versions selected by Media3, AGP, Room and Benchmark today.
    configurations.configureEach {
        val testPlatform = name.startsWith("_internal-unified-test-platform-")
        val hostTool = testPlatform || name.startsWith("ksp")
        resolutionStrategy.eachDependency {
            when {
                requested.group == "com.google.guava" && requested.name == "guava" -> when {
                    requested.version == "33.3.1-android" -> useVersion("33.8.0-android")
                    hostTool && requested.version in setOf("32.0.1-jre", "33.2.1-jre", "33.3.1-jre") ->
                        useVersion("33.8.0-jre")
                }
                testPlatform && requested.group == "io.netty" &&
                    requested.version in setOf("4.1.93.Final", "4.1.110.Final") -> useVersion("4.1.142.Final")
                testPlatform && requested.group == "com.google.protobuf" &&
                    requested.version == "3.24.4" -> useVersion("3.25.9")
                requested.group == "com.squareup.wire" &&
                    requested.version == "6.4.0" -> useVersion("6.4.5")
            }
        }
    }

    // Plugin 9 creates only debug unit tests unless asked. CI also runs the
    // libraries' tests against release, where BuildConfig values differ. The
    // apps turn their release unit tests off themselves.
    plugins.withId("com.android.library") {
        extensions.configure<LibraryAndroidComponentsExtension> {
            beforeVariants(selector().withBuildType("release")) { variant ->
                (variant as HasHostTestsBuilder)
                    .hostTests[HostTestBuilder.UNIT_TEST_TYPE]
                    ?.enable = true
            }
        }
    }

    dependencyLocking {
        lockAllConfigurations()
    }

    // One task per project, so `./gradlew resolveAndLockAll --write-locks`
    // resolves the modules in parallel, each under its own project lock.
    tasks.register("resolveAndLockAll") {
        description = "Resolves this project's configurations so dependency locks can be written."
        group = "build setup"
        notCompatibleWithConfigurationCache("Resolves every configuration of the project")

        doLast {
            project.configurations
                .filter { it.isCanBeResolved }
                .forEach { it.incoming.resolutionResult.allComponents }
        }
    }
}
