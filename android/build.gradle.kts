allprojects {
    repositories {
        google()
        mavenCentral()
    }
}

val p11 = providers.gradleProperty("coredoitP11").orNull == "true"
val networkProbe = providers.gradleProperty("coredoitNetworkProbe").orNull == "true"
val newBuildDir: Directory =
    rootProject.layout.buildDirectory
        .dir(when {
            p11 && networkProbe -> "../../build/p11-network"
            p11 -> "../../build/p11"
            else -> "../../build"
        })
        .get()
rootProject.layout.buildDirectory.value(newBuildDir)

subprojects {
    val newSubprojectBuildDir: Directory = newBuildDir.dir(project.name)
    project.layout.buildDirectory.value(newSubprojectBuildDir)
}
subprojects {
    project.evaluationDependsOn(":app")
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
