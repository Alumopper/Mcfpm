package moe.afox.mcfpm.mcfpp

import moe.afox.mcfpm.model.Diagnostic
import moe.afox.mcfpm.model.DiagnosticCode
import moe.afox.mcfpm.model.DiagnosticSeverity
import moe.afox.mcfpm.model.McfpmResult
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path

/** Runtime-only LibraryCompilerApi v1 bridge; no compiler implementation dependency. */
public class CurrentMcfppCompilerAdapter(
    private val compilerClassLoader: ClassLoader = Thread.currentThread().contextClassLoader,
) {
    public fun compile(configuration: Path, libraries: List<McfppLibraryPayload>): McfpmResult<McfppCompilationResult> {
        if (libraries.isNotEmpty()) return integrationFailure(IllegalArgumentException(
            "A complete lockedPackages graph is required; use compile(McfppCompilationRequest)",
        ))
        return compile(McfppCompilationRequest(configuration, libraries, emptyList()))
    }

    public fun compile(request: McfppCompilationRequest): McfpmResult<McfppCompilationResult> {
        var compilerDiagnostics: List<Diagnostic> = emptyList()
        return try {
        require(Files.isRegularFile(request.configuration)) { "MCFPP configuration does not exist: ${request.configuration}" }
        val api = CompilerApi.resolve(compilerClassLoader)
        val session = api.openSession.invoke(null, request.toCompilerRequest(api.owner.classLoader)) as? AutoCloseable
            ?: error("LibraryCompilerApi.openSession did not return a session")
        session.use {
            val result = api.compile.invoke(null, session).wireMap("compile result")
            val success = result.required<Boolean>("success")
            val libraries = result.nonnegativeInt("loadedLibraries")
            val modules = result.nonnegativeInt("loadedModules")
            val errors = result.nonnegativeInt("compilerErrors")
            val diagnostics = result.required<List<*>>("diagnostics").map(::readDiagnostic)
            compilerDiagnostics = diagnostics
            val outputs = result.required<List<*>>("outputs").map { item ->
                val output = item.wireMap("output")
                McfppCompilationOutput(output.required("kind"), output.required("path"))
            }
            if (!success || errors != 0 || diagnostics.any { it.severity == DiagnosticSeverity.ERROR }) {
                McfpmResult.Failure(if (diagnostics.any { it.severity == DiagnosticSeverity.ERROR }) diagnostics else diagnostics +
                    Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, DiagnosticSeverity.ERROR,
                        "MCFPP compilation failed with $errors compiler error(s)"))
            } else McfpmResult.Success(McfppCompilationResult(libraries, modules, errors, diagnostics, outputs))
        }
        } catch (failure: Exception) {
            integrationFailure(failure, compilerDiagnostics)
        } catch (failure: LinkageError) {
            integrationFailure(failure, compilerDiagnostics)
        }
    }
}

public data class McfppLockedDependency(public val coordinate: String, public val version: String)
public data class McfppLockedPackage(
    public val coordinate: String,
    public val version: String,
    public val dependencies: List<McfppLockedDependency>,
)
public data class McfppArtifactPayload(
    public val coordinate: String,
    public val version: String,
    public val classifier: String,
    public val path: Path,
    public val sha256: ByteArray,
)
public data class McfppCompilationRequest(
    public val configuration: Path,
    public val libraries: List<McfppLibraryPayload>,
    public val lockedPackages: List<McfppLockedPackage>,
    public val plugins: List<McfppArtifactPayload> = emptyList(),
    public val resourcePacks: List<McfppArtifactPayload> = emptyList(),
    public val datapacks: List<McfppArtifactPayload> = emptyList(),
    public val hostClassLoader: ClassLoader? = null,
)
public data class McfppCompilationOutput(public val kind: String, public val path: Path)
public data class McfppCompilationResult(
    public val loadedLibraries: Int,
    public val loadedModules: Int,
    public val compilerErrors: Int,
    public val diagnostics: List<Diagnostic> = emptyList(),
    public val outputs: List<McfppCompilationOutput> = emptyList(),
)

private class CompilerApi(val owner: Class<*>, val openSession: Method, val compile: Method) {
    companion object {
        fun resolve(loader: ClassLoader): CompilerApi {
            val owner = loader.loadClass("top.mcfpp.api.library.LibraryCompilerApi")
            require(Modifier.isPublic(owner.modifiers) && Modifier.isFinal(owner.modifiers)) { "LibraryCompilerApi must be public final" }
            fun method(name: String, returns: Class<*>, vararg arguments: Class<*>): Method =
                owner.getMethod(name, *arguments).also {
                    require(Modifier.isStatic(it.modifiers) && it.returnType == returns) { "Incompatible LibraryCompilerApi.$name signature" }
                }
            val version = method("apiVersion", Int::class.javaPrimitiveType!!).invoke(null)
            require(version == 1) { "Unsupported compiler adapter ABI: $version (expected 1)" }
            val caps = method("capabilities", Map::class.java).invoke(null).wireMap("capabilities")
            require(caps.required<Int>("apiVersion") == 1) { "Inconsistent compiler adapter ABI" }
            val minimum = caps.required<Int>("minimumJava")
            require(minimum > 0 && Runtime.version().feature() >= minimum) { "Compiler requires Java $minimum" }
            val formats = caps.required<List<*>>("formats")
            require(formats.all { it is Int } && 1 in formats) { "Compiler does not support library format v1" }
            val semantics = caps.required<List<*>>("semantics")
            require(semantics.all { it is String } && "mcfpp.source/1" in semantics) { "Unsupported library semantics" }
            val runtimes = caps.required<List<*>>("runtimeAbis")
            require(runtimes.all { it is String } && "mcfpp.runtime/1" in runtimes) { "Unsupported library runtime ABI" }
            return CompilerApi(owner, method("openSession", AutoCloseable::class.java, Map::class.java),
                method("compile", Map::class.java, AutoCloseable::class.java))
        }
    }
}

/** Shared JDK-only wire construction for direct compilation and installed-project hosts. */
internal fun McfppCompilationRequest.toCompilerRequest(apiLoader: ClassLoader): Map<String, Any> {
    val locked = lockedPackages.associateBy { it.coordinate }
    require(locked.size == lockedPackages.size) { "Duplicate locked package coordinate" }
    lockedPackages.forEach { pkg ->
        require(pkg.coordinate.isNotBlank() && pkg.version.isNotBlank()) { "Missing locked package identity" }
        pkg.dependencies.forEach { dep ->
            require(locked[dep.coordinate]?.version == dep.version) { "Missing or inconsistent locked dependency: $dep" }
        }
    }
    fun identity(coordinate: String, version: String) {
        require(locked[coordinate]?.version == version) { "Missing or inconsistent lock metadata for $coordinate@$version" }
    }
    val seen = mutableSetOf<Pair<String, String>>()
    val positions = libraries.mapIndexed { index, library -> library.packageId.value to index }.toMap()
    val libraryMaps = libraries.mapIndexed { index, lib ->
        val version = requireNotNull(lib.version) { "Library version is missing: ${lib.packageId}" }
        val digest = requireNotNull(lib.sha256) { "Library digest is missing: ${lib.packageId}" }
        identity(lib.packageId.value, version)
        require(seen.add(lib.packageId.value to lib.classifier)) { "Duplicate library payload" }
        locked.getValue(lib.packageId.value).dependencies.forEach { dep ->
            require(positions[dep.coordinate]?.let { it < index } != false) { "Libraries are not in dependency order: ${dep.coordinate}" }
        }
        require(digest.size == 32) { "Library SHA-256 must contain 32 bytes" }
        lib.moduleResources.keys.forEach(::validateLibraryResourcePath)
        mapOf("coordinate" to lib.packageId.value, "version" to version, "classifier" to lib.classifier,
            "sha256" to digest.copyOf(), "binary" to lib.binaryLibrary.copyOf(), "moduleJson" to lib.moduleJson.copyOf(),
            "resources" to lib.moduleResources.mapValues { it.value.copyOf() })
    }
    fun artifacts(items: List<McfppArtifactPayload>): List<Map<String, Any>> = items.map {
        identity(it.coordinate, it.version)
        require(it.sha256.size == 32) { "Artifact SHA-256 must contain 32 bytes" }
        require(Files.isRegularFile(it.path)) { "Installed artifact is missing: ${it.path}" }
        mapOf("coordinate" to it.coordinate, "version" to it.version, "classifier" to it.classifier,
            "path" to it.path.toAbsolutePath().normalize(), "sha256" to it.sha256.copyOf())
    }
    val host = hostClassLoader ?: apiLoader
    val apiName = "top.mcfpp.api.library.LibraryCompilerApi"
    require(host.loadClass(apiName) === apiLoader.loadClass(apiName)) { "hostClassLoader does not share the compiler API identity" }
    return mapOf("apiVersion" to 1, "configuration" to configuration.toAbsolutePath().normalize(), "libraries" to libraryMaps,
        "lockedPackages" to lockedPackages.map { pkg -> mapOf("coordinate" to pkg.coordinate, "version" to pkg.version,
            "dependencies" to pkg.dependencies.map { mapOf("coordinate" to it.coordinate, "version" to it.version) }) },
        "plugins" to artifacts(plugins), "resourcePacks" to artifacts(resourcePacks), "datapacks" to artifacts(datapacks),
        "hostClassLoader" to host)
}

private fun Any?.wireMap(label: String): Map<*, *> {
    require(this is Map<*, *> && keys.all { it is String }) { "Invalid $label map" }
    return this
}
private inline fun <reified T> Map<*, *>.required(key: String): T = this[key] as? T ?: error("Missing or invalid ABI field: $key")
private fun Map<*, *>.nonnegativeInt(key: String): Int = required<Int>(key).also { require(it >= 0) { "Negative $key" } }
private fun readDiagnostic(value: Any?): Diagnostic {
    val map = value.wireMap("diagnostic")
    val severity = when (map.required<String>("severity")) {
        "error" -> DiagnosticSeverity.ERROR
        "warning" -> DiagnosticSeverity.WARNING
        "info" -> DiagnosticSeverity.INFO
        else -> error("Invalid diagnostic severity")
    }
    val context = linkedMapOf("compilerCode" to map.required<String>("code"))
    for (key in listOf("coordinate", "version", "classifier", "entry", "declaration")) {
        map[key]?.let { require(it is String) { "Invalid diagnostic $key" }; context[key] = it }
    }
    map["section"]?.let { require(it is Int); context["section"] = it.toString() }
    for (key in listOf("record", "byteOffset")) map[key]?.let { require(it is Long); context[key] = it.toString() }
    return Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED, severity, map.required("message"), context)
}
private fun integrationFailure(failure: Throwable, diagnostics: List<Diagnostic> = emptyList()): McfpmResult.Failure {
    fun describe(error: Throwable): String {
        val actual = if (error is InvocationTargetException) error.targetException else error
        val suppressed = error.suppressed.toList() + if (actual !== error) actual.suppressed.toList() else emptyList()
        val cause = actual.cause?.takeIf { it !== actual }?.let { "; caused by: ${describe(it)}" }.orEmpty()
        return (actual.message ?: actual.javaClass.name) + cause + suppressed.joinToString("") { "; suppressed: ${describe(it)}" }
    }
    return McfpmResult.Failure(diagnostics + Diagnostic(DiagnosticCode.MCFPP_INTEGRATION_FAILED,
        DiagnosticSeverity.ERROR, "MCFPP compiler integration failed: ${describe(failure)}"))
}
