package dev.chunkover.topology.loader

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Resolves the host native runtime from a release-generated manifest.
 *
 * The manifest contains immutable direct-download URLs and SHA-512 hashes.
 * Runtime resolution never queries the Modrinth API. The manifest is embedded
 * into each platform adapter JAR by the release pipeline; a URL override
 * exists for staging and local integration tests.
 */
public object NativeArtifactResolver {
    private const val MAX_ARTIFACT_BYTES = 128L * 1024 * 1024
    private const val CONNECT_TIMEOUT_MILLIS = 10_000
    private const val READ_TIMEOUT_MILLIS = 30_000
    private const val USER_AGENT = "Topology/0.1.0"

    data class NativeArtifact(
        val runtimeVersion: String,
        val abiVersion: Int,
        val platform: String,
        val fileName: String,
        val url: String,
        val sha512: String,
        val libraryEntry: String,
    )

    fun resolve(
        cacheRoot: Path,
        expectedAbiVersion: Int,
        overrideProperty: String,
        overridePath: String? = null,
        manifestResource: String = "/topology-native-manifest.properties",
        manifestProperty: String = "topology.native.manifest",
    ): Path {
        val override = System.getProperty(overrideProperty)?.takeIf { it.isNotBlank() }
            ?: overridePath?.takeIf { it.isNotBlank() }
        if (override != null) {
            val path = Path.of(override).toAbsolutePath().normalize()
            require(Files.isRegularFile(path)) {
                "Topology native library override does not exist or is not a file: $path"
            }
            return path
        }

        val (libraryName, suffix) = platformLibrary()
        val platform = platformKey()
        val manifest = loadManifest(manifestResource, manifestProperty)
        val artifact = parseManifest(manifest, platform)
        check(artifact.abiVersion == expectedAbiVersion) {
            "Topology native ABI mismatch: mod expects ${expectedAbiVersion}, " +
                "manifest provides ${artifact.abiVersion}"
        }
        check(artifact.libraryEntry.substringAfterLast('/') == libraryName) {
            "Topology native manifest entry does not match the current platform library"
        }

        val cacheDirectory = cacheRoot
            .resolve("abi-${artifact.abiVersion}")
            .resolve(artifact.runtimeVersion)
            .resolve(platform)
        Files.createDirectories(cacheDirectory)
        val destination = cacheDirectory.resolve(libraryName)
        val cachedArchive = cacheDirectory.resolve(artifact.fileName)

        val cachedRuntimeIsValid = runCatching {
            Files.isRegularFile(destination) && Files.isRegularFile(cachedArchive) &&
                sha512(cachedArchive) == artifact.sha512 &&
                sha512Entry(cachedArchive, artifact.libraryEntry) == sha512(destination)
        }.getOrDefault(false)
        if (cachedRuntimeIsValid) return destination

        Files.deleteIfExists(destination)
        val temporaryArchive = Files.createTempFile(cacheDirectory, "topology-native-", ".jar")
        val temporaryLibrary = Files.createTempFile(cacheDirectory, "topology-native-", suffix)
        try {
            LOGGER.info(
                "Resolving native runtime ${artifact.runtimeVersion} (ABI ${artifact.abiVersion}, $platform) " +
                    "from the configured release CDN",
            )
            download(artifact.url, temporaryArchive, MAX_ARTIFACT_BYTES)
            check(sha512(temporaryArchive) == artifact.sha512) {
                "Downloaded Topology native artifact failed SHA-512 verification"
            }
            extractLibrary(temporaryArchive, artifact.libraryEntry, temporaryLibrary)
            moveIntoPlace(temporaryArchive, cachedArchive)
            moveIntoPlace(temporaryLibrary, destination)
            return destination
        } catch (failure: Throwable) {
            Files.deleteIfExists(temporaryArchive)
            Files.deleteIfExists(temporaryLibrary)
            throw IllegalStateException(
                "Unable to obtain the Topology native ABI for $platform. " +
                    "Check network access or set -D$overrideProperty=<absolute library path>.",
                failure,
            )
        }
    }

    fun parseManifest(text: String, platform: String): NativeArtifact {
        val properties = Properties()
        properties.load(StringReader(text))
        require(properties.getProperty("formatVersion") == "1") {
            "Unsupported Topology native manifest format"
        }
        val runtimeVersion = properties.required("runtimeVersion")
        require(runtimeVersion.matches(Regex("[0-9A-Za-z.+-]{1,64}"))) {
            "Invalid native runtime version in manifest"
        }
        val abiVersion = properties.required("abiVersion").toIntOrNull()
            ?: throw IllegalArgumentException("Invalid native ABI version in manifest")
        require(abiVersion > 0) { "Native ABI version must be positive" }

        val prefix = "platform.$platform."
        val fileName = properties.required(prefix + "fileName")
        require(fileName.matches(Regex("[A-Za-z0-9._-]{1,160}")) && fileName.endsWith(".jar")) {
            "Invalid native archive filename in manifest"
        }
        val url = properties.required(prefix + "url")
        val uri = URI(url)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank()) {
            "Native artifact URL must use HTTPS"
        }
        val hash = properties.required(prefix + "sha512").lowercase()
        require(hash.matches(Regex("[0-9a-f]{128}"))) {
            "Invalid SHA-512 hash in native manifest"
        }
        val entry = properties.required(prefix + "libraryEntry")
        require(entry.startsWith("native/$platform/") &&
            entry.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            entry.matches(Regex("native/[a-z0-9_-]{1,32}/[A-Za-z0-9._-]{1,160}")) &&
            (entry.endsWith(".dll") || entry.endsWith(".so") || entry.endsWith(".dylib"))
        ) {
            "Invalid native library entry in manifest"
        }
        return NativeArtifact(runtimeVersion, abiVersion, platform, fileName, url, hash, entry)
    }

    private fun loadManifest(manifestResource: String, manifestProperty: String): String {
        val override = System.getProperty(manifestProperty)?.takeIf { it.isNotBlank() }
        if (override != null) {
            val uri = URI(override)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank()) {
                "Topology native manifest URL must use HTTPS"
            }
            val temporary = Files.createTempFile("topology-native-manifest-", ".properties")
            try {
                download(override, temporary, 64 * 1024)
                return Files.readString(temporary)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        return NativeArtifactResolver::class.java.getResourceAsStream(manifestResource)?.use {
            it.readBytes().toString(Charsets.UTF_8)
        } ?: throw IllegalStateException(
            "Topology native release manifest is not embedded in this build. " +
                "Use a release build or set -D$MANIFEST_PROPERTY=<HTTPS manifest URL>.",
        )
    }

    private fun Properties.required(key: String): String =
        getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Native manifest is missing '$key'")

    private fun extractLibrary(archive: Path, entryName: String, destination: Path) {
        ZipFile(archive.toFile()).use { zip ->
            val entry = zip.getEntry(entryName)
                ?: error("Native archive does not contain expected entry $entryName")
            check(!entry.isDirectory && entry.size in 1..MAX_ARTIFACT_BYTES) {
                "Native archive contains an invalid library entry"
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

    private fun sha512Entry(archive: Path, entryName: String): String {
        val digest = MessageDigest.getInstance("SHA-512")
        ZipFile(archive.toFile()).use { zip ->
            val entry = zip.getEntry(entryName) ?: error("Cached native archive is missing $entryName")
            zip.getInputStream(entry).use { input -> updateDigest(digest, input) }
        }
        return digest.hexDigest()
    }

    private fun sha512(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-512")
        Files.newInputStream(path).use { updateDigest(digest, it) }
        return digest.hexDigest()
    }

    private fun updateDigest(digest: MessageDigest, input: java.io.InputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }

    private fun MessageDigest.hexDigest(): String =
        digest().joinToString("") { "%02x".format(it) }

    private fun download(url: String, destination: Path, maximumBytes: Long) {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = READ_TIMEOUT_MILLIS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", "application/octet-stream, text/plain")
        try {
            connection.connect()
            check(connection.responseCode in 200..299) {
                "Topology native CDN returned HTTP ${connection.responseCode}"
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

    private fun platformKey(): String = when (platformLibrary().first) {
        "topology_abi-windows-x86_64.dll" -> "windows-x86_64"
        "libtopology_abi-linux-x86_64.so" -> "linux-x86_64"
        "libtopology_abi-linux-aarch64.so" -> "linux-aarch64"
        "libtopology_abi-macos-aarch64.dylib" -> "macos-aarch64"
        "libtopology_abi-macos-x86_64.dylib" -> "macos-x86_64"
        else -> error("Unsupported native platform")
    }

    private fun platformLibrary(): Pair<String, String> =
        assetForPlatform(System.getProperty("os.name"), System.getProperty("os.arch"))

    fun assetForPlatform(osName: String, archName: String): Pair<String, String> {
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

    private val LOGGER = java.util.logging.Logger.getLogger("Topology")
}
