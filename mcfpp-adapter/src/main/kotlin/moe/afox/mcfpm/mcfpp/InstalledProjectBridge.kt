package moe.afox.mcfpm.mcfpp

import moe.afox.mcfpm.core.ContentAddressedCache
import moe.afox.mcfpm.core.FetchedGraph
import moe.afox.mcfpm.core.FileTrustStore
import moe.afox.mcfpm.core.LockfileCodec
import moe.afox.mcfpm.core.PackageManifestCodec
import moe.afox.mcfpm.core.executableTrust
import moe.afox.mcfpm.model.Diagnostic
import moe.afox.mcfpm.model.DiagnosticCode
import moe.afox.mcfpm.model.DiagnosticSeverity
import moe.afox.mcfpm.model.McfpmResult
import moe.afox.mcfpm.model.PackageManifest
import moe.afox.mcfpm.model.PayloadRef
import moe.afox.mcfpm.model.ResolvedGraph
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/** Implementation behind the Java facade; hosts do not link against Kotlin metadata. */
internal object InstalledProjectBridge {
    @JvmStatic
    fun prepare(input: Map<String, Any>): Map<String, Any> = try {
        require((input as Map<*, *>).keys.all { it is String }) { "Input keys must be strings" }
        val configuration = input.path("configuration").toAbsolutePath().normalize()
        require(Files.isRegularFile(configuration)) { "MCFPP configuration does not exist: $configuration" }
        val directory = requireNotNull(configuration.parent)
        val manifestPath = input.pathOrDefault("manifest", directory.resolve("mcfpm.toml"))
        val lockfilePath = input.pathOrDefault("lockfile", manifestPath.toAbsolutePath().normalize().resolveSibling("mcfpm.lock"))
        val home = Path.of(System.getProperty("user.home"), ".mcfpm")
        val cachePath = input.pathOrDefault("cacheDirectory", home.resolve("cache"))
        val trustPath = input.pathOrDefault("trustStore", home.resolve("trust.toml"))
        val compilerParent = input["compilerApiParent"] as? ClassLoader
            ?: throw IllegalArgumentException("compilerApiParent must be a ClassLoader")
        require(Files.isRegularFile(manifestPath)) { "Manifest does not exist: $manifestPath; run mcfpm install" }
        require(Files.isRegularFile(lockfilePath)) { "Lockfile does not exist: $lockfilePath; run mcfpm install" }
        val manifest = PackageManifestCodec.decode(Files.readAllBytes(manifestPath))
        val trust = manifest.tool.executableTrust { FileTrustStore(trustPath) }
        val graph = LockfileCodec.decode(Files.readAllBytes(lockfilePath))
        validateManifest(manifest, graph)
        val cache = ContentAddressedCache(cachePath)
        val artifacts = linkedMapOf<PayloadRef, Path>()
        val missing = mutableListOf<Diagnostic>()
        graph.packages.forEach { pkg ->
            // In offline mode the SDK uses the locked source only as context. No remote filename,
            // snapshot metadata, repository discovery or network request is needed for a digest lookup.
            pkg.artifacts.forEach { artifact ->
                when (val cached = cache.fetch(URI.create(pkg.repositoryUrl), artifact.sha256, artifact.size, offline = true)) {
                    is McfpmResult.Success -> artifacts[PayloadRef(pkg.packageId, artifact.type, artifact.classifier)] = cached.value.path
                    is McfpmResult.Failure -> missing += cached.diagnostics.map { diagnostic -> diagnostic.copy(
                        message = "${diagnostic.message}; run mcfpm install to restore the installed cache",
                        context = diagnostic.context + mapOf("coordinate" to pkg.packageId.value,
                            "version" to pkg.version.toString(), "classifier" to artifact.classifier),
                    ) }
                }
            }
        }
        if (missing.isNotEmpty()) failure(missing) else {
            when (val prepared = McfppDependencyAdapter(FetchedGraph(graph, artifacts))
                .compilationRequest(configuration, trust, compilerParent)) {
                is McfpmResult.Failure -> failure(prepared.diagnostics)
                is McfpmResult.Success -> Collections.unmodifiableMap(mapOf(
                    "success" to true, "diagnostics" to diagnosticMaps(graph.diagnostics),
                    "request" to prepared.value.toCompilerRequest(compilerParent),
                ))
            }
        }
    } catch (exception: Exception) {
        failure(listOf(Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, DiagnosticSeverity.ERROR,
            "Unable to prepare installed MCFPP project: ${exception.message}; run mcfpm install after correcting the project configuration")))
    } catch (exception: LinkageError) {
        failure(listOf(Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, DiagnosticSeverity.ERROR,
            "Unable to load the installed MCFPP integration: ${exception.message}")))
    }

    private fun validateManifest(manifest: PackageManifest, graph: ResolvedGraph) {
        val direct = manifest.dependencies.filterNot { it.optional }
        require(direct.map { it.packageId }.sorted() == graph.roots.sorted()) {
            "Manifest dependencies do not match lockfile roots"
        }
        val packages = graph.packages.associateBy { it.packageId }
        direct.forEach { dependency ->
            val locked = packages.getValue(dependency.packageId)
            require(dependency.requirement.matches(locked.version)) { "Manifest version requirement changed for ${dependency.packageId}" }
            require(locked.selectedFeatures.containsAll(dependency.features)) { "Manifest requested features are missing for ${dependency.packageId}" }
        }
        require(manifest.minecraft == null || manifest.minecraft == graph.minecraftVersion) {
            "Manifest Minecraft target does not match lockfile target"
        }
    }

    private fun Map<String, Any>.path(key: String): Path = this[key] as? Path
        ?: throw IllegalArgumentException("$key must be a Path")

    private fun Map<String, Any>.pathOrDefault(key: String, default: Path): Path =
        if (containsKey(key)) path(key) else default

    private fun failure(diagnostics: List<Diagnostic>): Map<String, Any> = Collections.unmodifiableMap(mapOf(
        "success" to false, "diagnostics" to diagnosticMaps(diagnostics),
    ))

    private fun diagnosticMaps(diagnostics: List<Diagnostic>): List<Map<String, Any>> = Collections.unmodifiableList(
        diagnostics.map { diagnostic -> Collections.unmodifiableMap(mapOf(
            "code" to diagnostic.code.stableCode, "severity" to diagnostic.severity.name.lowercase(),
            "message" to diagnostic.message, "context" to Collections.unmodifiableMap(diagnostic.context.toMap()),
        )) },
    )
}
