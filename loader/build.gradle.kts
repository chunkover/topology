plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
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
