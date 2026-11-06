package moe.afox.mcfpm.mcfpp

import moe.afox.mcfpm.core.FetchedGraph
import moe.afox.mcfpm.core.Hashing
import moe.afox.mcfpm.core.InMemoryTrustStore
import moe.afox.mcfpm.core.KoreLockGraphAdapter
import moe.afox.mcfpm.core.ReproducibleZip
import moe.afox.mcfpm.core.TrustGrant
import moe.afox.mcfpm.model.ArtifactDescriptor
import moe.afox.mcfpm.model.DiagnosticCode
import moe.afox.mcfpm.model.McfpmResult
import moe.afox.mcfpm.model.PackageId
import moe.afox.mcfpm.model.PayloadRef
import moe.afox.mcfpm.model.PayloadType
import moe.afox.mcfpm.model.ResolvedGraph
import moe.afox.mcfpm.model.ResolvedPackage
import moe.afox.mcfpm.model.ResolvedEdge
import moe.afox.mcfpm.model.SemVer
import moe.afox.mcfpm.model.VersionRequirement
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import top.mcfpp.api.library.LibraryCompilerApi

class McfppAdapterTest {
    @Test
    fun `formal ABI passes a complete graph and closes the successful session`() {
        LibraryCompilerApi.reset()
        val temporary = createTempDirectory("mcfpm-current-mcfpp")
        val config = Files.writeString(temporary.resolve("mcfpp.json"), "{}")
        val libraries = listOf("c", "b", "a").map { name ->
            McfppLibraryPayload(
                packageId = PackageId.parse("test:$name"),
                classifier = "mcfpp",
                binaryLibrary = "binary-$name".encodeToByteArray(),
                moduleJson = "{\"$name\":{\"base\":{},\"packages\":{}}}".encodeToByteArray(),
                moduleResources = mapOf("datapack/$name/data/value.txt" to "resource-$name".encodeToByteArray()),
                version = "1.0.0",
                sha256 = ByteArray(32) { name.first().code.toByte() },
            )
        }

        val result = assertIs<McfpmResult.Success<McfppCompilationResult>>(
            CurrentMcfppCompilerAdapter(javaClass.classLoader).compile(McfppCompilationRequest(config, libraries,
                listOf(
                    McfppLockedPackage("test:c", "1.0.0", emptyList()),
                    McfppLockedPackage("test:b", "1.0.0", listOf(McfppLockedDependency("test:c", "1.0.0"))),
                    McfppLockedPackage("test:a", "1.0.0", listOf(McfppLockedDependency("test:b", "1.0.0"))),
                ))),
        ).value

        assertEquals(3, result.loadedLibraries)
        assertEquals(3, result.loadedModules)
        assertEquals(1, LibraryCompilerApi.opened)
        assertEquals(1, LibraryCompilerApi.closed)
        val wireLibraries = LibraryCompilerApi.request.getValue("libraries") as List<*>
        assertEquals(listOf("test:c", "test:b", "test:a"), wireLibraries.map { (it as Map<*, *>)["coordinate"] })
        val first = wireLibraries.first() as Map<*, *>
        assertEquals("1.0.0", first["version"])
        assertTrue((first["sha256"] as ByteArray).contentEquals(libraries.first().sha256))
        assertFalse(first["binary"] === libraries.first().binaryLibrary)
        assertEquals("datapack", result.outputs.single().kind)
        assertEquals(3, (LibraryCompilerApi.request["lockedPackages"] as List<*>).size)
    }

    @Test
    fun `current MCFPP bridge returns stable failure for missing compiler ABI`() {
        val directory = createTempDirectory("mcfpm-incompatible-mcfpp")
        val config = Files.writeString(directory.resolve("mcfpp.json"), "{}")
        val emptyLoader = java.net.URLClassLoader(emptyArray(), ClassLoader.getPlatformClassLoader())

        emptyLoader.use {
            val failure = assertIs<McfpmResult.Failure>(
                CurrentMcfppCompilerAdapter(it).compile(config, emptyList()),
            )
            assertEquals(DiagnosticCode.MCFPP_INTEGRATION_FAILED, failure.diagnostics.single().code)
        }
    }

    @Test
    fun `formal ABI rejects a newer version before opening a session`() {
        LibraryCompilerApi.reset()
        LibraryCompilerApi.version = 2
        val config = Files.writeString(createTempDirectory("mcfpm-abi-version").resolve("mcfpp.json"), "{}")
        val failure = assertIs<McfpmResult.Failure>(CurrentMcfppCompilerAdapter(javaClass.classLoader).compile(config, emptyList()))
        assertTrue(failure.diagnostics.single().message.contains("ABI: 2"))
        assertEquals(0, LibraryCompilerApi.opened)
        LibraryCompilerApi.reset()
    }

    @Test
    fun `compiler diagnostics and cleanup failures remain observable`() {
        LibraryCompilerApi.reset()
        LibraryCompilerApi.mode = "failure"
        LibraryCompilerApi.failClose = true
        val config = Files.writeString(createTempDirectory("mcfpm-abi-failure").resolve("mcfpp.json"), "{}")
        val failure = assertIs<McfpmResult.Failure>(CurrentMcfppCompilerAdapter(javaClass.classLoader).compile(config, emptyList()))
        assertEquals("LIB_BODY_UNSUPPORTED", failure.diagnostics.first().context["compilerCode"])
        assertEquals("test:a", failure.diagnostics.first().context["coordinate"])
        assertEquals("7", failure.diagnostics.first().context["record"])
        assertTrue(failure.diagnostics.last().message.contains("fixture close failure"))
        assertEquals(1, LibraryCompilerApi.closed)
    }

    @Test
    fun `compile exception keeps its root cause and suppressed close failure`() {
        LibraryCompilerApi.reset()
        LibraryCompilerApi.mode = "throw"
        LibraryCompilerApi.failClose = true
        val config = Files.writeString(createTempDirectory("mcfpm-abi-exception").resolve("mcfpp.json"), "{}")
        val failure = assertIs<McfpmResult.Failure>(CurrentMcfppCompilerAdapter(javaClass.classLoader).compile(config, emptyList()))
        assertTrue(failure.diagnostics.single().message.contains("fixture compile failure"))
        assertTrue(failure.diagnostics.single().message.contains("suppressed: fixture close failure"))
        assertEquals(1, LibraryCompilerApi.closed)
    }

    @Test
    fun `missing library lock metadata never opens a compiler session`() {
        LibraryCompilerApi.reset()
        val config = Files.writeString(createTempDirectory("mcfpm-missing-lock").resolve("mcfpp.json"), "{}")
        val library = McfppLibraryPayload(PackageId.parse("test:a"), "mcfpp", byteArrayOf(1), "{}".encodeToByteArray(), emptyMap())
        val adapter = CurrentMcfppCompilerAdapter(javaClass.classLoader)
        assertIs<McfpmResult.Failure>(adapter.compile(config, listOf(library)))
        assertIs<McfpmResult.Failure>(adapter.compile(McfppCompilationRequest(config, listOf(library), emptyList())))
        assertEquals(0, LibraryCompilerApi.opened)
    }

    @Test
    fun `library stream rejects the old resource root`() {
        val archive = ReproducibleZip.fromEntries(listOf(
            "bin.mclib" to byteArrayOf(1), "module.json" to "{}".encodeToByteArray(),
            "resources/value.txt" to byteArrayOf(2),
        ))
        assertFailsWith<IllegalArgumentException> {
            McfppLibraryStreamLoader.load(PackageId.parse("test:a"), "mcfpp", archive.inputStream())
        }
    }

    @Test
    fun `Kore and MCFPP consume their own payload types from one lock graph`() {
        val temporary = createTempDirectory("mcfpm-shared-lock")
        val packageId = PackageId.parse("test:shared")
        val datapack = PayloadRef(packageId, PayloadType.MINECRAFT_DATAPACK, "datapack")
        val library = PayloadRef(packageId, PayloadType.MCFPP_LIBRARY, "mcfpp")
        val datapackBytes = ReproducibleZip.fromEntries(
            listOf("pack.mcmeta" to "{\"pack\":{\"pack_format\":48}}".encodeToByteArray()),
        )
        val libraryBytes = ReproducibleZip.fromEntries(
            listOf("bin.mclib" to byteArrayOf(1), "module.json" to "{}".encodeToByteArray()),
        )
        val datapackPath = Files.write(temporary.resolve("datapack.zip"), datapackBytes)
        val libraryPath = Files.write(temporary.resolve("mcfpp.zip"), libraryBytes)
        val graph = ResolvedGraph(
            "1",
            listOf(packageId),
            listOf(
                ResolvedPackage(
                    packageId,
                    SemVer.parse("1.0.0"),
                    "file:///repo/",
                    "a".repeat(64),
                    artifacts = listOf(
                        ArtifactDescriptor(datapack.type, datapack.classifier, sha256 = Hashing.sha256(datapackBytes), size = datapackBytes.size.toLong()),
                        ArtifactDescriptor(library.type, library.classifier, sha256 = Hashing.sha256(libraryBytes), size = libraryBytes.size.toLong()),
                    ),
                ),
            ),
            emptyList(),
            listOf(datapack, library),
        )
        val fetched = FetchedGraph(graph, mapOf(datapack to datapackPath, library to libraryPath))

        assertEquals(listOf("datapack"), KoreLockGraphAdapter.bindings(graph).map { it.classifier })
        val libraries = assertIs<McfpmResult.Success<List<McfppLibraryPayload>>>(McfppDependencyAdapter(fetched).libraries()).value
        assertEquals(listOf("mcfpp"), libraries.map { it.classifier })
        val request = assertIs<McfpmResult.Success<McfppCompilationRequest>>(
            McfppDependencyAdapter(fetched).compilationRequest(temporary.resolve("mcfpp.json"), InMemoryTrustStore()),
        ).value
        assertEquals(listOf(McfppLockedPackage("test:shared", "1.0.0", emptyList())), request.lockedPackages)
        assertEquals(datapackPath, request.datapacks.single().path)
        assertEquals("1.0.0", request.libraries.single().version)
        assertTrue(request.libraries.single().sha256!!.contentEquals(
            java.security.MessageDigest.getInstance("SHA-256").digest(libraryBytes)))
        Files.delete(libraryPath)
        assertIs<McfpmResult.Failure>(McfppDependencyAdapter(fetched).compilationRequest(
            temporary.resolve("mcfpp.json"), InMemoryTrustStore()))
    }

    @Test
    fun `loads three level libraries through streams in lock order`() {
        val temporary = createTempDirectory("mcfpm-mcfpp-libraries")
        val references = listOf("c", "b", "a").map { name ->
            PayloadRef(PackageId.parse("test:$name"), PayloadType.MCFPP_LIBRARY, "mcfpp")
        }
        val paths = linkedMapOf<PayloadRef, java.nio.file.Path>()
        val packages = references.map { reference ->
            val bytes = ReproducibleZip.fromEntries(
                listOf(
                    "bin.mclib" to "binary-${reference.packageId.name}".encodeToByteArray(),
                    "module.json" to "{\"name\":\"${reference.packageId.name}\"}".encodeToByteArray(),
                    "datapack/${reference.packageId.name}/data/value.txt" to reference.packageId.value.encodeToByteArray(),
                ),
            )
            val path = Files.createTempFile(temporary, "library", ".zip")
            Files.write(path, bytes)
            paths[reference] = path
            ResolvedPackage(
                reference.packageId,
                SemVer.parse("1.0.0"),
                "file:///repo/",
                "a".repeat(64),
                artifacts = listOf(
                    ArtifactDescriptor(reference.type, reference.classifier, sha256 = Hashing.sha256(bytes), size = bytes.size.toLong()),
                ),
            )
        }
        val fetched = FetchedGraph(
            ResolvedGraph("1", listOf(references.last().packageId), packages, listOf(
                ResolvedEdge(references[1].packageId, references[0].packageId, VersionRequirement.parse("^1.0.0")),
                ResolvedEdge(references[2].packageId, references[1].packageId, VersionRequirement.parse("^1.0.0")),
            ), references),
            paths,
        )

        val libraries = assertIs<McfpmResult.Success<List<McfppLibraryPayload>>>(
            McfppDependencyAdapter(fetched).libraries(),
        ).value

        assertEquals(listOf("test:c", "test:b", "test:a"), libraries.map { it.packageId.value })
        assertTrue(libraries.all { "datapack/${it.packageId.name}/data/value.txt" in it.moduleResources })
        assertTrue(libraries.all { it.version == "1.0.0" && it.sha256?.size == 32 })
        val request = assertIs<McfpmResult.Success<McfppCompilationRequest>>(
            McfppDependencyAdapter(fetched).compilationRequest(temporary.resolve("mcfpp.json"), InMemoryTrustStore()),
        ).value
        assertEquals(listOf(McfppLockedDependency("test:b", "1.0.0")), request.lockedPackages.last().dependencies)
    }

    @Test
    fun `executable plugin requires exact package fingerprint trust`() {
        LibraryCompilerApi.reset()
        val temporary = createTempDirectory("mcfpm-mcfpp-plugin")
        val packageId = PackageId.parse("test:plugin")
        val reference = PayloadRef(packageId, PayloadType.JVM_PLUGIN, "plugin")
        val bytes = ReproducibleZip.fromEntries(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".encodeToByteArray()))
        val path = Files.createTempFile(temporary, "plugin", ".jar")
        Files.write(path, bytes)
        val fingerprint = "b".repeat(64)
        val descriptor = ArtifactDescriptor(
            PayloadType.JVM_PLUGIN,
            "plugin",
            extension = "jar",
            sha256 = Hashing.sha256(bytes),
            size = bytes.size.toLong(),
            executable = true,
        )
        val fetched = FetchedGraph(
            ResolvedGraph(
                "1",
                listOf(packageId),
                listOf(
                    ResolvedPackage(
                        packageId,
                        SemVer.parse("1.0.0"),
                        "file:///repo/",
                        "a".repeat(64),
                        signatureFingerprint = fingerprint,
                        artifacts = listOf(descriptor),
                    ),
                ),
                emptyList(),
                listOf(reference),
            ),
            mapOf(reference to path),
        )

        val untrusted = assertIs<McfpmResult.Failure>(TrustedMcfppPluginLoader(InMemoryTrustStore()).load(fetched))
        assertEquals(DiagnosticCode.UNTRUSTED_EXECUTABLE, untrusted.diagnostics.single().code)
        assertIs<McfpmResult.Failure>(McfppDependencyAdapter(fetched).compilationRequest(
            temporary.resolve("mcfpp.json"), InMemoryTrustStore()))
        val request = assertIs<McfpmResult.Success<McfppCompilationRequest>>(
            McfppDependencyAdapter(fetched).compilationRequest(temporary.resolve("mcfpp.json"),
                InMemoryTrustStore(listOf(TrustGrant(packageId, fingerprint)))),
        ).value
        assertEquals(path, request.plugins.single().path)
        val trusted = assertIs<McfpmResult.Success<List<java.net.URLClassLoader>>>(
            TrustedMcfppPluginLoader(InMemoryTrustStore(listOf(TrustGrant(packageId, fingerprint)))).load(fetched),
        ).value
        assertEquals(1, trusted.size)
        assertTrue(trusted.single().loadClass(LibraryCompilerApi::class.java.name) === LibraryCompilerApi::class.java)
        assertTrue(trusted.single().parent === LibraryCompilerApi::class.java.classLoader)
        trusted.forEach(java.net.URLClassLoader::close)
        val bundledApi = ReproducibleZip.fromEntries(listOf("top/mcfpp/api/library/LibraryCompilerApi.class" to byteArrayOf(1)))
        Files.write(path, bundledApi)
        val spoofed = fetched.copy(graph = fetched.graph.copy(packages = listOf(
            fetched.graph.packages.single().copy(artifacts = listOf(descriptor.copy(
                sha256 = Hashing.sha256(bundledApi), size = bundledApi.size.toLong()))),
        )))
        val rejected = assertIs<McfpmResult.Failure>(TrustedMcfppPluginLoader(
            InMemoryTrustStore(listOf(TrustGrant(packageId, fingerprint))), javaClass.classLoader).load(spoofed))
        assertTrue(rejected.diagnostics.single().message.contains("bundles compiler/API classes"))
    }

    @Test
    fun `legacy includes and jars warn during migration and fail publication`() {
        val directory = createTempDirectory("mcfpm-mcfpp-project")
        val config = directory.resolve("mcfpp.json")
        Files.writeString(config, """{"includes":["legacy.mclib"],"jars":["legacy.jar"]}""")

        val legacy = McfppLegacyConfigInspector.inspect(config)

        assertTrue(legacy.isPresent)
        assertTrue(McfppLegacyConfigInspector.migrationDiagnostics(legacy).isNotEmpty())
        assertIs<McfpmResult.Failure>(McfppLegacyConfigInspector.validateForPublish(legacy))
        assertEquals(directory.resolve("mcfpm.toml"), McfppProjectLocator.manifestBeside(config))
    }
}
