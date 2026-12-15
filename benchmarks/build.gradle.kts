plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(project(":loader"))
}

application {
    mainClass.set("dev.chunkover.topology.benchmarks.WorkloadSchedulingBenchmarkKt")
}
