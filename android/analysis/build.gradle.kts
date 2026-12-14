plugins {
    id("com.android.library")
}

android {
    namespace = "com.barrandfarm.podwash.analysis"
    compileSdk = 37
    buildFeatures.aidl = true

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
    // Exposed: EpisodeAnalysisWorker.enqueue returns a WorkManager Operation.
    api("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // The JSON tree API only; no serialization compiler plugin is needed.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    // Speech model download (ModelInstaller); same version as :core and :data.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
