plugins {
    id("com.android.library")
}

// Media3 MediaLibraryService, interval scheduling (mute/skip/overlay),
// transport, sleep timer, audio focus, and the Android Auto browse tree.
android {
    namespace = "com.barrandfarm.podwash.playback"
    compileSdk = 37

    defaultConfig {
        minSdk = 31
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // The audio processor tests touch Media3 classes whose static helpers read
        // android.jar stubs (e.g. Build.VERSION); default values keep them inert.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core"))
    api("androidx.media3:media3-exoplayer:1.11.1")
    api("androidx.media3:media3-session:1.11.1")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
