import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// La chiave di firma sta solo sul computer di chi pubblica (cartella signing, fuori da git). Senza, si usa quella di debug.
val signing = rootProject.file("signing/keystore.properties").takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use(::load) } }

android {
    namespace = "org.autodroid.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "org.autodroid.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    if (signing != null) signingConfigs.create("own") {
        storeFile = rootProject.file("signing/release.keystore"); storePassword = signing.getProperty("password")
        keyAlias = signing.getProperty("alias"); keyPassword = signing.getProperty("password")
    }
    // Stessa chiave per debug e release: così una versione si installa sopra l'altra senza perdere i dati.
    val key = signingConfigs.getByName(if (signing != null) "own" else "debug")
    buildTypes {
        debug { signingConfig = key }
        release { isMinifyEnabled = false; signingConfig = key }
    }
    buildFeatures { compose = true; aidl = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += setOf("META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*") }
    lint { abortOnError = false }
    // Il registro dei blocchi è globale: ogni classe di test ha la sua JVM.
    testOptions { unitTests.all { it.forkEvery = 1; it.maxParallelForks = 4 } }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.mozilla:rhino:1.7.15.1")
    val camerax = "1.7.0"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("com.google.zxing:core:3.6.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    testImplementation("junit:junit:4.13.2")
}
