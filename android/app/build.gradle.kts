import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val shippedAbis = listOf("arm64-v8a", "armeabi-v7a")
// Names the commit in error reports; scripts/build-github-apks.sh refuses to build a release from changed files.
val gitSha = providers.exec {
    commandLine("git", "rev-parse", "--short=12", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifEmpty { "0000000" } }.get()
// Where error reports go. There is no relay yet: with "" the app does not offer them and sends nothing.
val reportRelay = ""
// The relay for tests, only in the perf build of the GitHub edition and only with -Pkirok.reportStaging=true.
val reportStaging = "https://kirok-report-staging.minchopa.workers.dev/v1/report".takeIf { findProperty("kirok.reportStaging") == "true" }.orEmpty()
val abiSplit = (findProperty("kirok.abiSplit") as String?)?.toBoolean() == true

android {
    namespace = "io.github.stopthinkingman.kirok"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.stopthinkingman.kirok"
        minSdk = 33
        targetSdk = 36
        versionCode = 35
        versionName = "0.17.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Phase markers for scripts/perf-run.sh; only the perf build type logs them.
        buildConfigField("boolean", "PERF_LOG", "false")
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        // Empty here; the GitHub edition gets its address by variant (androidComponents below).
        buildConfigField("String", "ERROR_REPORT_URL", "\"\"")
        // GitHub APKs are split per ABI with -Pkirok.abiSplit=true (scripts/build-github-apks.sh); every other build
        // (debug, Play AAB) keeps one artifact with both ABIs. AGP rejects ndk.abiFilters together with ABI splits.
        if (!abiSplit) {
            ndk {
                abiFilters += shippedAbis
            }
        }
    }

    if (abiSplit) {
        splits {
            abi {
                isEnable = true
                reset()
                include(*shippedAbis.toTypedArray())
                isUniversalApk = false
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "true")
            buildConfigField("boolean", "ENABLE_ERROR_REPORT", "true")
            buildConfigField("String", "GITHUB_REPO", "\"minchopa/kirok\"")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "false")
            buildConfigField("boolean", "ENABLE_ERROR_REPORT", "false")
            buildConfigField("String", "GITHUB_REPO", "\"\"")
        }
    }

    val signingKeys = listOf("KIROK_STORE_FILE", "KIROK_STORE_PASSWORD", "KIROK_KEY_ALIAS", "KIROK_KEY_PASSWORD")
    val canSign = signingKeys.all { !System.getenv(it).isNullOrBlank() }
    signingConfigs.create("release") {
        if (canSign) {
            storeFile = rootProject.file(System.getenv("KIROK_STORE_FILE"))
            storePassword = System.getenv("KIROK_STORE_PASSWORD")
            keyAlias = System.getenv("KIROK_KEY_ALIAS")
            keyPassword = System.getenv("KIROK_KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (canSign) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // Measurement build (docs/perf): release optimizations (R8, not debuggable) plus <profileable shell>
        // from src/perf. It reuses the debug application id and debug key so it installs over the test
        // device's debug app and keeps its models and samples.
        create("perf") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-perf"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("boolean", "PERF_LOG", "true")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/previous-compilation-data.bin")
    }
}

// The viewer of the readable files is the one the PC bridge serves: the same three files, never a copy in the repository.
abstract class ViewerAssets : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val files: ConfigurableFileCollection
    @get:OutputDirectory
    abstract val out: DirectoryProperty

    @TaskAction
    fun copy() {
        val dir = out.get().dir("viewer").asFile
        dir.deleteRecursively()
        dir.mkdirs()
        files.forEach { it.copyTo(dir.resolve(it.name)) }
    }
}
val viewerAssets = tasks.register<ViewerAssets>("viewerAssets") {
    val dir = rootProject.projectDir.parentFile.resolve("bridge/internal/web/assets")
    files.from(listOf("index.html", "viewer.js", "viewer.css").map(dir::resolve))
}
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(viewerAssets, ViewerAssets::out) }

// By variant: a field of the build type "release" would reach the Play edition too, and "perf", which is made from it.
androidComponents {
    for ((buildType, address) in mapOf("release" to reportRelay, "perf" to reportStaging)) {
        onVariants(selector().withFlavor("distribution" to "github").withBuildType(buildType)) {
            it.buildConfigFields.put("ERROR_REPORT_URL", com.android.build.api.variant.BuildConfigField("String", "\"$address\"", null))
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Our own build without the parts the app does not use: android/sherpa/README.md.
val sherpaAar = file("libs/sherpa-onnx-kirok-2.0.4.aar")
val sherpaAarSha256 = "db016f3ad3cbca5e23b9a7962df7fdf429cdd5f3adef420a3567d56189592e08"
tasks.register("verifySherpaAar") {
    inputs.file(sherpaAar)
    doLast {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = sherpaAar.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        if (digest != sherpaAarSha256) {
            throw GradleException("sherpa-onnx AAR SHA-256 mismatch: expected $sherpaAarSha256, got $digest")
        }
    }
}
tasks.named("preBuild") { dependsOn("verifySherpaAar") }

// MigrationTestHelper reads the exported schemas from the androidTest assets.
android.sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.work.runtime.ktx)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.code.scanner)
    // Google Drive backup authorization (GDRIVE_BACKUP_PLAN §2.2: Play services AuthorizationClient, no client ID in the app).
    implementation(libs.play.services.auth)
    // On-device photo text recognition (V3 §6.3, decision 11-2: Play services downloads the model).
    implementation(libs.mlkit.text.korean)
    // Safe tar.bz2 extraction for downloaded on-device transcription models.
    implementation(libs.commons.compress)
    // sherpa-onnx on-device transcription runtime (static-linked ONNX Runtime, no Maven coordinates).
    implementation(files(sherpaAar))

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    // Executes the Room migrations on a real SQLite engine in JVM tests.
    testImplementation(libs.sqlite.jdbc)

    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}

// The voice embedding instrumentation test reads the synthetic signal and golden vectors from these test resources.
android.sourceSets.getByName("androidTest").assets.srcDir("$projectDir/src/test/resources")
// The voice threshold report is measured on a device and checked on the JVM. Test code only.
listOf("test", "androidTest").forEach { android.sourceSets.getByName(it).java.srcDir("$projectDir/src/sharedTest/java") }

// Rust decode core (android/rust/kirok-audio, R1): cargo-ndk builds libkirok_audio.so per shipped ABI into
// build/rustJniLibs, which is packaged like any jniLibs folder. Needs rustup targets aarch64-linux-android and
// armv7-linux-androideabi plus `cargo install cargo-ndk`. -Pkirok.rust=false skips it; the app then decodes with
// MediaCodec only (RustAudio.available is false).
val rustCrate = rootProject.file("rust/kirok-audio")
val rustJniLibs = layout.buildDirectory.dir("rustJniLibs")
val rustEnabled = (findProperty("kirok.rust") as String?) != "false"
// Panic messages embed source paths. Everything below the builder's own folders gets a neutral name, so that no local
// path (user name) ends up in the APK. The folders are asked from the environment: nothing here is specific to one PC.
val rustPathFlags: List<String> = run {
    val home = System.getProperty("user.home")
    fun dir(env: String, default: String) = System.getenv(env)?.takeIf { it.isNotBlank() } ?: "$home/$default"
    // rustc uses the last matching prefix: the general one first.
    listOf(
        home to "/home",
        rootProject.projectDir.parent to "/kirok",
        dir("CARGO_HOME", ".cargo") to "/cargo",
        dir("RUSTUP_HOME", ".rustup") to "/rustup",
    ).flatMap { (path, name) -> listOf(path, File(path).canonicalPath).distinct().map { "--remap-path-prefix=$it=$name" } }
}
val buildRustAudio = tasks.register<Exec>("buildRustAudio") {
    onlyIf { rustEnabled }
    inputs.property("rustPathFlags", rustPathFlags)
    workingDir = rustCrate
    inputs.dir(rustCrate.resolve("src"))
    inputs.dir(rootProject.file("rust/tinyasr"))
    inputs.file(rustCrate.resolve("Cargo.toml"))
    inputs.file(rustCrate.resolve("Cargo.lock"))
    outputs.dir(rustJniLibs)
    val ndk = System.getenv("ANDROID_NDK_HOME")
        ?: android.sdkDirectory.resolve("ndk").listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }?.path
    if (ndk != null) environment("ANDROID_NDK_HOME", ndk)
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "-t", "armeabi-v7a", "-P", "33",
        "-o", rustJniLibs.get().asFile.path, "build", "--release", "--locked", "-j", "3",
    )
    // Cargo reads flags from one source only, the environment first. Flags set there are kept and extended; otherwise
    // they are given per target. The linker and the 16 KB page size do not depend on them: cargo-ndk passes its own.
    val separator = "\u001f"
    val own = System.getenv("CARGO_ENCODED_RUSTFLAGS")?.split(separator)
        ?: System.getenv("RUSTFLAGS")?.split(" ")
    inputs.property("rustOwnFlags", own.orEmpty())
    if (own != null) environment("CARGO_ENCODED_RUSTFLAGS", (own.filter { it.isNotBlank() } + rustPathFlags).joinToString(separator))
    else for (target in listOf("aarch64-linux-android", "armv7-linux-androideabi")) {
        args("--config", "target.$target.rustflags=[${rustPathFlags.joinToString(",") { "'$it'" }}]")
    }
}
// Only registered when enabled, so a .so left in build/rustJniLibs by an earlier build is not packaged.
if (rustEnabled) android.sourceSets.getByName("main").jniLibs.srcDir(rustJniLibs)
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach { dependsOn(buildRustAudio) }
