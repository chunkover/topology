plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.4.build.+")
    implementation(kotlin("stdlib"))
    implementation(project(":loader"))
}

tasks.processResources {
    filesMatching("paper-plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.jar {
    archiveBaseName.set("topology-paper")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { dependency ->
        if (dependency.isDirectory) dependency else zipTree(dependency)
    })
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
}


// Keep Paper's primary plugin archive platform-neutral while embedding the
// same verified release manifest consumed by the Fabric adapter.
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
