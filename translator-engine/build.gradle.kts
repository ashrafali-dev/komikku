// KMK -->
// Translator engine: Ashraf's manga translation pipeline (bubble detection,
// OCR, cleaning, placement, chatbot bridge) as a self-contained library
// module. Ported from ~/workspace/manga-translator/pipeline; package name
// kept as com.mangatranslator.pipeline so the port is a move, not a rename.
//
// Models are NOT bundled: they download on demand into app-private storage
// with SHA-256 verification (see ModelStore.kt). Only the small OCR charset
// text files ship as assets.
//
// SDK/Java/Kotlin levels come from the Komikku convention plugins
// (minSdk 26, compileSdk 37.2, JVM 17, Kotlin 2.4) instead of the values the
// standalone pipeline module pinned (compileSdk 34, minSdk 24).

plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)
}

android {
    namespace = "com.mangatranslator.pipeline"

    defaultConfig {
        // ONNX Runtime's Java classes are called from JNI and its AAR ships
        // no consumer rules, so R8 must be told to keep them (release/foss/
        // preview builds minify).
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    // Pinned: 1.21.1's AAR still ships armeabi-v7a (verified in the AAR:
    // jni/armeabi-v7a/libonnxruntime.so, ~13 MB; also arm64-v8a, x86,
    // x86_64). Ashraf's phone is armv7. Do not bump without re-checking the
    // ABIs in the AAR — later versions have dropped 32-bit before.
    // Literal coordinate (not the version catalog) so this module can land
    // without touching gradle/libs.versions.toml; move it there if preferred.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.21.1")

    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
// KMK <--
