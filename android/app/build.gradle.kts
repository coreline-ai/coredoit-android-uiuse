import java.security.MessageDigest

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

val networkProbeEnabled = providers.gradleProperty("coredoitNetworkProbe").orNull == "true"
// Running Gradle directly otherwise falls back to Flutter's 1.0 (1).
val releaseVersion = providers.fileContents(rootProject.layout.projectDirectory.file("../pubspec.yaml"))
    .asText.map { text ->
        Regex("""(?m)^version: ([0-9]+[.][0-9]+[.][0-9]+)[+]([1-9][0-9]*)[ \t]*$""")
            .find(text)?.groupValues ?: error("pubspec version must be major.minor.patch+build")
    }.get()
val networkSource = layout.projectDirectory.dir("../../network")
val probeLibs = layout.buildDirectory.dir("generated/coredoitNetworkProbe/jniLibs")

if (networkProbeEnabled) {
    val binary = networkSource.file("build/coredoit-tsnet-android-arm64").asFile
    val expected = "1f663b411236682050b05962635c0655ad181f85487d4d5052f6a7ffa0ad09e3"
    val stage = tasks.register<Sync>("stageCoredoitNetworkProbe") {
        inputs.property("expectedDigest", expected)
        inputs.file(binary)
        from(binary) {
            into("arm64-v8a")
            rename { "libcoredoit_tsnet.so" }
        }
        into(probeLibs)
        doFirst {
            val digest = MessageDigest.getInstance("SHA-256").digest(binary.readBytes())
            check(digest.joinToString("") { "%02x".format(it) } == expected) {
                "Unverified tsnet executable. Rebuild using network/build.sh."
            }
        }
    }
    tasks.named("preBuild").configure { dependsOn(stage) }
}

// Reject distribution variants under the legacy lab flag; never fall back to
// a more permissive product policy for a requested restricted build.
androidComponents.beforeVariants { variant ->
    if (providers.gradleProperty("coredoitP11").orNull == "true" && variant.buildType != "debug")
        variant.enable = false
}

android {
    namespace = "com.coredoit.coredoit_android_use"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    // Device-lab entry points never ship in the standard engine.
    val lab = providers.gradleProperty("coredoitP11").orNull == "true"
    if (lab) {
        sourceSets["debug"].java.srcDirs("src/debug/trial", "src/debug/policy")
    } else {
        sourceSets["debug"].java.srcDir("src/standard/kotlin")
        sourceSets["testDebug"].java.srcDir("src/debug/policy")
    }
    sourceSets.matching { it.name == "profile" || it.name == "release" }.all {
        java.srcDir("src/standard/kotlin")
    }
    sourceSets["testRelease"].java.srcDir("src/debug/policy")
    sourceSets["test"].java.srcDir("src/sharedTest/kotlin")
    sourceSets["androidTest"].java.srcDir("src/sharedTest/kotlin")
    sourceSets["androidTest"].java.srcDir("src/sharedDeviceTest/kotlin")
    // Standard APKs include neither the launcher nor the executable.
    sourceSets[if (networkProbeEnabled) "main" else "androidTest"].java.srcDir(networkSource.dir("kotlin"))
    if (networkProbeEnabled) {
        sourceSets["main"].jniLibs.srcDir(probeLibs.get().asFile)
        packaging.jniLibs.useLegacyPackaging = true
        packaging.jniLibs.keepDebugSymbols.add("**/libcoredoit_tsnet.so")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { buildConfig = true }
    defaultConfig {
        manifestPlaceholders["usbApprovalEnabled"] = (!networkProbeEnabled).toString()
        buildConfigField("boolean", "P11_FIXTURE_PRIVATE",
            (networkProbeEnabled && providers.gradleProperty("coredoitP11").orNull == "true").toString())
        buildConfigField("boolean", "P11_FIXTURE_USB",
            (!networkProbeEnabled && providers.gradleProperty("coredoitP11").orNull == "true").toString())
        for (provider in listOf("GEMINI", "GROK")) {
            val id = project.findProperty("COREDOIT_${provider}_ID")?.toString().orEmpty()
            val redirect = project.findProperty("COREDOIT_${provider}_REDIRECT")?.toString().orEmpty()
            require(id.isEmpty() == redirect.isEmpty())
            if (id.isNotEmpty()) {
                require(id.matches(Regex("[A-Za-z0-9._~-]{1,256}")))
                require(redirect.matches(Regex("https://[a-zA-Z0-9.-]+/[a-zA-Z0-9._~/-]+")))
            }
            buildConfigField("String", "${provider}_ID", "\"$id\"")
            buildConfigField("String", "${provider}_REDIRECT", "\"$redirect\"")
        }
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "com.coredoit.coredoit_android_use"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = flutter.targetSdkVersion
        versionCode = releaseVersion[2].toInt()
        versionName = releaseVersion[1]
        buildConfigField("boolean", "NETWORK_EDITION", networkProbeEnabled.toString())
    }

    buildTypes {
        release {
            proguardFiles("runtime-reflection.pro")
            // TODO: Add your own signing config for the release build.
            // Signing with the debug keys for now, so `flutter run --release` works.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("androidx.work:work-runtime:2.10.1")
    if (providers.gradleProperty("coredoitP11").orNull == "true") {
        implementation("com.google.mediapipe:tasks-genai:0.10.24")
    }
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    implementation("io.modelcontextprotocol:kotlin-sdk-server:0.10.0")
    implementation("io.ktor:ktor-server-cio:3.2.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.2.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.2.3")
}

// Allow the JVM test client to send the same Origin header as the smoke CLI.
tasks.withType<Test>().configureEach {
    inputs.property("batchWire", System.getenv("COREDOIT_BATCH_WIRE") == "1")
    inputs.files(rootProject.fileTree("../tool/smoke") {
        include("batch_wire.py", "trust_wire.py", "private_pair.py", "*.json", "usb_session.py", "mcp_smoke.py")
    })
    inputs.files(rootProject.fileTree("../network") { include("**/*.go", "**/tools.json"); exclude("build/**") })
    systemProperty("sun.net.http.allowRestrictedHeaders", "true")
}
