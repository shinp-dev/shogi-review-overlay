import java.io.File
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val isPersonalReview = providers.gradleProperty("personalReview").isPresent
val isSingleMoveTrial = providers.gradleProperty("singleMoveTrial").isPresent
val isQuestPreview = providers.gradleProperty("questPreview").isPresent
val reviewBookAssets = layout.buildDirectory.dir("generated/reviewBook/assets")

android {
    namespace = "com.shinpstudio.shogireviewoverlay"
    compileSdk = 37
    defaultConfig {
        applicationId = if (isPersonalReview) "com.shinpstudio.shogireviewoverlay.personal" else if (isSingleMoveTrial)
            "com.shinpstudio.shogireviewoverlay.onemovetrial" else if (isQuestPreview)
            "com.shinpstudio.shogireviewoverlay.queststabilitypreview" else "com.shinpstudio.shogireviewoverlay"
        manifestPlaceholders["reviewInputEnabled"] = if (isPersonalReview || isSingleMoveTrial) "true" else "false"
        manifestPlaceholders["reviewAppName"] = if (isPersonalReview) "\u5c06\u68cb\u30ec\u30d3\u30e5\u30fc" else
            if (isSingleMoveTrial) "将棋レビュー 1手テスト" else if (isQuestPreview) "将棋クエスト レビュー（安定判定検証）" else "@string/app_name"
        minSdk = 29
        targetSdk = 35
        versionCode = 44
        versionName = "0.4.40"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.getByName("main").assets.directories.add(reviewBookAssets.get().asFile.absolutePath)
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += listOf("**/libshogi_engine.so", "**/libshogi_11mini.so")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// The ARM64 executable is a tracked, prebuilt artifact. No NDK, upstream
// download, or native compilation is required for ordinary APK builds.
val engine = file("src/main/jniLibs/arm64-v8a/libshogi_engine.so")
val engineDigest = rootProject.file("third_party/YaneuraOu.arm64.sha256")
val verifyYaneuraOu = tasks.register("verifyYaneuraOu") {
    group = "verification"
    description = "Verify the vendored ARM64 YaneuraOu executable"
    inputs.files(engine, engineDigest)
    doLast {
        check(engine.isFile && engineDigest.isFile) { "Vendored engine missing; obtain a complete checkout" }
        val bytes = engine.readBytes()
        check(bytes.size >= 64 &&
            bytes.sliceArray(0..5).contentEquals(byteArrayOf(127, 69, 76, 70, 2, 1)) &&
            bytes.sliceArray(16..19).contentEquals(byteArrayOf(3, 0, 183.toByte(), 0))
        ) { "Vendored engine is not an ARM64 PIE executable" }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest == engineDigest.readText().trim()) { "Vendored engine SHA-256 mismatch" }
    }
}
tasks.configureEach {
    if (name == "preBuild" ||
        (name.startsWith("merge") && (name.endsWith("JniLibFolders") ||
            name.endsWith("NativeLibs")))) {
        dependsOn(verifyYaneuraOu)
    }
}

// The opening book is prepared at build time, never downloaded on a device.
val prepareReviewBook = tasks.register<Exec>("prepareReviewBook") {
    group = "build"
    description = "Prepare the pinned, verified opening book for every APK"
    val prepare = rootProject.file("tools/prepare_review_book.py")
    val converter = rootProject.file("tools/convert_review_book.py")
    inputs.files(prepare, converter)
    providers.environmentVariable("SHOGI_LAB_BOOK_SQLITE").orNull?.let { inputs.file(it) }

    outputs.dir(reviewBookAssets)
    workingDir(rootProject.projectDir)
    val python = providers.environmentVariable("SHOGI_BOOK_PYTHON").orElse("python")
    commandLine(python.get(), prepare.absolutePath, reviewBookAssets.get().asFile.absolutePath)
}
tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("merge") && name.endsWith("Assets"))) {
        dependsOn(prepareReviewBook)
    }
}
