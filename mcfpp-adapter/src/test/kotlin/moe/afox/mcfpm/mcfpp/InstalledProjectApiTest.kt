package moe.afox.mcfpm.mcfpp

import moe.afox.mcfpm.core.ContentAddressedCache
import moe.afox.mcfpm.core.Hashing
import moe.afox.mcfpm.core.LockfileCodec
import moe.afox.mcfpm.core.PackageManifestCodec
import moe.afox.mcfpm.core.ReproducibleZip
import moe.afox.mcfpm.model.ArtifactDescriptor
import moe.afox.mcfpm.model.Dependency
import moe.afox.mcfpm.model.PackageId
import moe.afox.mcfpm.model.PackageManifest
import moe.afox.mcfpm.model.PayloadRef
import moe.afox.mcfpm.model.PayloadType
import moe.afox.mcfpm.model.ResolvedGraph
import moe.afox.mcfpm.model.ResolvedPackage
import moe.afox.mcfpm.model.SemVer
import moe.afox.mcfpm.model.VersionRequirement
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import top.mcfpp.api.library.LibraryCompilerApi

class InstalledProjectApiTest {
    @Test
    fun `Java facade prepares the existing cache as the compiler ABI without modifying the lock`() {
        val fixture = installed()
        val before = Files.readAllBytes(fixture.lock)
        val facade = McfppInstalledProjectApi::class.java
        val method = facade.getMethod("prepare", Map::class.java)
        assertTrue(Modifier.isPublic(facade.modifiers) && Modifier.isFinal(facade.modifiers))
        assertTrue(Modifier.isStatic(method.modifiers))
        assertEquals(Map::class.java, method.returnType)

        val result = McfppInstalledProjectApi.prepare(fixture.input)

        assertEquals(true, result["success"])
        val request = result["request"] as Map<*, *>
        assertEquals(1, request["apiVersion"])
        assertEquals(fixture.configuration, request["configuration"])
        val library = (request["libraries"] as List<*>).single() as Map<*, *>
        assertEquals("test:library", library["coordinate"])
        assertEquals("1.0.0", library["version"])
        assertEquals("mcfpp", library["classifier"])
        assertTrue((library["sha256"] as ByteArray).contentEquals(fixture.digest))
        assertTrue((library["binary"] as ByteArray).contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(setOf("datapack/library/data/value.txt"), (library["resources"] as Map<*, *>).keys)
        val locked = (request["lockedPackages"] as List<*>).single() as Map<*, *>
        assertEquals("test:library", locked["coordinate"])
        assertEquals(emptyList<Any>(), locked["dependencies"])
        assertEquals(emptyList<Any>(), request["plugins"])
        assertTrue(request["hostClassLoader"] === LibraryCompilerApi::class.java.classLoader)
        assertJdkValue(result)
        assertTrue(before.contentEquals(Files.readAllBytes(fixture.lock)))
    }

    @Test
    fun `installed MNI is available to the compiler unless the project requires a trusted signing key`() {
        val fixture = installed()
        val graph = LockfileCodec.decode(Files.readAllBytes(fixture.lock))
        val pkg = graph.packages.single()
        val jar = ReproducibleZip.fromEntries(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".encodeToByteArray()))
        val mni = ArtifactDescriptor(PayloadType.JVM_PLUGIN, "mni", extension = "jar",
            sha256 = Hashing.sha256(jar), size = jar.size.toLong(), executable = true)
        val cachePath = ContentAddressedCache(fixture.input.getValue("cacheDirectory") as Path).contentPath(mni.sha256)
        Files.createDirectories(cachePath.parent)
        Files.write(cachePath, jar)
        Files.write(fixture.lock, LockfileCodec.encode(graph.copy(
            packages = listOf(pkg.copy(artifacts = pkg.artifacts + mni)),
            loadOrder = listOf(PayloadRef(pkg.packageId, mni.type, mni.classifier)) + graph.loadOrder,
        )))

        val prepared = McfppInstalledProjectApi.prepare(fixture.input)
        assertEquals(true, prepared["success"], prepared.toString())
        val request = prepared["request"] as Map<*, *>
        val plugin = (request["plugins"] as List<*>).single() as Map<*, *>
        assertEquals(cachePath, plugin["path"])

        val strict = fixture.manifest.copy(tool = fixture.manifest.tool.copy(
            options = mapOf("require-trusted-executables" to "true"),
        ))
        Files.write(fixture.manifestPath, PackageManifestCodec.encode(strict))
        assertFailure(McfppInstalledProjectApi.prepare(fixture.input), "trusted signing key")
    }

    @Test
    fun `missing cache returns an install diagnostic and leaves the lock unchanged`() {
        val fixture = installed()
        Files.delete(fixture.cached)
        val before = Files.readAllBytes(fixture.lock)
        val result = McfppInstalledProjectApi.prepare(fixture.input)
        assertFailure(result, "mcfpm install")
        val diagnostic = (result["diagnostics"] as List<*>).first() as Map<*, *>
        assertEquals("MCFPM-CACHE-001", diagnostic["code"])
        assertTrue(before.contentEquals(Files.readAllBytes(fixture.lock)))
    }

    @Test
    fun `corrupt cache is rejected using the locked digest without fetching a replacement`() {
        val fixture = installed()
        Files.write(fixture.cached, byteArrayOf(9, 9, 9))
        val before = Files.readAllBytes(fixture.lock)
        assertFailure(McfppInstalledProjectApi.prepare(fixture.input), "mcfpm install")
        assertTrue(before.contentEquals(Files.readAllBytes(fixture.lock)))
        assertFalse(Files.exists(fixture.cached)) // The SDK removes corrupt cache objects even offline.
    }

    @Test
    fun `manifest roots version features and target must still match the installed lock`() {
        val fixture = installed()
        val before = Files.readAllBytes(fixture.lock)
        val variants = listOf(
            fixture.manifest.copy(dependencies = emptyList()) to "roots",
            fixture.manifest.copy(dependencies = listOf(Dependency(PackageId.parse("test:library"), VersionRequirement.parse("^2.0.0")))) to "version",
            fixture.manifest.copy(dependencies = listOf(Dependency(PackageId.parse("test:library"), VersionRequirement.parse("^1.0.0"), listOf("extra")))) to "features",
            fixture.manifest.copy(minecraft = "1.21.5") to "target",
        )
        for ((manifest, expected) in variants) {
            Files.write(fixture.manifestPath, PackageManifestCodec.encode(manifest))
            assertFailure(McfppInstalledProjectApi.prepare(fixture.input), expected)
        }
        assertTrue(before.contentEquals(Files.readAllBytes(fixture.lock)))
    }

    private fun assertFailure(result: Map<String, Any>, expected: String) {
        assertEquals(false, result["success"])
        assertFalse("request" in result)
        val diagnostics = result["diagnostics"] as List<*>
        assertTrue(diagnostics.any { ((it as Map<*, *>)["message"] as String).contains(expected) })
    }

    private fun assertJdkValue(value: Any?) {
        when (value) {
            is String, is Int, is Long, is Boolean, is ByteArray, is Path, is ClassLoader -> Unit
            is List<*> -> value.forEach(::assertJdkValue)
            is Map<*, *> -> value.forEach { (key, item) -> assertTrue(key is String); assertJdkValue(item) }
            else -> error("Non-JDK ABI value: ${value?.javaClass}")
        }
    }

    private fun installed(): Fixture {
        val directory = createTempDirectory("mcfpm-installed-project").toAbsolutePath().normalize()
        val configuration = Files.writeString(directory.resolve("mcfpp.json"), "{}")
        val libraryId = PackageId.parse("test:library")
        val manifest = PackageManifest(PackageManifest.SCHEMA_VERSION, PackageId.parse("test:consumer"),
            SemVer.parse("1.0.0"), "MIT", minecraft = "1.21.4", dependencies = listOf(
                Dependency(libraryId, VersionRequirement.parse("^1.0.0")),
            ))
        val manifestPath = Files.write(directory.resolve("mcfpm.toml"), PackageManifestCodec.encode(manifest))
        val bytes = ReproducibleZip.fromEntries(listOf("bin.mclib" to byteArrayOf(1, 2, 3),
            "module.json" to "{}".encodeToByteArray(), "datapack/library/data/value.txt" to byteArrayOf(4)))
        val digest = Hashing.sha256(bytes)
        val artifact = ArtifactDescriptor(PayloadType.MCFPP_LIBRARY, "mcfpp", sha256 = digest, size = bytes.size.toLong())
        val graph = ResolvedGraph("1", listOf(libraryId), listOf(ResolvedPackage(libraryId, SemVer.parse("1.0.0"),
            // An unreachable origin proves a fresh process only needs the installed digest objects.
            "https://unreachable.invalid/maven/", "a".repeat(64), artifacts = listOf(artifact))), emptyList(),
            listOf(PayloadRef(libraryId, PayloadType.MCFPP_LIBRARY, "mcfpp")), minecraftVersion = "1.21.4")
        val lock = Files.write(directory.resolve("mcfpm.lock"), LockfileCodec.encode(graph))
        val cacheDirectory = directory.resolve("cache")
        val cached = ContentAddressedCache(cacheDirectory).contentPath(digest)
        Files.createDirectories(cached.parent)
        Files.write(cached, bytes)
        val input = mapOf<String, Any>("configuration" to configuration, "cacheDirectory" to cacheDirectory,
            "trustStore" to directory.resolve("trust.toml"), "compilerApiParent" to LibraryCompilerApi::class.java.classLoader)
        return Fixture(configuration, manifestPath, manifest, lock, cached,
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes), input)
    }

    private data class Fixture(val configuration: Path, val manifestPath: Path, val manifest: PackageManifest,
        val lock: Path, val cached: Path, val digest: ByteArray, val input: Map<String, Any>)
}
