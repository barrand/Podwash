plugins {
    id("com.android.library")
}

// Repositories and persistence: Room, DataStore, feed and iTunes networking,
// downloads. Domain models and rules live in :core.
android {
    namespace = "com.barrandfarm.podwash.data"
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
