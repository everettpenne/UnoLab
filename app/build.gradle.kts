plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing: the Uno Lab key, from these four variables (see scripts/release-signed.sh). Without them a release build is signed with the
// debug key, for local use only.
val releaseVariables = listOf("UNOLAB_RELEASE_STORE_FILE", "UNOLAB_RELEASE_STORE_PASSWORD", "UNOLAB_RELEASE_KEY_ALIAS", "UNOLAB_RELEASE_KEY_PASSWORD")
val releaseValues = releaseVariables.associateWith { System.getenv(it)?.takeIf { v -> v.isNotBlank() } }
val releaseSigning = releaseValues.values.all { it != null }

// Dictation's speech model, put in the APK: "base" (more accurate, about 140 MB) or "tiny" (about 44 MB). scripts/fetch-speech.sh fetches
// both, with sherpa-onnx's libraries and the voice-activity model, into third_party/speech (git-ignored); the build stops if they are missing.
val speechModel = "base"
val speech = rootProject.file("third_party/speech")

android {
    namespace = "com.everettpenne.unolab"
    compileSdk = 36
    ndkVersion = "26.3.11579264"
    defaultConfig {
        applicationId = "com.everettpenne.unolab"
        minSdk = 31
        targetSdk = 36
        versionCode = 13
        versionName = "0.3.10"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
    }
    signingConfigs {
        if (releaseSigning) create("unolab") {
            storeFile = file(releaseValues.getValue("UNOLAB_RELEASE_STORE_FILE")!!)
            storePassword = releaseValues.getValue("UNOLAB_RELEASE_STORE_PASSWORD")
            keyAlias = releaseValues.getValue("UNOLAB_RELEASE_KEY_ALIAS")
            keyPassword = releaseValues.getValue("UNOLAB_RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        // Inference is unusably slow in a debuggable build, so the debug build is not debuggable and its native code is optimised.
        getByName("debug") { isDebuggable = false; isJniDebuggable = false; externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } } }
        getByName("release") { isMinifyEnabled = false; signingConfig = signingConfigs.getByName(if (releaseSigning) "unolab" else "debug") }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildFeatures { compose = true; aidl = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging { jniLibs { useLegacyPackaging = false } }
    sourceSets {
        getByName("main") { assets.srcDir(speech.resolve("assets-$speechModel")); jniLibs.srcDir(speech.resolve("jniLibs")) }
        // The test WAV that comes with the Moonshine archive (24 kHz); the instrumented test's own clips are in src/androidTest/assets.
        getByName("androidTest") { assets.srcDir(speech.resolve("test-wavs/$speechModel")) }
    }
    // The models are read through the AssetManager: stored uncompressed, they are read straight out of the APK.
    androidResources { noCompress += listOf("onnx", "ort", "txt") }
}

// Stops a build (not the unit tests) that would have no dictation in it, rather than shipping one that answers "no speech model".
val checkSpeech by tasks.registering {
    val needed = listOf("jniLibs/arm64-v8a/libsherpa-onnx-jni.so", "jniLibs/arm64-v8a/libonnxruntime.so",
        "assets-$speechModel/speech/silero_vad.onnx", "assets-$speechModel/speech/moonshine/encoder_model.ort",
        "assets-$speechModel/speech/moonshine/decoder_model_merged.ort", "assets-$speechModel/speech/moonshine/tokens.txt").map { speech.resolve(it) }
    doLast {
        val missing = needed.filter { !it.isFile }
        if (missing.isNotEmpty()) throw GradleException("Dictation's speech files are missing (${missing.joinToString { it.name }}). " +
            "Run scripts/fetch-speech.sh once, then build again.")
    }
}
tasks.matching { it.name.matches(Regex("merge.*(Assets|JniLibFolders)")) }.configureEach { dependsOn(checkSpeech) }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests: the SDK stub throws "not mocked", and the planner reads its request with it.
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
