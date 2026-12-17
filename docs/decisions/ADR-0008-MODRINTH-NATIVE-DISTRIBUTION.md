# ADR-0008 — Manifest-based native runtime distribution

- **Status:** Accepted for the shared resolver architecture; Modrinth hosting arrangement remains unresolved.
- **Date:** 2026-12-17

## Context

Topology contains a Rust native runtime loaded in-process through the Java 25 Foreign Function & Memory API. Requiring end users to install Rust/Cargo is not acceptable. Embedding every supported platform binary in the primary Fabric JAR would make the mod grow with every platform and runtime release. Maven Central adds namespace and repository-publication administration that is not necessary for a Minecraft mod distributed primarily through Modrinth.

The supported native targets currently include Windows x86_64, Linux x86_64, Linux aarch64, macOS x86_64, and macOS aarch64.

Modrinth version metadata provides direct file URLs and SHA-512 hashes. Its API rate limit applies to API requests, not to direct CDN file downloads. Topology therefore should not query the Modrinth API during normal runtime resolution.

## Decision

1. The primary Modrinth file remains a platform-neutral Fabric mod JAR.
2. Native runtime binaries are built as Rust `cdylib` artifacts for each supported OS/CPU target. Each binary is packaged into its own ordinary JAR (`topology-native-<version>-<platform>.jar`) under `native/<platform>/<library-file>`. The primary Fabric mod JAR remains platform-neutral. Cargo is required only by developers and CI.
3. Runtime resolution is driven by a release-generated Java properties manifest. It pins the native runtime version, ABI version, platform, exact archive filename, direct HTTPS URL, SHA-512, and expected library entry.
4. Runtime code downloads the manifest from an embedded resource by default (or an explicitly configured HTTPS manifest URL for staging), then downloads only the current platform archive.
5. Runtime code does not call `api.modrinth.com`. The native archive is downloaded directly from the URL in the manifest.
6. The native JAR is SHA-512 verified before extraction. The manifest entry must be inside the selected `native/<platform>/` directory; traversal paths and entries for another platform are rejected. The extracted file is cached under a versioned game-directory path.
7. The resolver is provider-neutral and lives in the platform-neutral `loader` module. Fabric and Paper supply only their cache root and host-specific override configuration; the resolver accepts direct HTTPS URLs and does not construct Modrinth URLs or depend on Modrinth project/version identifiers.
8. A missing, invalid, incompatible, or unavailable native runtime disables Topology's native integration with a clear diagnostic; it must not prevent Minecraft from starting.
9. Native runtime versioning and ABI compatibility remain explicit. A Mod version must not load an arbitrary native version merely because the platform matches.

## Modrinth hosting constraint

The initial proposal was to attach all five native archives as supplementary files to the primary Modrinth mod version. Current Modrinth guidance says additional files are reserved for designated purposes such as source/Javadoc JARs and configuration templates, and its Content Rules say additional files should only be used for special designated purposes. Native runtime archives are not an explicitly permitted category. The API's `file_type` schema also does not define a native-binary type.

Therefore, **Topology will not publish native archives as supplementary files unless Modrinth explicitly confirms that this use is permitted**. The release workflow currently packages archives and produces a manifest template with placeholder URLs; it does not fabricate CDN URLs or upload files. The final hosting arrangement must be policy-compliant. The same release manifest can be embedded into both the Fabric mod JAR and Paper plugin JAR by their Gradle resource tasks; this is packaging support, not confirmation that either adapter has completed live-server validation. The resolver contract does not change if the provider changes.

## Alternatives considered

- **Cargo on end-user machines:** rejected because it imposes a compiler toolchain and platform-specific build environment on Minecraft players.
- **All platform binaries inside the primary Mod JAR:** rejected because it bloats every installation and forces users to download unrelated platform binaries. Separate platform-classifier native JARs keep the main mod small and download only the host binary.
- **Maven repository / Maven Central:** rejected as the default distribution dependency because it adds namespace and repository-publication administration unrelated to the Modrinth release workflow.
- **Modrinth API lookup on every launch:** rejected because runtime does not need dynamic version discovery; immutable release metadata is sufficient.
- **Modrinth supplementary files:** not accepted without explicit policy confirmation.
- **GitHub Releases or another approved artifact host:** retained as potential artifact hosts; the resolver consumes direct URLs and remains independent of the hosting provider.

## Consequences

- The primary Mod JAR remains small and platform-neutral; each native classifier JAR contains exactly one platform binary.
- Users need network access only when the matching native runtime is not already cached.
- CI builds and packages all supported native targets and generates hashes. The final release step must obtain verified direct URLs from the chosen approved host and produce/embed the complete manifest in each adapter archive.
- The native resolver no longer depends on Maven coordinates, repositories, or sidecar checksum files.
- SHA-512 protects downloaded artifacts against corruption or substitution relative to the trusted manifest. The release manifest itself must be delivered through the signed/trusted Mod distribution or HTTPS.
- Modrinth supplementary-file policy confirmation or an approved alternative hosting arrangement is a release blocker.

## References

- Modrinth API — Create a version: https://docs.modrinth.com/api/operations/createversion/
- Modrinth API — Get versions (direct file URLs and SHA-512): https://docs.modrinth.com/api/operations/getversions/
- Modrinth Additional Files guidance: https://support.modrinth.com/en/articles/8793363-additional-files
- Modrinth Content Rules: https://modrinth.com/legal/rules
