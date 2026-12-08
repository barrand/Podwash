import com.android.build.api.artifact.SingleArtifact
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

// ---------------------------------------------------------------------------
// Version and build stamp (see android/README.md, "Versions and build stamp").
//
// versionName comes from gradle.properties (podwash.versionName).
// versionCode is the number of commits on HEAD, so every build of a later
// main commit sorts higher on Play. CI or a local release may pin it with
// -Ppodwash.versionCode=N or PODWASH_VERSION_CODE.
// BUILD_STAMP mirrors iOS BuildStamp (YY.M.D.H.MM.SS, America/Denver) but is
// taken from the HEAD commit time, not the wall clock, so a clean clone of a
// commit always produces the same BuildConfig.
// ---------------------------------------------------------------------------
fun gitOutput(vararg args: String): String? = try {
    providers
        .exec {
            commandLine("git", *args)
            workingDir = rootDir
            isIgnoreExitValue = true
        }.standardOutput.asText
        .get()
        .trim()
        .ifEmpty { null }
} catch (_: Exception) {
    null
}

fun setting(property: String, env: String): String? = (findProperty(property) as String?)?.takeIf { it.isNotBlank() }
    ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val gitSha: String =
    setting("podwash.gitSha", "PODWASH_GIT_SHA") ?: gitOutput("rev-parse", "--short=12", "HEAD") ?: "unknown"
val gitCommitEpoch: Long? = gitOutput("log", "-1", "--format=%ct", "HEAD")?.toLongOrNull()
val podwashVersionCode: Int =
    setting("podwash.versionCode", "PODWASH_VERSION_CODE")?.toInt()
        ?: gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull()
        ?: 1
val podwashVersionName: String = findProperty("podwash.versionName") as String? ?: "0.0.0"
val buildStamp: String =
    setting("podwash.buildStamp", "PODWASH_BUILD_STAMP")
        ?: gitCommitEpoch?.let {
            DateTimeFormatter
                .ofPattern("yy.M.d.H.mm.ss")
                .withZone(ZoneId.of("America/Denver"))
                .format(Instant.ofEpochSecond(it))
        } ?: "unknown"

// ---------------------------------------------------------------------------
// Release signing. Secrets never live in the repository. Sources, in order:
//   1. android/keystore.properties (gitignored): storeFile, storePassword,
//      keyAlias, keyPassword. storeFile is relative to android/.
//   2. Environment: PODWASH_KEYSTORE_FILE, PODWASH_KEYSTORE_PASSWORD,
//      PODWASH_KEY_ALIAS, PODWASH_KEY_PASSWORD (CI secrets).
// Without either, internal and release fall back to the debug key so the
// build still works locally; such an artifact cannot be uploaded to Play.
// Set PODWASH_REQUIRE_RELEASE_SIGNING=1 (CI upload jobs) to fail instead.
// ---------------------------------------------------------------------------
val keystoreProperties =
    Properties().apply {
        val file = rootProject.file("keystore.properties")
        if (file.isFile) file.inputStream().use { load(it) }
    }

fun signingValue(key: String, env: String): String? = keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }
    ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("storeFile", "PODWASH_KEYSTORE_FILE")?.let { rootProject.file(it) }
val hasReleaseSigning =
    releaseStoreFile?.isFile == true &&
        listOf(
            signingValue("storePassword", "PODWASH_KEYSTORE_PASSWORD"),
            signingValue("keyAlias", "PODWASH_KEY_ALIAS"),
            signingValue("keyPassword", "PODWASH_KEY_PASSWORD")
        ).all { it != null }
if (!hasReleaseSigning && System.getenv("PODWASH_REQUIRE_RELEASE_SIGNING") == "1") {
    throw GradleException(
        "PODWASH_REQUIRE_RELEASE_SIGNING=1 but no release keystore was found. " +
            "Provide android/keystore.properties or the PODWASH_KEYSTORE_* environment variables."
    )
}

// Firebase: the Google Services plugin only applies when the (gitignored)
// google-services.json is present, so a clean clone and CI without the
// Firebase secret still build. See docs/plans/backlog-notes/foundation.md.
val hasGoogleServicesJson = file("google-services.json").isFile
if (hasGoogleServicesJson) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.barrandfarm.podwash"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.barrandfarm.podwash"
        minSdk = 31
        targetSdk = 37
        versionCode = podwashVersionCode
        versionName = podwashVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters += setOf("arm64-v8a", "x86_64")

        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        buildConfigField("String", "BUILD_STAMP", "\"$buildStamp\"")
        buildConfigField("boolean", "FIREBASE_CONFIGURED", hasGoogleServicesJson.toString())
        buildConfigField("boolean", "RELEASE_SIGNED", "false")
        // Firebase App Check provider: debug for debug and Play Internal
        // Testing builds, Play Integrity for release.
        buildConfigField("boolean", "APP_CHECK_DEBUG_PROVIDER", "true")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingValue("storePassword", "PODWASH_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "PODWASH_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "PODWASH_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // debug: local development, tests, and the Phase 1 benchmark service
        // (src/debug). Same application ID as the store build so the existing
        // device scripts and instrumentation commands keep working.
        getByName("debug") {
            isDebuggable = true
        }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            buildConfigField("boolean", "RELEASE_SIGNED", hasReleaseSigning.toString())
            buildConfigField("boolean", "APP_CHECK_DEBUG_PROVIDER", "false")
        }
        // internal: Play Internal Testing. Release-equivalent (minified, not
        // debuggable, release key) with the Firebase App Check debug provider.
        create("internal") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            versionNameSuffix = "-internal"
            buildConfigField("boolean", "APP_CHECK_DEBUG_PROVIDER", "true")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets.getByName("androidTest").assets.directories.addAll(
        listOf("../../PodWash/PodWashTests/Fixtures/asr", "../../contracts/phase0")
    )
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        // Existing findings live in the baseline; new ones fail the release tier.
        baseline = file("lint-baseline.xml")
        abortOnError = true
        checkReleaseBuilds = true
        // Version-freshness checks depend on the network and on the day the
        // build runs; dependency updates are reviewed deliberately instead.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":analysis"))
    implementation(project(":data"))
    implementation(project(":playback"))
    implementation(project(":cloud"))
    implementation("com.google.dagger:hilt-android:2.61")
    ksp("com.google.dagger:hilt-android-compiler:2.61")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-adaptive-navigation-suite")
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.navigation:navigation-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    // Show and episode artwork: memory and disk cache, fetched with the OkHttp the other modules use.
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Deterministic test fixtures: debug and test classpaths only. The
    // verifyNoTestFixturesInRelease task below proves release never sees it.
    debugImplementation(project(":testing"))
    testImplementation(project(":testing"))
    androidTestImplementation(project(":testing"))
    testImplementation(platform("androidx.compose:compose-bom:2025.05.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.google.dagger:hilt-android-testing:2.61")
    kspTest("com.google.dagger:hilt-android-compiler:2.61")
    testImplementation("androidx.work:work-testing:2.10.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}

// Production code paths must never read live test data: :testing may only be
// on debug and test classpaths, and src/main may not import it.
val verifyNoTestFixturesInRelease by tasks.registering {
    group = "verification"
    description = "Fails if :testing reaches a release or internal classpath or src/main imports it."
    val releaseClasspaths =
        listOf("releaseRuntimeClasspath", "internalRuntimeClasspath").map { name ->
            configurations.named(name).map { cfg ->
                cfg.incoming.resolutionResult.allComponents.map { it.id.displayName }
            }
        }
    val mainSources = fileTree("src/main") { include("**/*.kt", "**/*.java") }
    inputs.files(mainSources)
    doLast {
        releaseClasspaths.forEach { components ->
            val leaked = components.get().filter { it.contains(":testing") }
            if (leaked.isNotEmpty()) throw GradleException("Test fixtures on a release classpath: $leaked")
        }
        val offenders =
            mainSources.files.filter { file ->
                file.readLines().any { it.trimStart().startsWith("import com.barrandfarm.podwash.testing") }
            }
        if (offenders.isNotEmpty()) throw GradleException("src/main imports test fixtures: $offenders")
    }
}
tasks
    .matching { it.name in setOf("preReleaseBuild", "preInternalBuild", "check") }
    .configureEach { dependsOn(verifyNoTestFixturesInRelease) }
kotlin {
    compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
}

// The end-to-end test serves the iOS fixture feed and audio from MockWebServer.
tasks.withType<Test>().configureEach {
    val fixtures = rootProject.file("../PodWash/PodWashTests/Fixtures")
    inputs.dir(fixtures)
    systemProperty("podwash.fixtures", fixtures.absolutePath)
}

// ---------------------------------------------------------------------------
// R8 mapping guard. Vosk binds libvosk.so through JNA, and JNA finds Java
// classes, fields and callbacks by name from native code; WorkManager
// re-creates workers from the class name it persisted. If R8 renames or drops
// any of these, release recognition fails only at run time, on a device. This
// task reads the R8 mapping.txt and usage.txt of every minified variant and
// fails the build instead. assemble<Variant> and bundle<Variant> depend on it.
// ---------------------------------------------------------------------------
val r8RequiredClasses =
    listOf(
        // Vosk API bound by JNA direct mapping (Native.register).
        "org.vosk.LibVosk",
        "org.vosk.Model",
        "org.vosk.Recognizer",
        // JNA core types looked up from native code.
        "com.sun.jna.Native",
        "com.sun.jna.NativeLibrary",
        "com.sun.jna.Pointer",
        "com.sun.jna.PointerType",
        "com.sun.jna.Structure",
        "com.sun.jna.Callback",
        "com.sun.jna.CallbackReference",
        "com.sun.jna.Memory",
        // WorkManager instantiates workers by their persisted class name.
        "com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker",
        "com.barrandfarm.podwash.cloud.AdDetectionWorker"
    )

// Members that must survive under their own names, as R8's seeds.txt prints
// them ("Class: member"). JNA binds each LibVosk native method to the libvosk
// symbol of the same name; WorkManager calls the worker's two-argument
// constructor reflectively. R8 leaves unrenamed members out of mapping.txt,
// so seeds.txt (what -keep rules matched) is the source for these.
val r8RequiredSeeds =
    listOf(
        "org.vosk.LibVosk: com.sun.jna.Pointer vosk_model_new(java.lang.String)",
        "org.vosk.LibVosk: com.sun.jna.Pointer vosk_recognizer_new(org.vosk.Model,float)",
        "org.vosk.LibVosk: boolean vosk_recognizer_accept_waveform(com.sun.jna.Pointer,byte[],int)",
        "org.vosk.LibVosk: boolean vosk_recognizer_accept_waveform_s(com.sun.jna.Pointer,short[],int)",
        "org.vosk.LibVosk: void vosk_recognizer_set_words(com.sun.jna.Pointer,boolean)",
        "org.vosk.LibVosk: java.lang.String vosk_recognizer_result(com.sun.jna.Pointer)",
        "org.vosk.LibVosk: java.lang.String vosk_recognizer_final_result(com.sun.jna.Pointer)",
        "org.vosk.LibVosk: void vosk_recognizer_free(com.sun.jna.Pointer)",
        "org.vosk.LibVosk: void vosk_model_free(com.sun.jna.Pointer)",
        "com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker: " +
            "EpisodeAnalysisWorker(android.content.Context,androidx.work.WorkerParameters)",
        "com.barrandfarm.podwash.cloud.AdDetectionWorker: " +
            "AdDetectionWorker(android.content.Context,androidx.work.WorkerParameters)"
    )

// No member of these classes may be renamed or removed.
val r8IntactClasses = listOf("org.vosk.LibVosk", "org.vosk.Model", "org.vosk.Recognizer")

abstract class VerifyR8MappingTask : DefaultTask() {
    @get:InputFile
    abstract val mappingFile: RegularFileProperty

    @get:Input
    abstract val requiredClasses: ListProperty<String>

    @get:Input
    abstract val requiredSeeds: ListProperty<String>

    @get:Input
    abstract val intactClasses: ListProperty<String>

    @TaskAction
    fun verify() {
        val mapping = mappingFile.get().asFile
        val problems = mutableListOf<String>()
        val intact = intactClasses.get().toSet()

        // mapping.txt: "original.Name -> obfuscated.Name:" then indented member
        // lines "[lines:]type name(args)[:lines] -> newName". R8 also writes
        // "#" metadata lines, top-level and indented.
        val classes = mutableMapOf<String, String>()
        var current: String? = null
        mapping.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || " -> " !in trimmed) return@forEachLine
            val (from, to) = trimmed.removeSuffix(":").split(" -> ", limit = 2)
            if (!line.startsWith(" ")) {
                classes[from] = to
                current = from
            } else if (current in intact) {
                val name = from.substringBefore('(').substringAfterLast(' ')
                if (name != to && !name.startsWith("<")) problems += "$current.$name was renamed to $to"
            }
        }
        requiredClasses.get().forEach { name ->
            when (val mapped = classes[name]) {
                null -> problems += "$name is missing from mapping.txt (removed by R8)"
                name -> Unit
                else -> problems += "$name was renamed to $mapped"
            }
        }

        val dir = mapping.parentFile
        val seeds = dir.resolve("seeds.txt")
        if (seeds.isFile) {
            val kept = seeds.readLines().toSet()
            requiredSeeds.get().filter { it !in kept }.forEach { problems += "not kept by a -keep rule: $it" }
        } else {
            problems += "seeds.txt not found in $dir"
        }

        // usage.txt lists what R8 removed: a class on its own line, removed
        // members indented under it. Trivial static initialisers (JNA's
        // Pointer.NULL = null) are folded away harmlessly, so <clinit> is allowed.
        val usage = dir.resolve("usage.txt")
        if (usage.isFile) {
            var removedFrom: String? = null
            usage.forEachLine { line ->
                if (!line.startsWith(" ")) {
                    removedFrom = line.trim().removeSuffix(":")
                    if (!line.trim().endsWith(":") && removedFrom in requiredClasses.get()) {
                        problems += "$removedFrom was removed (usage.txt)"
                    }
                } else if (removedFrom in intact && "<clinit>" !in line) {
                    problems += "$removedFrom member removed (usage.txt): ${line.trim()}"
                }
            }
        } else {
            problems += "usage.txt not found in $dir"
        }

        if (problems.isNotEmpty()) {
            throw GradleException(
                "R8 lost code that release recognition needs; fix app/proguard-rules.pro:\n  " +
                    problems.joinToString("\n  ")
            )
        }
        logger.lifecycle(
            "R8 mapping OK: ${requiredClasses.get().size} classes unrenamed, ${requiredSeeds.get().size} members kept"
        )
    }
}

androidComponents {
    onVariants { variant ->
        if (variant.isMinifyEnabled) {
            val cap = variant.name.replaceFirstChar { it.uppercase() }
            val verify =
                tasks.register<VerifyR8MappingTask>("verify${cap}R8Mapping") {
                    group = "verification"
                    description = "Fails if R8 renamed or removed the JNA, Vosk or worker classes in ${variant.name}."
                    mappingFile.set(variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE))
                    requiredClasses.set(r8RequiredClasses)
                    requiredSeeds.set(r8RequiredSeeds)
                    intactClasses.set(r8IntactClasses)
                }
            tasks
                .matching { it.name == "assemble$cap" || it.name == "bundle$cap" }
                .configureEach { dependsOn(verify) }
        }
    }
}
