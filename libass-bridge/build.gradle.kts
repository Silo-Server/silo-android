plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.siloserver.silo.libass"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        minSdk = 24
    }

    // Java only.
    enableKotlin = false

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    // Expose only Java and Media3 types so ass-media's Kotlin metadata stays
    // off the android-shared compile classpath.
    implementation(libs.ass.media)
    implementation(libs.ass.kt)
    implementation(libs.media3.common)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.extractor)
    implementation(libs.media3.ui)
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
}
