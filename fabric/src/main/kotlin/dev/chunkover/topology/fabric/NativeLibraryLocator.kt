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

/**
 * Resolves the native ABI without embedding every platform binary in the mod.
 *
 * The ABI release is pinned independently from the mod release. A small
 * SHA256SUMS manifest and the selected library are fetched only when needed.
 * Both requests use HTTPS and only the official repository release endpoint.
 */
internal object NativeLibraryLocator {
    private const val REPOSITORY = "chunkover/topology"
    private const val RELEASE_TAG = "native-v0.1.0"
    private const val RELEASE_BASE =
        "https://github.com/$REPOSITORY/releases/download/$RELEASE_TAG"
    private const val MAX_MANIFEST_BYTES = 64 * 1024
    private const val MAX_LIBRARY_BYTES = 128L * 1024 * 1024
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
        val cacheDirectory = FabricLoader.getInstance().gameDir
            .resolve("topology")
            .resolve("native")
            .resolve(RELEASE_TAG)
        Files.createDirectories(cacheDirectory)
        val destination = cacheDirectory.resolve(assetName)
        val expectedHash = expectedHash(assetName, cacheDirectory)

        if (Files.isRegularFile(destination) && sha256(destination) == expectedHash) {
            return destination
        }

        Files.deleteIfExists(destination)
        val temporary = Files.createTempFile(cacheDirectory, "topology-native-", suffix)
        try {
            java.util.logging.Logger.getLogger("Topology").info(
                "Downloading the $assetName native runtime from the official Topology release (first use only)"
            )
            download("$RELEASE_BASE/$assetName", temporary, MAX_LIBRARY_BYTES)
            check(sha256(temporary) == expectedHash) {
                "Downloaded Topology native ABI failed SHA-256 verification"
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            return destination
        } catch (failure: Throwable) {
            Files.deleteIfExists(temporary)
            throw IllegalStateException(
                "Unable to obtain the Topology native ABI for ${platformKey()}. " +
                    "Check your internet connection or set -D$overrideProperty=<absolute library path>.",
                failure,
            )
        }
    }

    internal fun parseSha256Manifest(manifest: String, assetName: String): String {
        val matches = manifest.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@mapNotNull null
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val name = parts[1].removePrefix("*")
            if (name != assetName) return@mapNotNull null
            parts[0].lowercase()
        }.toList()
        require(matches.size == 1) { "SHA256SUMS must contain exactly one entry for $assetName" }
        require(matches.single().matches(Regex("[0-9a-f]{64}"))) {
            "Invalid SHA-256 entry for $assetName"
        }
        return matches.single()
    }

    private fun expectedHash(assetName: String, cacheDirectory: Path): String {
        val cachedManifest = cacheDirectory.resolve("SHA256SUMS")
        if (!Files.isRegularFile(cachedManifest)) {
            val temporaryManifest = Files.createTempFile(cacheDirectory, "topology-checksums-", ".tmp")
            try {
                download("$RELEASE_BASE/SHA256SUMS", temporaryManifest, MAX_MANIFEST_BYTES.toLong())
                try {
                    Files.move(
                        temporaryManifest,
                        cachedManifest,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporaryManifest, cachedManifest, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temporaryManifest)
            }
        }
        return parseSha256Manifest(Files.readString(cachedManifest), assetName)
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
                "Topology native download returned HTTP ${connection.responseCode}"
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

    private fun platformKey(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        return when {
            os.contains("win") && arch in setOf("amd64", "x86_64") -> "windows-x86_64"
            os.contains("linux") && arch in setOf("amd64", "x86_64") -> "linux-x86_64"
            os.contains("linux") && arch in setOf("aarch64", "arm64") -> "linux-aarch64"
            os.contains("mac") && arch in setOf("aarch64", "arm64") -> "macos-aarch64"
            os.contains("mac") && arch in setOf("amd64", "x86_64") -> "macos-x86_64"
            else -> "$os-$arch"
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
                "Topology native ABI does not support this platform yet: $osName/$archName"
            )
        }
    }
}
