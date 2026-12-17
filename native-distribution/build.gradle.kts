import org.gradle.api.publish.maven.MavenPublication
import org.gradle.jvm.tasks.Jar
import java.security.MessageDigest

plugins {
    `maven-publish`
}

group = "dev.chunkover.topology"
version = providers.gradleProperty("topologyNativeVersion").orElse("0.1.0").get()

val nativeClassifier = providers.gradleProperty("nativeClassifier").orElse("local")
val nativeLibraryFile = providers.gradleProperty("nativeLibraryFile")
val nativeEntryName = nativeClassifier.map { classifier ->
    when (classifier) {
        "windows-x86_64" -> "topology_abi-windows-x86_64.dll"
        "linux-x86_64" -> "libtopology_abi-linux-x86_64.so"
        "linux-aarch64" -> "libtopology_abi-linux-aarch64.so"
        "macos-aarch64" -> "libtopology_abi-macos-aarch64.dylib"
        "macos-x86_64" -> "libtopology_abi-macos-x86_64.dylib"
        else -> throw GradleException("Unsupported Topology native classifier: $classifier")
    }
}

val nativeJar by tasks.registering(Jar::class) {
    archiveBaseName.set("topology-native")
    archiveVersion.set(project.version.toString())
    archiveClassifier.set(nativeClassifier)
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true

    from(nativeLibraryFile.map { file(it) }) {
        rename { nativeEntryName.get() }
    }

    doFirst {
        val input = nativeLibraryFile.orNull
            ?: throw GradleException("Pass -PnativeLibraryFile=<built native library path>")
        if (!file(input).isFile) {
            throw GradleException("Native library does not exist: $input")
        }
        if (nativeClassifier.get() == "local") {
            throw GradleException("Pass -PnativeClassifier=<os-cpu classifier>")
        }
        nativeEntryName.get()
    }
}

val nativeChecksumFile = layout.buildDirectory.file(
    providers.provider {
        "publications/nativeRuntime/topology-native-${project.version}-${nativeClassifier.get()}.jar.sha256"
    },
)

val nativeChecksum by tasks.registering {
    dependsOn(nativeJar)
    outputs.file(nativeChecksumFile)

    doLast {
        val archive = nativeJar.get().archiveFile.get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        archive.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val checksum = nativeChecksumFile.get().asFile
        checksum.parentFile.mkdirs()
        checksum.writeText("$hash  ${archive.name}\n")
    }
}

publishing {
    publications {
        create<MavenPublication>("nativeRuntime") {
            groupId = "dev.chunkover.topology"
            artifactId = "topology-native"
            version = project.version.toString()
            artifact(nativeJar)
            artifact(nativeChecksumFile) {
                builtBy(nativeChecksum)
                classifier = nativeClassifier.get()
                extension = "jar.sha256"
            }
            pom {
                name.set("Topology Native Runtime")
                description.set("Platform-specific native runtime for Minecraft Topology")
                url.set("https://github.com/chunkover/topology")
                licenses {
                    license {
                        name.set("MIT OR Apache-2.0")
                        url.set("https://opensource.org/license/mit")
                    }
                }
            }
        }
    }

    repositories {
        maven {
            name = "topologyNative"
            url = uri(
                providers.gradleProperty("topologyNativeRepositoryUrl")
                    .orElse("https://repo.maven.apache.org/maven2")
                    .get(),
            )
            val repositoryUsername = providers.gradleProperty("topologyNativeRepositoryUsername").orNull
            val repositoryPassword = providers.gradleProperty("topologyNativeRepositoryPassword").orNull
            if (!repositoryUsername.isNullOrBlank() && !repositoryPassword.isNullOrBlank()) {
                credentials {
                    username = repositoryUsername
                    password = repositoryPassword
                }
            }
        }
    }
}
