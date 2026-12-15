plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation("org.ow2.asm:asm:9.9")
    implementation("org.ow2.asm:asm-tree:9.9")
    testImplementation(kotlin("test"))
}

val linuxNativeAbi = rootProject.layout.projectDirectory
    .file("target/release/libtopology_abi.so")
    .asFile

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")

    // CI builds the Linux cdylib before running tests. Local JVM-only builds
    // can still run the unit suite without a native artifact.
    if (linuxNativeAbi.isFile) {
        systemProperty("topology.native.library", linuxNativeAbi.absolutePath)
    }
}
