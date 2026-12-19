plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.coredoit.fixture"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.coredoit.fixture"
        minSdk = if (providers.gradleProperty("coredoitP11").orNull == "true") 29 else 30
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        create("sibling") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".other"
        }
    }
    sourceSets["androidTest"].java.srcDirs("../app/src/sharedTest/kotlin", "../app/src/sharedDeviceTest/kotlin")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }

dependencies {
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}
