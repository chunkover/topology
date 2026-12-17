plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("net.fabricmc.fabric-loom") version "1.19.7" apply false
}

allprojects {
    group = "dev.chunkover.topology"
    version = "0.1.0-SNAPSHOT"

    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://repo.papermc.io/repository/maven-public/")
        mavenCentral()
    }
}
