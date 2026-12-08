plugins {
    kotlin("jvm")
}

// Deterministic fixture injection for tests (see android/testing/README.md).
// Pure Kotlin so the contract runs as a fast JVM test. Only debug and test
// classpaths may depend on this module; :app's verifyNoTestFixturesInRelease
// task fails the build if a release or internal classpath reaches it.

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
