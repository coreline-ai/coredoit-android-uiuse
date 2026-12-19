import java.security.MessageDigest

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

val networkProbeEnabled = providers.gradleProperty("coredoitNetworkProbe").orNull == "true"
val networkSource = layout.projectDirectory.dir("../../network")
val probeLibs = layout.buildDirectory.dir("generated/coredoitNetworkProbe/jniLibs")

if (networkProbeEnabled) {
    val binary = networkSource.file("build/coredoit-tsnet-android-arm64").asFile
    val expected = "359f92b16b122f1e950dc8d97924493d957763c7a64f9f2df123d7b92e0d7a3c"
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

android {
    namespace = "com.coredoit.coredoit_android_use"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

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
        minSdk = if (providers.gradleProperty("coredoitP11").orNull == "true") 29 else 30
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    buildTypes {
        release {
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
    implementation("com.google.mediapipe:tasks-genai:0.10.24")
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
    systemProperty("sun.net.http.allowRestrictedHeaders", "true")
}
