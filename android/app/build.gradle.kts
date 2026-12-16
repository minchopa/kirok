plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "io.github.stopthinkingman.kirok"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.stopthinkingman.kirok"
        minSdk = 33
        targetSdk = 36
        versionCode = 9
        versionName = "0.4.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "true")
            buildConfigField("String", "GITHUB_REPO", "\"Stopthinkingman/kirok\"")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SELF_UPDATE", "false")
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

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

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
    implementation(libs.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.code.scanner)
    // On-device photo text recognition (V3 §6.3, decision 11-2: Play services downloads the model).
    implementation(libs.mlkit.text.korean)
    // Local voice fingerprint runtime (models are downloaded on demand, not bundled).
    implementation(libs.onnxruntime.android)

    testImplementation(libs.junit)
    // JVM native runtime for ONNX inference tests; the Android AAR only ships Android JNI libs.
    testImplementation(libs.onnxruntime.jvm)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    // Executes the Room migrations on a real SQLite engine in JVM tests.
    testImplementation(libs.sqlite.jdbc)

    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit)
}
