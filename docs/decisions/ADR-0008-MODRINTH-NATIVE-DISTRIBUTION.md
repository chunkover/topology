# ADR-0008 — Modrinth CDN distribution for native runtime

- **Status:** Accepted; publication is gated on Modrinth supplementary-file policy validation.
- **Date:** 2026-12-17

## Context

Topology contains a Rust native runtime loaded in-process through the Java 25 Foreign Function & Memory API. Requiring end users to install Rust/Cargo is not acceptable. Embedding every supported platform binary in the primary Fabric JAR would make the mod grow with every platform and runtime release. Maven Central also introduces namespace ownership and publication machinery that is not necessary for a Modrinth-first Minecraft mod.

The supported native targets currently include Windows x86_64, Linux x86_64, Linux aarch64, macOS x86_64, and macOS aarch64.

Modrinth version metadata exposes direct file URLs and SHA-512 hashes, while the CDN serves file downloads separately from the Modrinth API. The API's documented 300 requests/minute limit therefore does not apply to CDN file downloads. Topology should not query the Modrinth API at runtime.

## Decision

1. The primary Modrinth version file remains the platform-neutral Fabric mod JAR.
2. Each platform-specific native runtime is packaged independently as a supplementary file associated with the same Modrinth version.
3. Native binaries remain Rust `cdylib` artifacts. Cargo is required only by Topology development and CI, never by end users.
4. Runtime resolution uses a release-generated, versioned manifest containing the Modrinth CDN URL, expected SHA-512, platform identifier, native runtime version, and ABI version for each supported platform.
5. The manifest is obtained from the Modrinth CDN directly. Runtime code does not call `api.modrinth.com`.
6. The selected archive is downloaded from its direct CDN URL, checked against the manifest SHA-512, inspected for the exact platform library entry, extracted to a versioned game-directory cache, and loaded through FFM.
7. The resolver is distribution-provider-oriented: Modrinth URL construction and manifest loading must remain replaceable without changing the native ABI, scheduler, or FFM boundary.
8. A missing, invalid, incompatible, or unavailable native runtime disables Topology's native integration with a clear diagnostic; it must not prevent Minecraft from starting.
9. Native runtime versioning and ABI compatibility remain explicit. A Mod version must not load an arbitrary native version merely because the platform matches.

## Publication policy gate

Modrinth's current Additional Files guidance says additional files for Java projects are generally intended for source JARs, Javadoc JARs, configuration templates, and a narrow set of associated resources; it recommends that other additional files be rare. Native runtime archives are not explicitly listed. Therefore, the technical design is accepted, but public publication of native binaries as supplementary files must be confirmed against Modrinth's current project rules and moderation policy before enabling automated publication. Do not silently mislabel native binaries as source or Javadoc files. If Modrinth does not permit this use, retain the provider abstraction and choose an approved file host/CDN without changing the runtime ABI or resolver contract.

## Alternatives considered

- **Cargo on end-user machines:** rejected because it imposes a compiler toolchain and platform-specific build environment on Minecraft players.
- **All platform binaries inside the primary Mod JAR:** rejected because it bloats every installation and forces users to download unrelated platform binaries.
- **Maven repository / Maven Central:** rejected as the default distribution dependency because it adds namespace and repository-publication administration unrelated to the Modrinth release workflow.
- **Modrinth API lookup on every launch:** rejected because runtime does not need dynamic version discovery; immutable release metadata can be published ahead of time and fetched from the CDN.
- **GitHub Releases:** retained as a possible fallback provider, not the primary user-facing distribution path.

## Consequences

- The Mod JAR remains small and platform-neutral.
- Users need network access only when the matching native runtime is not already cached.
- CI must build and package all supported native targets, generate a manifest and hashes, and publish the primary JAR and supplementary files as one coherent release.
- The Modrinth project/version identifiers and CDN URL convention must be validated during release automation.
- SHA-512 protects downloaded artifacts against corruption or substitution relative to the trusted release manifest; the manifest itself must be delivered over HTTPS and its release association validated.
- The Modrinth supplementary-file policy gate is a release blocker until resolved.

## References

- Modrinth API — Create a version: https://docs.modrinth.com/api/operations/createversion/
- Modrinth API — Get versions (direct file URLs and SHA-512): https://docs.modrinth.com/api/operations/getversions/
- Modrinth API — Add files to a version: https://docs.modrinth.com/api/operations/addfilestoversion/
- Modrinth Additional Files guidance: https://support.modrinth.com/en/articles/8793363-additional-files
