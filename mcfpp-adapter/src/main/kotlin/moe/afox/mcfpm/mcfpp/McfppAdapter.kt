package moe.afox.mcfpm.mcfpp

import moe.afox.mcfpm.core.ArtifactVerifier
import moe.afox.mcfpm.core.FetchedGraph
import moe.afox.mcfpm.core.Hashing
import moe.afox.mcfpm.core.ReproducibleZip
import moe.afox.mcfpm.core.TrustStore
import moe.afox.mcfpm.model.ArtifactDescriptor
import moe.afox.mcfpm.model.Diagnostic
import moe.afox.mcfpm.model.DiagnosticCode
import moe.afox.mcfpm.model.DiagnosticSeverity
import moe.afox.mcfpm.model.McfpmResult
import moe.afox.mcfpm.model.PackageId
import moe.afox.mcfpm.model.PayloadRef
import moe.afox.mcfpm.model.PayloadType
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream
import java.util.zip.ZipFile

public data class McfppLibraryPayload(
    public val packageId: PackageId,
    public val classifier: String,
    public val binaryLibrary: ByteArray,
    public val moduleJson: ByteArray,
    public val moduleResources: Map<String, ByteArray>,
    public val version: String? = null,
    public val sha256: ByteArray? = null,
)

public object McfppLibraryStreamLoader {
    public fun load(
        packageId: PackageId,
        classifier: String,
        input: InputStream,
    ): McfppLibraryPayload {
        val entries = linkedMapOf<String, ByteArray>()
        val names = mutableSetOf<String>()
        var expandedBytes = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = ReproducibleZip.validateEntryName(entry.name)
                require(names.add(name)) { "Duplicate MCFPP library entry: $name" }
                if (entry.isDirectory) continue
                require(entries.size < 100_000) { "MCFPP library contains too many entries" }
                val content = zip.readLimited()
                expandedBytes += content.size
                require(expandedBytes <= 512L * 1024L * 1024L) { "MCFPP library exceeds the expanded-size limit" }
                require(entries.put(name, content) == null) { "Duplicate MCFPP library entry: $name" }
            }
        }
        val binary = entries.remove("bin.mclib")
            ?: throw IllegalArgumentException("MCFPP library is missing bin.mclib")
        val module = entries.remove("module.json")
            ?: throw IllegalArgumentException("MCFPP library is missing module.json")
        entries.keys.forEach(::validateLibraryResourcePath)
        return McfppLibraryPayload(packageId, classifier, binary, module, entries)
    }

    private fun InputStream.readLimited(): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            require(total <= 256L * 1024L * 1024L) { "MCFPP library entry exceeds the safety limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

public class McfppDependencyAdapter(
    private val fetched: FetchedGraph,
) {
    public fun libraries(): McfpmResult<List<McfppLibraryPayload>> {
        val libraries = mutableListOf<McfppLibraryPayload>()
        return runCatching {
            fetched.graph.loadOrder
                .filter { it.type == PayloadType.MCFPP_LIBRARY }
                .forEach { reference ->
                    val path = fetched.artifacts[reference]
                        ?: throw IllegalArgumentException("Fetched graph is missing $reference")
                    val pkg = fetched.graph.packages.single { it.packageId == reference.packageId }
                    val descriptor = pkg.artifacts.single { it.type == reference.type && it.classifier == reference.classifier }
                    require(Hashing.sha256(path) == descriptor.sha256 && Files.size(path) == descriptor.size) {
                        "Installed library checksum or size does not match: $reference"
                    }
                    Files.newInputStream(path).use { input ->
                        libraries += McfppLibraryStreamLoader.load(reference.packageId, reference.classifier, input).copy(
                            version = pkg.version.toString(), sha256 = descriptor.sha256.digestBytes(),
                        )
                    }
                }
            libraries.toList()
        }.fold(
            onSuccess = { McfpmResult.Success(it) },
            onFailure = {
                McfpmResult.Failure(
                    listOf(
                        Diagnostic(
                            DiagnosticCode.INTEGRITY_FAILURE,
                            DiagnosticSeverity.ERROR,
                            "Unable to load MCFPP library: ${it.message}",
                        ),
                    ),
                )
            },
        )
    }

    public fun pairedResourcePacks(): Map<PayloadRef, Path> = fetched.artifacts.filterKeys {
        it.type == PayloadType.MINECRAFT_RESOURCEPACK
    }

    /** Consumes an existing install graph and verified cache without resolution or network access. */
    public fun compilationRequest(
        configuration: Path,
        trustStore: TrustStore?,
        hostClassLoader: ClassLoader? = null,
    ): McfpmResult<McfppCompilationRequest> {
        when (val verified = ArtifactVerifier(trustStore).verify(fetched)) {
            is McfpmResult.Failure -> return verified
            is McfpmResult.Success -> Unit
        }
        return try {
            val packages = fetched.graph.packages.associateBy { it.packageId }
            require(packages.size == fetched.graph.packages.size) { "Duplicate locked package coordinate" }
            fetched.graph.edges.forEach { edge ->
                require(edge.from in packages && edge.to in packages) { "Lock edge references a missing package" }
                require(edge.requirement.matches(packages.getValue(edge.to).version)) { "Locked dependency version does not satisfy its edge" }
            }
            val expected = fetched.graph.packages.flatMap { pkg -> pkg.artifacts.map { PayloadRef(pkg.packageId, it.type, it.classifier) } }.toSet()
            require(fetched.graph.loadOrder.size == fetched.graph.loadOrder.toSet().size && fetched.graph.loadOrder.toSet() == expected) {
                "Lock load order is missing or duplicates installed payloads"
            }
            val loaded = when (val result = libraries()) {
                is McfpmResult.Failure -> return result
                is McfpmResult.Success -> result.value
            }
            fun artifacts(type: PayloadType): List<McfppArtifactPayload> = fetched.graph.loadOrder.filter { it.type == type }.map { ref ->
                val pkg = packages.getValue(ref.packageId)
                val descriptor = pkg.artifacts.single { it.type == ref.type && it.classifier == ref.classifier }
                val path = requireNotNull(fetched.artifacts[ref]) { "Installed artifact missing: $ref" }
                if (type == PayloadType.JVM_PLUGIN) {
                    require(descriptor.executable) { "JVM plugin must be marked executable" }
                    rejectBundledCompilerApi(path)
                }
                McfppArtifactPayload(ref.packageId.value, pkg.version.toString(), ref.classifier, path, descriptor.sha256.digestBytes())
            }
            McfpmResult.Success(McfppCompilationRequest(configuration, loaded,
                fetched.graph.packages.map { pkg -> McfppLockedPackage(pkg.packageId.value, pkg.version.toString(),
                    fetched.graph.edges.filter { it.from == pkg.packageId }.map { edge ->
                        McfppLockedDependency(edge.to.value, packages.getValue(edge.to).version.toString())
                    }) },
                artifacts(PayloadType.JVM_PLUGIN), artifacts(PayloadType.MINECRAFT_RESOURCEPACK),
                artifacts(PayloadType.MINECRAFT_DATAPACK), hostClassLoader))
        } catch (failure: Exception) {
            McfpmResult.Failure(listOf(Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, DiagnosticSeverity.ERROR,
                "Unable to prepare installed MCFPP dependencies: ${failure.message}")))
        }
    }
}

public class TrustedMcfppPluginLoader(
    private val trustStore: TrustStore,
    private val compilerApiParent: ClassLoader = Thread.currentThread().contextClassLoader,
) {
    public fun load(fetched: FetchedGraph): McfpmResult<List<URLClassLoader>> {
        when (val verified = ArtifactVerifier(trustStore).verify(fetched)) {
            is McfpmResult.Failure -> return verified
            is McfpmResult.Success -> Unit
        }
        val loaders = mutableListOf<URLClassLoader>()
        return try {
            val apiParent = compilerApiParent.loadClass("top.mcfpp.api.library.LibraryCompilerApi").classLoader
            fetched.graph.loadOrder
            .filter { it.type == PayloadType.JVM_PLUGIN }
            .forEach { reference ->
                val path = requireNotNull(fetched.artifacts[reference]) { "Fetched graph is missing $reference" }
                val pkg = fetched.graph.packages.single { it.packageId == reference.packageId }
                require(pkg.artifacts.single { it.type == reference.type && it.classifier == reference.classifier }.executable) {
                    "JVM plugin must be marked executable"
                }
                rejectBundledCompilerApi(path)
                loaders += URLClassLoader(arrayOf(path.toUri().toURL()), apiParent)
            }
            McfpmResult.Success(loaders.toList())
        } catch (failure: Exception) {
            loaders.asReversed().forEach { loader -> runCatching { loader.close() }.exceptionOrNull()?.let(failure::addSuppressed) }
            McfpmResult.Failure(listOf(Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, DiagnosticSeverity.ERROR,
                "Unable to load trusted MCFPP plugins: ${failure.message}")))
        }
    }
}

internal fun validateLibraryResourcePath(entry: String) {
    ReproducibleZip.validateEntryName(entry)
    val parts = entry.split('/')
    require(parts.size >= 4 && parts[0] == "datapack" && parts[1].isNotEmpty() && parts[2] == "data") {
        "Library resource must use datapack/<module-id>/data/: $entry"
    }
}

private fun String.digestBytes(): ByteArray {
    require(Regex("[0-9a-f]{64}").matches(this)) { "Invalid SHA-256 digest" }
    return ByteArray(32) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

private fun rejectBundledCompilerApi(path: Path) {
    ZipFile(path.toFile()).use { zip ->
        require(zip.entries().asSequence().none { entry ->
            val name = entry.name.removePrefix("/")
            (name.startsWith("top/mcfpp/") || Regex("META-INF/versions/[0-9]+/top/mcfpp/.*").matches(name)) && name.endsWith(".class")
        }) { "Plugin bundles compiler/API classes: $path" }
    }
}

public data class RegisteredMcfppOutput(
    public val descriptor: ArtifactDescriptor,
    public val bytes: ByteArray,
)

public object McfppOutputRegistrar {
    public fun registerDirectory(
        type: PayloadType,
        classifier: String,
        directory: Path,
        executable: Boolean = false,
    ): RegisteredMcfppOutput {
        val bytes = ReproducibleZip.fromDirectory(directory)
        ReproducibleZip.verify(
            bytes,
            requirePackMetadata = type == PayloadType.MINECRAFT_DATAPACK || type == PayloadType.MINECRAFT_RESOURCEPACK,
        )
        return RegisteredMcfppOutput(
            ArtifactDescriptor(
                type = type,
                classifier = classifier,
                sha256 = Hashing.sha256(bytes),
                size = bytes.size.toLong(),
                executable = executable,
            ),
            bytes,
        )
    }
}

public object McfppProjectLocator {
    public fun manifestBeside(mcfppJson: Path): Path =
        mcfppJson.toAbsolutePath().normalize().parent.resolve("mcfpm.toml")
}
