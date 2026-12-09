plugins {
    id("com.android.library")
    kotlin("plugin.serialization")
    id("com.google.devtools.ksp")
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
    testOptions.unitTests.isIncludeAndroidResources = true
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("androidx.datastore:datastore-core-okio:1.1.7")
    implementation("androidx.work:work-runtime-ktx:2.10.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("androidx.work:work-testing:2.10.1")
    testImplementation("androidx.room:room-testing:2.8.4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// Tests reuse the iOS fixtures (feeds, iTunes JSON, stub audio) in place.
tasks.withType<Test>().configureEach {
    val fixtures = rootProject.file("../PodWash/PodWashTests/Fixtures")
    inputs.dir(fixtures)
    systemProperty("podwash.fixtures", fixtures.absolutePath)
    // The transfer importer test reads contracts/transfer.
    val contracts = rootProject.file("../contracts")
    inputs.dir(contracts)
    systemProperty("podwash.contracts", contracts.absolutePath)
}
