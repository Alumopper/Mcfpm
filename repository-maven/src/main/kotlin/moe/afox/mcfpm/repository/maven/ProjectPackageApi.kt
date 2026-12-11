package moe.afox.mcfpm.repository.maven

import moe.afox.mcfpm.core.*
import moe.afox.mcfpm.model.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** JDK-only facade for hosts using a different Kotlin version. Does not write project files. */
public object ProjectPackageApi {
    @JvmStatic
    public fun prepare(input: Map<String, Any>): Map<String, Any> = try {
        val manifest = PackageManifestCodec.decode(Files.readAllBytes(input.getValue("manifest") as Path))
        val lock = input.getValue("lockfile") as Path
        val offline = input["offline"] == true
        val declarations = linkedMapOf("afox" to "https://nexus.mcfpp.top/repository/maven-releases/",
            "central" to MavenPackageRepository.MAVEN_CENTRAL_URI.toString())
        manifest.tool.repositories.forEach { (id, uri) ->
            require(id !in setOf("afox", "central")) { "Built-in repository $id cannot be replaced" }
            declarations[id] = uri
        }
        val priority = if (manifest.tool.defaultRepository == "afox") listOf("afox", "central") else listOf(manifest.tool.defaultRepository)
        val registry = RepositoryRegistry(declarations.map { (id, uri) ->
            MavenPackageRepository(id, URI.create(uri), credentials = MavenRepositoryAuthentication.credentialsFromEnvironment(
                id, manifest.tool.options, System::getenv))
        }, manifest.tool.bindings.map { RepositoryBinding(it.key, it.value) }, priority.first(), priority)
        val previousBytes = if (Files.isRegularFile(lock)) Files.readAllBytes(lock) else null
        val previous = previousBytes?.let(LockfileCodec::decode)
        val direct = manifest.dependencies.filterNot { it.optional }
        // Native graphs record selected features, which can include transitive requests. They
        // cannot alone establish whether the consumer removed a direct feature or profile.
        // Keep that selection input in a comment accepted by the native lockfile codec.
        val selection = buildString {
            appendLine(manifest.tool.consumerProfile.name)
            direct.sortedBy { it.packageId }.forEach { dependency ->
                appendLine("${dependency.packageId}:${dependency.features.distinct().sorted().joinToString(",")}")
            }
        }
        val selectionHash = MessageDigest.getInstance("SHA-256").digest(selection.toByteArray()).joinToString("") { "%02x".format(it) }
        val marker = "# mcfpm-project-selection-sha256=$selectionHash"
        val previousMarker = previousBytes?.toString(Charsets.UTF_8)?.lineSequence()?.firstOrNull { it.startsWith("# mcfpm-project-selection-sha256=") }
        fun matches(graph: ResolvedGraph): Boolean {
            if (previousMarker != null && previousMarker != marker) return false
            if (previousMarker == null && (manifest.tool.consumerProfile != ConsumerProfile.ALL ||
                    direct.any { it.features.isNotEmpty() } || graph.packages.any { it.selectedFeatures.isNotEmpty() })) return false
            if (graph.roots.sorted() != direct.map { it.packageId }.sorted() || graph.minecraftVersion != manifest.minecraft) return false
            val packages = graph.packages.associateBy { it.packageId }
            return direct.all { dep -> packages[dep.packageId]?.let {
                dep.requirement.matches(it.version) && it.selectedFeatures.containsAll(dep.features)
            } == true } && graph.packages.all { registry.validateLockedSource(it.packageId, it.repositoryUrl) is McfpmResult.Success }
        }
        val valid = previous != null && matches(previous)
        require(input["locked"] != true || valid) { "mcfpp.lock is missing or out of date; run mcfpp install" }
        val graph = if (valid && input["update"] != true) previous else {
            require(!offline || direct.isEmpty()) { "Offline resolution requires a current mcfpp.lock; run mcfpp install online" }
            value(PubGrubResolver(registry).resolve(ResolveRequest(
                direct.map { RootRequirement(it.packageId, it.requirement, it.features) },
                manifest.tool.consumerProfile, manifest.minecraft)))
        }
        val home = Path.of(System.getProperty("user.home"), ".mcfpm")
        val cache = ContentAddressedCache(input["cacheDirectory"] as? Path ?: home.resolve("cache"))
        val fetched = when (val result = ArtifactGraphFetcher(registry, cache).fetch(graph, offline)) {
            is McfpmResult.Success -> result.value
            is McfpmResult.Failure -> error(graph.packages.joinToString { "${it.packageId}@${it.version}" } + ": " +
                result.diagnostics.joinToString("\n") { "${it.code.stableCode}: ${it.message}" })
        }
        val trust = manifest.tool.executableTrust {
            FileTrustStore(input["trustStore"] as? Path ?: home.resolve("trust.toml"))
        }
        value(ArtifactVerifier(trust).verify(fetched))
        mapOf("success" to true, "lock" to (LockfileCodec.encode(graph) + "$marker\n".toByteArray()), "diagnostics" to graph.diagnostics.map(::diagnostic))
    } catch (failure: Exception) {
        mapOf("success" to false, "diagnostics" to listOf(mapOf("code" to "MCFPM_PROJECT", "severity" to "error",
            "message" to (failure.message ?: failure.javaClass.name))))
    }

    private fun diagnostic(value: Diagnostic): Map<String, Any> = mapOf(
        "code" to value.code.stableCode, "severity" to value.severity.name.lowercase(), "message" to value.message,
        "context" to value.context)

    private fun <T> value(result: McfpmResult<T>): T = when (result) {
        is McfpmResult.Success -> result.value
        is McfpmResult.Failure -> error(result.diagnostics.joinToString("\n") { "${it.code.stableCode}: ${it.message}" })
    }
}
