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

val nativeOs = System.getProperty("os.name").lowercase()
val nativeArch = System.getProperty("os.arch").lowercase()
val nativeLibraryName = when {
    nativeOs.contains("win") && nativeArch in setOf("amd64", "x86_64") -> "topology_abi.dll"
    nativeOs.contains("linux") && nativeArch in setOf("amd64", "x86_64") -> "libtopology_abi.so"
    nativeOs.contains("mac") && nativeArch in setOf("aarch64", "arm64") -> "libtopology_abi.dylib"
    else -> throw GradleException("Topology native ABI does not yet support build host $nativeOs/$nativeArch")
}
val nativeLibraryFile = rootProject.layout.projectDirectory.file("target/release/$nativeLibraryName")
val buildNativeAbi by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the platform-native Topology ABI library."
    workingDir = rootProject.projectDir
    commandLine("cargo", "build", "--release", "-p", "topology-abi")
    inputs.files(fileTree(rootProject.projectDir.resolve("native")) { include("**/*.rs", "**/Cargo.toml") })
    inputs.file(rootProject.file("Cargo.toml"))
    outputs.file(nativeLibraryFile)
}

tasks.processResources {
    dependsOn(buildNativeAbi)
    from(nativeLibraryFile) {
        into("META-INF/topology/native")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}
