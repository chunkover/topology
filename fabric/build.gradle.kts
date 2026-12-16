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

// Native binaries are built once per target OS in CI and merged into the
// distributable JAR. A normal user never needs Rust or Cargo installed.
val bundledNativeDirectory = layout.buildDirectory.dir("native")
tasks.processResources {
    from(bundledNativeDirectory) {
        into("META-INF/topology/native")
    }
}

// Optional convenience for contributors building from source on their own
// machine. This is opt-in and is not part of the normal Gradle build.
val buildLocalNativeAbi by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the host-platform Topology ABI for local development."
    onlyIf { providers.gradleProperty("topology.buildNative").orNull == "true" }
    workingDir = rootProject.projectDir
    commandLine("cargo", "build", "--release", "-p", "topology-abi")
    doLast {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val fileName = when {
            os.contains("win") && arch in setOf("amd64", "x86_64") -> "topology_abi.dll"
            os.contains("linux") && arch in setOf("amd64", "x86_64") -> "libtopology_abi.so"
            os.contains("mac") && arch in setOf("aarch64", "arm64") -> "libtopology_abi.dylib"
            else -> throw GradleException("Unsupported native build host: $os/$arch")
        }
        val source = rootProject.layout.projectDirectory.file("target/release/$fileName").asFile
        val destination = bundledNativeDirectory.get().file(fileName).asFile
        check(source.isFile) { "Cargo did not produce the expected native library: $source" }
        destination.parentFile.mkdirs()
        source.copyTo(destination, overwrite = true)
    }
}

tasks.processResources {
    dependsOn(buildLocalNativeAbi)
}

val verifyBundledNativeAbi by tasks.registering {
    group = "verification"
    description = "Ensures the distributable JAR contains the native ABI for the current host."
    dependsOn(tasks.processResources)
    doLast {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val fileName = when {
            os.contains("win") && arch in setOf("amd64", "x86_64") -> "topology_abi.dll"
            os.contains("linux") && arch in setOf("amd64", "x86_64") -> "libtopology_abi.so"
            os.contains("mac") && arch in setOf("aarch64", "arm64") -> "libtopology_abi.dylib"
            else -> throw GradleException("No bundled native ABI target for $os/$arch")
        }
        val packagedLibrary = layout.buildDirectory
            .file("resources/main/META-INF/topology/native/$fileName")
            .get()
            .asFile
        check(packagedLibrary.isFile && packagedLibrary.length() > 0L) {
            "Missing bundled native ABI: $packagedLibrary. " +
                "Download the CI native artifacts into fabric/build/native, " +
                "or build locally with -Ptopology.buildNative=true."
        }
    }
}

tasks.named("jar") {
    dependsOn(verifyBundledNativeAbi)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}
