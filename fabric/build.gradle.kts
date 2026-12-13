plugins {
    kotlin("jvm")
    id("net.fabricmc.fabric-loom")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    minecraft("com.mojang:minecraft:26.4")
    add("modImplementation", "net.fabricmc:fabric-loader:0.20.1")
    add("modImplementation", "net.fabricmc.fabric-api:fabric-api:0.169.3+26.4")
    add("modImplementation", "net.fabricmc:fabric-language-kotlin:1.14.4+kotlin.2.5.0")

    // The platform-neutral Kotlin lifecycle/FFM layer is nested into the mod.
    include(implementation(project(":loader"))!!)
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}
