plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

android {
    namespace = "org.siloserver.silo.common"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    // The Kotlin Multiplatform folder names, kept so paths don't change.
    sourceSets {
        getByName("main").setRoot("src/androidMain")
        getByName("test") {
            setRoot("src/androidUnitTest")
            // Room migration schemas are local-test fixtures shared by both build variants.
            assets.directories += "schemas"
        }
    }
    defaultConfig {
        minSdk = 24
        // Gate for preferring FFmpeg audio decoders over platform decoders.
        // The AAR is always on the classpath (see dependencies below); this
        // flag only controls whether DefaultRenderersFactory is set to
        // EXTENSION_RENDERER_MODE_ON (true) or _MODE_OFF (false).
        // Flip to false at compile time to bisect regressions — with _MODE_OFF
        // FFmpeg renderers are not even instantiated, so any FFmpeg-related
        // bug can't manifest regardless of classpath presence.
        buildConfigField("boolean", "FFMPEG_AUDIO_ENABLED", "true")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        // Run Robolectric on the oldest supported Android. Unset, plugin 9
        // picks the compile SDK instead.
        targetSdk = 24
        unitTests {
            isIncludeAndroidResources = true
            // Default to safe no-op stubs for android.* classes (e.g. android.util.Log.w)
            // so tests can exercise code paths that touch them without requiring Robolectric.
            isReturnDefaultValues = true
        }
    }

    // Lint had never run on this project. The two crashes it would have caught
    // — a Spatializer call gated at API 31 when the class arrives at 32, and a
    // getAddress() call with no guard at all — both shipped from this module,
    // which app-level lint does not analyse unless asked. Hence the gate here
    // and checkDependencies in the apps.
    //
    // The baseline holds today's known findings (overwhelmingly desugared
    // java.* calls and deliberate media3 @UnstableApi usage) so that only NEW
    // violations fail. Delete it and regenerate deliberately; do not add to it
    // to make a build pass.
    lint {
        baseline = file("lint-baseline.xml")
        lintConfig = rootProject.file("lint.xml")
        abortOnError = true
        fatal += setOf("NewApi", "InlinedApi")
        // Translations arrive per language and may lag English; a missing
        // one falls back to English at runtime by design.
        disable += "MissingTranslation"
        checkReleaseBuilds = true
    }
}

/**
 * Copies Silo's own license texts from the repository root into the resources,
 * so Open Source Licenses can't show an older copy.
 */
abstract class CopySiloLicense : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val license: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val platformException: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val raw = outputDir.get().dir("raw").asFile.apply { mkdirs() }
        license.get().asFile.copyTo(raw.resolve("silo_license.txt"), overwrite = true)
        platformException.get().asFile.copyTo(raw.resolve("silo_platform_exception.txt"), overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val copyLicense = tasks.register<CopySiloLicense>("copy${variant.name.replaceFirstChar(Char::uppercase)}SiloLicense") {
            license.set(rootProject.layout.projectDirectory.file("LICENSE"))
            platformException.set(rootProject.layout.projectDirectory.file("PLATFORM-EXCEPTION.md"))
        }
        variant.sources.res?.addGeneratedSourceDirectory(copyLicense, CopySiloLicense::outputDir)
    }
}

// Room schema export — the generated JSON schemas are committed under
// android-shared/schemas/ and are the source of truth for migration tests.
room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    implementation(project(":shared"))
    // Public player constructors accept LibassBridge, so downstream
    // phone/TV DI modules need the Java bridge type on their compile
    // classpaths. ass-media itself remains an implementation detail of
    // :libass-bridge and is not exposed to Kotlin compilation.
    api(project(":libass-bridge"))

    // DataStore (per-profile player settings store)
    implementation(libs.datastore.preferences)

    // Compose (for ThumbhashImage)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.runtime)
    // DefaultArtwork's marks; both apps already ship this library.
    implementation(libs.compose.material.icons.extended)

    // Image loading
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Ktor client (DownloadWorker streaming, diagnostics upload).
    // Previously satisfied transitively by coil-network-ktor3.
    implementation(libs.ktor.client.core)

    // Media3 player infrastructure
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.common)
    implementation(libs.media3.common.ktx)
    implementation(libs.media3.extractor)
    implementation(libs.media3.container)
    implementation(libs.media3.session)
    // SubtitleManager.applyAppearance reaches into PlayerView.subtitleView
    // and CaptionStyleCompat — both live in media3-ui.
    implementation(libs.media3.ui)
    // Media3 FFmpeg audio decoder extension. Shipped as a private
    // AAR built by scripts/build-ffmpeg-aar.sh — Google doesn't
    // publish this one on Maven (LGPL distribution compliance).
    // Classpath presence is the runtime signal used by
    // FfmpegAudioSupport.isAvailable() and by DefaultRenderersFactory's
    // internal extension-renderer reflection; the compile-time
    // BuildConfig.FFMPEG_AUDIO_ENABLED flag gates whether we *prefer*
    // it over platform decoders.
    implementation(files("libs/media3-decoder-ffmpeg-1.11.0.aar"))
    // Reproducibly built JNI bridge for client-side Dolby Vision
    // Profile 7 RPU conversion. See scripts/build-dovi-aar.sh.
    implementation(files("libs/silo-dovi-bridge-2.3.1.aar"))
    // Silo Direct bundle: SiloDirectClient over a Go library
    // (libgojni.so), from silo-direct's GitHub release.
    implementation(libs.silo.direct)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // DI
    implementation(libs.koin.core)
    implementation(libs.koin.android)

    // Lifecycle ViewModel. The audiobook ViewModel lives here so
    // both the phone and TV apps can consume it; `shared` pulls this in
    // only as `implementation`, so it is not transitively visible.
    implementation(libs.lifecycle.viewmodel)

    // Serialization (media auth refresh path encodes RefreshRequest / decodes RefreshResponse)
    implementation(libs.kotlinx.serialization.json)

    // WorkManager — used by DownloadWorker. Phone app installs the
    // KoinWorkerFactory; TV app does the same for its own workers.
    implementation(libs.androidx.work.runtime.ktx)

    // Room — offline-first persistence (Track B). The KSP compiler is
    // wired below via the ksp configuration; the Room Gradle
    // plugin (applied above) drives schema export to $projectDir/schemas.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)

    // BouncyCastle — TLS-PSK server for the LAN companion-pairing
    // receiver (TV). Android's stdlib JSSE does not expose PSK cipher
    // suites, so the receiver drives TlsServerProtocol / PSKTlsServer.
    implementation(libs.bouncycastle.prov)
    implementation(libs.bouncycastle.tls)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Room annotation processor.
    ksp(libs.androidx.room.compiler)

    // JUnit 4 via kotlin-test-junit.
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)

    // Room DAO tests run under Robolectric — Room's in-memory builder
    // needs a real android.content.Context (ApplicationProvider) and a
    // SQLite implementation, neither of which the default unit-test
    // stubs provide. androidx-test-core supplies ApplicationProvider.
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.media3.test.utils)
    testImplementation(libs.media3.test.utils.robolectric)
    testImplementation(libs.okhttp.mockwebserver)

    // SyncEngine tests drive a real PersonalDataApi over a MockEngine
    // HttpClient to exercise the outbox drain end-to-end.
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.serialization.json)
}
