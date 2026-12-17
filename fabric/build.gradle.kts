plugins {
    kotlin("jvm")
    id("net.fabricmc.fabric-loom")
}

kotlin {
    jvmToolchain(25)
}

fabricApi {
    configureTests {
        createSourceSet = true
        modId = "topology-gametest"
        enableGameTests = true
        enableClientGameTests = false
        // Deliberately do not set eula=true. A developer must accept the
        // Minecraft EULA themselves before running the GameTest server.
    }
}

dependencies {
    testImplementation(kotlin("test"))
    minecraft("com.mojang:minecraft:26.4")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc.fabric-api:fabric-api:0.169.3+26.4")
    implementation("net.fabricmc:fabric-language-kotlin:1.14.4+kotlin.2.5.0")

    // The platform-neutral Kotlin lifecycle/FFM layer is nested into the mod.
    include(implementation(project(":loader"))!!)
}

// The primary Fabric mod JAR stays platform-neutral. Each Rust cdylib is
// distributed in a separate platform-classifier native JAR and extracted
// before System.load; artifact hosting is intentionally provider-neutral.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}


// Release automation may inject the completed manifest after artifact hosting has
// returned immutable direct-download URLs and SHA-512 values. It is never
// synthesized from guessed CDN URL patterns.
val topologyNativeManifestFile = providers.gradleProperty("topologyNativeManifestFile")
tasks.processResources {
    topologyNativeManifestFile.orNull?.let { manifestPath ->
        val manifest = file(manifestPath)
        if (!manifest.isFile) {
            throw GradleException("Native runtime manifest does not exist: $manifestPath")
        }
        from(manifest) {
            rename { "topology-native-manifest.properties" }
        }
    }
}
