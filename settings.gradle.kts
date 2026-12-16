pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "topology"
include(":loader", ":fabric", ":benchmarks", ":native-distribution")
