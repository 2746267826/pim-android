import java.io.RandomAccessFile
import java.security.MessageDigest
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.dagger.hilt.android")
    kotlin("kapt")
    kotlin("plugin.serialization")
}

val noteEditorDirectory = rootProject.file("note-editor")
val noteEditorAssets = layout.buildDirectory.dir("generated/note-editor-assets")
val npmCommand = if (System.getProperty("os.name").startsWith("Windows")) listOf("cmd.exe", "/d", "/c", "npm.cmd") else listOf("npm")
val buildNoteEditor by tasks.registering {
    val sources = fileTree(noteEditorDirectory) {
        include("src/**", "test/**", "package.json", "package-lock.json", "build.mjs")
    }
    inputs.files(sources)
    outputs.dir(noteEditorAssets)
    doLast {
        val lock = layout.buildDirectory.file("note-editor-build.lock").get().asFile
        lock.parentFile.mkdirs()
        // CI runs unit-test and release Gradle processes concurrently in one checkout.
        RandomAccessFile(lock, "rw").use { file -> file.channel.use { channel -> channel.lock().use {
            fun fingerprint(files: List<File>): String {
                val hash = MessageDigest.getInstance("SHA-256")
                files.sortedBy { it.invariantSeparatorsPath }.forEach { input ->
                    hash.update(input.relativeTo(rootProject.projectDir).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
                    input.inputStream().use { stream ->
                        val buffer = ByteArray(8192)
                        while (true) { val n = stream.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
                    }
                }
                return hash.digest().joinToString("") { "%02x".format(it) }
            }
            val output = noteEditorAssets.get().asFile.resolve("note-editor")
            val assets = listOf("index.html", "editor.js", "editor.css", "THIRD-PARTY-NOTICES.txt").map(output::resolve)
            val stamp = noteEditorAssets.get().asFile.resolve(".verified-inputs")
            val inputHash = fingerprint(sources.files.toList())
            val current = if (assets.all { it.isFile }) "$inputHash\n${fingerprint(assets)}" else ""
            if (current.isEmpty() || !stamp.isFile || stamp.readText() != current) {
                listOf(listOf("ci", "--ignore-scripts", "--no-audit", "--no-fund"), listOf("test"), listOf("run", "build")).forEach { args ->
                    project.exec {
                        workingDir(noteEditorDirectory); commandLine(npmCommand + args)
                        environment("NOTE_EDITOR_OUT", output.absolutePath)
                    }
                }
                stamp.writeText("$inputHash\n${fingerprint(assets)}")
            }
        } } }
    }
}

val ciKeystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")
val ciKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val ciKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val ciKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
val hasCiSigning = listOf(
    ciKeystoreFile,
    ciKeystorePassword,
    ciKeyAlias,
    ciKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "com.pim.app"
    compileSdk = 36
    compileSdkMinor = 1
    defaultConfig {
        applicationId = "com.pim.app"
        minSdk = 26
        targetSdk = 34
        versionCode = System.getenv("CI_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("CI_APP_VERSION") ?: "0.0.0(local)"
        // 显示版本（给人看）：来自仓根 VERSION，由 CI 以 CI_DISPLAY_VERSION 注入。
        // versionName 保持机器号不动 —— UpdateChecker 比较的就是它的最后一段数字。
        buildConfigField(
            "String",
            "DISPLAY_VERSION",
            "\"${System.getenv("CI_DISPLAY_VERSION") ?: "0.0.0-local"}\""
        )
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        javaCompileOptions {
            annotationProcessorOptions {
                arguments["room.schemaLocation"] = "$projectDir/schemas"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.15" }
    kotlinOptions {
        jvmTarget = "17"
    }
    sourceSets.getByName("debug").assets.srcDir("$projectDir/schemas")
    sourceSets.getByName("main").assets.srcDir(noteEditorAssets)
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    signingConfigs {
        if (hasCiSigning) {
            create("ci") {
                storeFile = file(ciKeystoreFile!!)
                storePassword = ciKeystorePassword
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPassword
            }
        }
    }
    buildTypes {
        getByName("debug") {
            if (hasCiSigning) {
                signingConfig = signingConfigs.getByName("ci")
            }
        }
        getByName("release") {
            if (hasCiSigning) {
                signingConfig = signingConfigs.getByName("ci")
            }
        }
    }
}

tasks.named("preBuild") { dependsOn(buildNoteEditor) }

// The normal one-line CI summary loses the suppressed exceptions collected by
// runTest and the call site of idleUntil. Use the worker's original stack trace.
tasks.withType<Test>().configureEach {
    afterTest(KotlinClosure2<TestDescriptor, TestResult, Unit>({ test, result ->
        result.failures.forEach { failure ->
            if (failure.details.className == "kotlinx.coroutines.test.UncaughtExceptionsBeforeTest" ||
                test.className == "com.pim.app.location.service.ForegroundLocationServiceTest" ||
                test.className == "com.pim.app.recovery.RunningStateRestorerTest"
            ) {
                logger.lifecycle(failure.details.stacktrace)
            }
        }
    }))
}

kapt {
    correctErrorTypes = true
    javacOptions {
        // Ensure kapt has access to internal javac APIs for Dagger/Hilt annotation processing
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED")
        option("-J--add-opens=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":features:calendar"))

    implementation("androidx.appcompat:appcompat:1.6.1")

    implementation("com.jakewharton.timber:timber:5.0.1")

    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    // Custom PimWorkerFactory replaces @HiltWorker/HiltWorkerFactory — no androidx.hilt:hilt-work needed

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")

    implementation("androidx.compose.ui:ui:1.5.4")
    implementation("androidx.compose.material3:material3:1.1.2")
    implementation("androidx.compose.material:material-icons-extended:1.5.4")
    implementation("androidx.activity:activity-compose:1.8.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.6.2")
    implementation("androidx.lifecycle:lifecycle-process:2.6.2")
    implementation("androidx.navigation:navigation-compose:2.7.5")

    implementation("com.google.dagger:hilt-android:2.51.1")
    kapt("com.google.dagger:hilt-compiler:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.1.0")

    implementation("androidx.webkit:webkit:1.12.1")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:editor:4.6.2")
    implementation("androidx.exifinterface:exifinterface:1.3.6")

    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.work:work-testing:2.9.0")
    testImplementation("androidx.room:room-testing:2.6.1")
    testImplementation("androidx.test:core-ktx:1.5.0")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.5.4")
    androidTestImplementation("androidx.room:room-testing:2.6.1")
    // PW-07a 设备侧系统 WebView 探针（自造数据，仅 127.0.0.1 随机端口）
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.5.4")
}

// L11 acceptance needs a real `am force-stop` between the seed and recovery instrumentation
// runs. The existing connected job already owns the emulator, so extend that task instead of
// adding a workflow. The hook is CI-only and leaves local connected runs untouched.
val l11AcceptanceScript = rootProject.projectDir.parentFile.parentFile
    .resolve("scripts/qa/l11-software-acceptance.sh")
val l11HostAcceptance = tasks.register<Exec>("l11HostAcceptance") {
    group = "verification"
    description = "Run L11 software acceptance against the CI-connected emulator."
    onlyIf { System.getenv("GITHUB_ACTIONS") == "true" }
    workingDir = rootProject.projectDir
    commandLine("bash", l11AcceptanceScript.absolutePath)
}
tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach {
    finalizedBy(l11HostAcceptance)
}
