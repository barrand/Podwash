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
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
