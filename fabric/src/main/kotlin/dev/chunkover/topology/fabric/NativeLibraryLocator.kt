package dev.chunkover.topology.fabric

import net.fabricmc.loader.api.FabricLoader
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Resolves a platform-specific native artifact from a Maven-compatible repository.
 *
 * The repository URL is configurable with -Dtopology.native.repository.
 * Artifacts use standard Maven coordinates and classifiers; no GitHub Release
 * API or GitHub-specific asset naming is involved in runtime resolution.
 */
internal object NativeLibraryLocator {
    private const val GROUP_PATH = "dev/chunkover/topology"
    private const val ARTIFACT_ID = "topology-native"
    private const val NATIVE_VERSION = "0.1.0"
    private const val DEFAULT_REPOSITORY = "https://repo.maven.apache.org/maven2"
    private const val REPOSITORY_PROPERTY = "topology.native.repository"
    private const val MAX_ARTIFACT_BYTES = 128L * 1024 * 1024
    private const val CONNECT_TIMEOUT_MILLIS = 10_000
    private const val READ_TIMEOUT_MILLIS = 30_000

    fun resolve(overrideProperty: String): Path {
        val override = System.getProperty(overrideProperty)?.takeIf { it.isNotBlank() }
        if (override != null) {
            val path = Path.of(override).toAbsolutePath().normalize()
            require(Files.isRegularFile(path)) {
                "Topology native library override does not exist or is not a file: $path"
            }
            return path
        }

        val (assetName, suffix) = platformLibrary()
        val classifier = platformClassifier()
        val repository = normalizeRepository(
            System.getProperty(REPOSITORY_PROPERTY)?.takeIf { it.isNotBlank() } ?: DEFAULT_REPOSITORY,
        )
        val artifactName = "$ARTIFACT_ID-$NATIVE_VERSION-$classifier.jar"
        val artifactUrl = "$repository/$GROUP_PATH/$ARTIFACT_ID/$NATIVE_VERSION/$artifactName"
        val checksumUrl = "$artifactUrl.sha256"
        val cacheDirectory = FabricLoader.getInstance().gameDir
            .resolve("topology")
            .resolve("native")
            .resolve("$ARTIFACT_ID-$NATIVE_VERSION")
            .resolve(classifier)
        Files.createDirectories(cacheDirectory)
        val destination = cacheDirectory.resolve(assetName)
        val cachedArtifact = cacheDirectory.resolve(artifactName)

        if (Files.isRegularFile(destination) && Files.isRegularFile(cachedArtifact) &&
            sha256(cachedArtifact) == readExpectedChecksum(checksumUrl, cacheDirectory, artifactName, cachedArtifact) &&
            sha256(destination) == sha256Entry(cachedArtifact, assetName)
        ) {
            return destination
        }

        Files.deleteIfExists(destination)
        val temporaryArtifact = Files.createTempFile(cacheDirectory, "topology-native-", ".jar")
        val temporaryLibrary = Files.createTempFile(cacheDirectory, "topology-native-", suffix)
        try {
            java.util.logging.Logger.getLogger("Topology").info(
                "Resolving native runtime $GROUP_PATH:$ARTIFACT_ID:$NATIVE_VERSION:$classifier from $repository",
            )
            download(artifactUrl, temporaryArtifact, MAX_ARTIFACT_BYTES)
            val expectedArtifactHash = readExpectedChecksum(checksumUrl, cacheDirectory, artifactName)
            check(sha256(temporaryArtifact) == expectedArtifactHash) {
                "Downloaded Topology native artifact failed SHA-256 verification"
            }
            extractLibrary(temporaryArtifact, assetName, temporaryLibrary)
            Files.move(
                temporaryArtifact,
                cachedArtifact,
                StandardCopyOption.REPLACE_EXISTING,
            )
            moveIntoPlace(temporaryLibrary, destination)
            return destination
        } catch (failure: Throwable) {
            Files.deleteIfExists(temporaryArtifact)
            Files.deleteIfExists(temporaryLibrary)
            throw IllegalStateException(
                "Unable to obtain the Topology native ABI for ${platformKey()} from $repository. " +
                    "Check the repository configuration or set -D$overrideProperty=<absolute library path>.",
                failure,
            )
        }
    }

    internal fun artifactPath(
        repository: String,
        groupPath: String,
        artifactId: String,
        version: String,
        classifier: String,
    ): String {
        val fileName = "$artifactId-$version-$classifier.jar"
        return "${normalizeRepository(repository)}/${groupPath.trim('/')}/$artifactId/$version/$fileName"
    }

    internal fun parseSha256(value: String): String {
        val hash = value.trim().split(Regex("\\s+"), limit = 2).first().lowercase()
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256 checksum response" }
        return hash
    }

    private fun readExpectedChecksum(
        url: String,
        cacheDirectory: Path,
        artifactName: String,
        artifactToVerify: Path? = null,
    ): String {
        val cached = cacheDirectory.resolve("$artifactName.sha256")
        if (Files.isRegularFile(cached)) {
            try {
                val expected = parseSha256(Files.readString(cached))
                if (artifactToVerify == null || sha256(artifactToVerify) == expected) {
                    return expected
                }
            } catch (_: IllegalArgumentException) {
                // A malformed or stale cached sidecar must not poison future resolution.
            }
            Files.deleteIfExists(cached)
        }
        val temporary = Files.createTempFile(cacheDirectory, "topology-checksum-", ".tmp")
        try {
            download(url, temporary, 1024)
            val hash = parseSha256(Files.readString(temporary))
            Files.move(temporary, cached, StandardCopyOption.REPLACE_EXISTING)
            return hash
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun extractLibrary(artifact: Path, assetName: String, destination: Path) {
        ZipFile(artifact.toFile()).use { zip ->
            val entry = zip.getEntry(assetName)
                ?: error("Native Maven artifact does not contain expected entry $assetName")
            check(!entry.isDirectory && entry.size in 1..MAX_ARTIFACT_BYTES) {
                "Native Maven artifact contains an invalid library entry"
            }
            zip.getInputStream(entry).use { input ->
                BufferedInputStream(input).use { source ->
                    BufferedOutputStream(Files.newOutputStream(destination)).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val read = source.read(buffer)
                            if (read < 0) break
                            total += read
                            check(total <= MAX_ARTIFACT_BYTES) { "Native library exceeds size limit" }
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
        }
    }

    private fun sha256Entry(archive: Path, entryName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        ZipFile(archive.toFile()).use { zip ->
            val entry = zip.getEntry(entryName) ?: error("Cached native artifact is missing $entryName")
            zip.getInputStream(entry).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun download(url: String, destination: Path, maximumBytes: Long) {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = READ_TIMEOUT_MILLIS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "Topology-Mod/0.1.0")
        connection.setRequestProperty("Accept", "application/octet-stream")
        try {
            connection.connect()
            check(connection.responseCode in 200..299) {
                "Topology native repository returned HTTP ${connection.responseCode} for $url"
            }
            check(connection.url.protocol == "https") { "Topology native download left HTTPS" }
            val length = connection.contentLengthLong
            check(length < 0L || length <= maximumBytes) { "Topology native download exceeds size limit" }
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(Files.newOutputStream(destination)).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        check(total <= maximumBytes) { "Topology native download exceeds size limit" }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun moveIntoPlace(source: Path, destination: Path) {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun normalizeRepository(repository: String): String {
        val uri = URI(repository.trim().trimEnd('/'))
        require(uri.scheme == "https" && !uri.host.isNullOrBlank()) {
            "Topology native repository must be an HTTPS URL"
        }
        return uri.toString().trimEnd('/')
    }

    private fun platformKey(): String = platformClassifier()

    private fun platformClassifier(): String {
        val (assetName, _) = platformLibrary()
        return when {
            assetName.contains("windows") -> "windows-x86_64"
            assetName.contains("linux-x86_64") -> "linux-x86_64"
            assetName.contains("linux-aarch64") -> "linux-aarch64"
            assetName.contains("macos-aarch64") -> "macos-aarch64"
            assetName.contains("macos-x86_64") -> "macos-x86_64"
            else -> error("No Maven classifier for native asset $assetName")
        }
    }

    private fun platformLibrary(): Pair<String, String> =
        assetForPlatform(System.getProperty("os.name"), System.getProperty("os.arch"))

    internal fun assetForPlatform(osName: String, archName: String): Pair<String, String> {
        val os = osName.lowercase()
        val arch = archName.lowercase()
        return when {
            os.contains("win") && arch in setOf("amd64", "x86_64") ->
                "topology_abi-windows-x86_64.dll" to ".dll"
            os.contains("linux") && arch in setOf("amd64", "x86_64") ->
                "libtopology_abi-linux-x86_64.so" to ".so"
            os.contains("linux") && arch in setOf("aarch64", "arm64") ->
                "libtopology_abi-linux-aarch64.so" to ".so"
            os.contains("mac") && arch in setOf("aarch64", "arm64") ->
                "libtopology_abi-macos-aarch64.dylib" to ".dylib"
            os.contains("mac") && arch in setOf("amd64", "x86_64") ->
                "libtopology_abi-macos-x86_64.dylib" to ".dylib"
            else -> throw IllegalStateException(
                "Topology native ABI does not support this platform yet: $osName/$archName",
            )
        }
    }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
