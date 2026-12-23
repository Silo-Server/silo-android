plugins {
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.siloserver.silo.shared"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    // The Kotlin Multiplatform folder names, kept so paths don't change.
    sourceSets {
        getByName("main").kotlin.directories += listOf("src/commonMain/kotlin", "src/androidMain/kotlin")
        getByName("test") {
            kotlin.directories += listOf("src/commonTest/kotlin", "src/androidUnitTest/kotlin")
            resources.directories += "src/commonTest/resources"
        }
    }
    defaultConfig {
        minSdk = 24
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }
}

dependencies {
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.client.logging)
    implementation(libs.ktor.client.websockets)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.koin.core)
    implementation(libs.lifecycle.viewmodel)

    implementation(libs.ktor.client.okhttp)
    implementation(libs.androidx.security.crypto)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
}
