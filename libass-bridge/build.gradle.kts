plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.siloserver.silo.libass"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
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
}
