plugins {
    id("com.android.application") version "9.1.1" apply false
    id("com.android.library") version "9.1.1" apply false
    kotlin("jvm") version "2.2.10" apply false
    kotlin("plugin.serialization") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    id("com.google.devtools.ksp") version "2.3.15" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
    // Applied by :app only when app/google-services.json exists.
    id("com.google.gms.google-services") version "4.4.3" apply false
}

// ---------------------------------------------------------------------------
// Verification aggregates used by scripts/verify-android.sh and CI. New
// modules join automatically through their plugin.
//   unitTests: every module's JVM tests (Android modules: debug unit tests,
//              which include Robolectric/Compose JVM tests).
// ---------------------------------------------------------------------------
val unitTests by tasks.registering {
    group = "verification"
    description = "Runs every module's JVM unit tests (debug variant for Android modules)."
}
subprojects {
    val module = this
    listOf("com.android.application", "com.android.library").forEach { id ->
        plugins.withId(id) { unitTests.configure { dependsOn("${module.path}:testDebugUnitTest") } }
    }
    plugins.withId("org.jetbrains.kotlin.jvm") { unitTests.configure { dependsOn("${module.path}:test") } }
    // verify-android.sh passes a fresh run id so every test task executes and
    // writes reports for that run; compilation stays cached.
    tasks.withType<Test>().configureEach {
        findProperty("podwash.verifyRunId")?.let { inputs.property("podwash.verifyRunId", it) }
    }
}

// ---------------------------------------------------------------------------
// ktlint (CLI, android_studio style from android/.editorconfig). Findings that
// existed when it was introduced live in config/ktlint/baseline.xml; anything
// new fails ktlintCheck. ktlintFormat fixes what it can. After merging a
// branch that predates the baseline, run ktlintFormat, then ktlintBaseline for
// whatever remains (see android/README.md).
// ---------------------------------------------------------------------------
val ktlint by configurations.creating
dependencies {
    ktlint("com.pinterest.ktlint:ktlint-cli:1.7.1") {
        attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL)) }
    }
}
// -PktlintPaths=a.kt,b.kts limits a run to those files (e.g. format only what you changed).
val ktlintPatterns =
    (findProperty("ktlintPaths") as String?)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: listOf("**/src/**/*.kt", "**/*.gradle.kts", "!**/build/**")
val ktlintBaselineFile = "config/ktlint/baseline.xml"

fun registerKtlint(name: String, desc: String, vararg extra: String) = tasks.register<JavaExec>(name) {
    group = "verification"
    description = desc
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    workingDir = rootDir
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
    args(listOf("--relative") + extra + ktlintPatterns)
}

registerKtlint("ktlintCheck", "Checks Kotlin style against the ktlint baseline.", "--baseline=$ktlintBaselineFile")
// Without -PktlintPaths, findings already in the baseline are left alone.
registerKtlint("ktlintFormat", "Formats Kotlin sources with ktlint.", "--format", "--baseline=$ktlintBaselineFile")
registerKtlint("ktlintFormatPaths", "Formats -PktlintPaths files fully, ignoring the baseline.", "--format")
tasks.register("ktlintBaseline") {
    group = "verification"
    description = "Rewrites the ktlint baseline from the current findings."
    doFirst { file(ktlintBaselineFile).delete() }
    finalizedBy("ktlintBaselineWrite")
}
registerKtlint(
    "ktlintBaselineWrite",
    "Internal: writes the ktlint baseline.",
    "--baseline=$ktlintBaselineFile"
).configure {
    isIgnoreExitValue = true
}
