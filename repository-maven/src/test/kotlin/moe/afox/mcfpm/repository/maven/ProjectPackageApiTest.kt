package moe.afox.mcfpm.repository.maven

import moe.afox.mcfpm.core.Hashing
import moe.afox.mcfpm.core.LockfileCodec
import moe.afox.mcfpm.core.ReproducibleZip
import moe.afox.mcfpm.model.ArtifactDescriptor
import moe.afox.mcfpm.model.CanonicalJson
import moe.afox.mcfpm.model.FeatureDefinition
import moe.afox.mcfpm.model.PackageId
import moe.afox.mcfpm.model.PackageManifest
import moe.afox.mcfpm.model.PayloadType
import moe.afox.mcfpm.model.SemVer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectPackageApiTest {
    @Test fun `unsigned MNI installs from a configured Maven repository with default policy`() {
        val root = Files.createTempDirectory("mcfpm-project-mni")
        try {
            val repository = root.resolve("repository")
            val versionDirectory = Files.createDirectories(repository.resolve("example/native/1.0.0"))
            val jar = ReproducibleZip.fromEntries(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".encodeToByteArray()))
            val manifest = PackageManifest(
                packageId = PackageId.parse("example:native"),
                version = SemVer.parse("1.0.0"),
                license = "MIT",
                artifacts = listOf(ArtifactDescriptor(
                    PayloadType.JVM_PLUGIN, "mni", extension = "jar",
                    sha256 = Hashing.sha256(jar), size = jar.size.toLong(), executable = true,
                )),
            )
            Files.write(versionDirectory.resolve("native-1.0.0-mni.jar"), jar)
            Files.write(versionDirectory.resolve("native-1.0.0.mcfpkg"), CanonicalJson.encodeManifest(manifest))
            Files.writeString(versionDirectory.parent.resolve("maven-metadata.xml"),
                "<metadata><versioning><versions><version>1.0.0</version></versions></versioning></metadata>")
            val project = Files.writeString(root.resolve("manifest.toml"), """
                schema = 1
                [package]
                id = "example:consumer"
                version = "1.0.0"
                license = "MIT"
                [dependencies]
                "example:native" = "=1.0.0"
                [tool]
                default-repository = "local"
                [tool.repositories]
                local = "${repository.toUri()}"
            """.trimIndent())
            val lock = root.resolve("project.lock")
            val input = mapOf<String, Any>(
                "manifest" to project, "lockfile" to lock,
                "cacheDirectory" to root.resolve("cache"), "trustStore" to root.resolve("trust.toml"),
            )

            val installed = ProjectPackageApi.prepare(input)
            assertEquals(true, installed["success"], installed.toString())
            Files.write(lock, installed["lock"] as ByteArray)
            Files.writeString(project, Files.readString(project) + "\n[tool.options]\nrequire-trusted-executables = \"true\"\n")
            val strict = ProjectPackageApi.prepare(input + mapOf("locked" to true, "offline" to true))
            assertEquals(false, strict["success"], strict.toString())
            assertTrue(strict["diagnostics"].toString().contains("MCFPM-TRUST-001"))
            assertContentEquals(installed["lock"] as ByteArray, Files.readAllBytes(lock))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `valid locks are reused until explicit update and failed preparation never writes the lock`() {
        val root = Files.createTempDirectory("mcfpm-project-api")
        try {
            val repository = Files.createDirectories(root.resolve("repository"))
            fun publish(versions: List<String>) {
                val artifact = Files.createDirectories(repository.resolve("example/library"))
                Files.writeString(artifact.resolve("maven-metadata.xml"), "<metadata><groupId>example</groupId><artifactId>library</artifactId><versioning><versions>" +
                    versions.joinToString("") { "<version>$it</version>" } + "</versions></versioning></metadata>")
                versions.forEach { version ->
                    val directory = Files.createDirectories(artifact.resolve(version))
                    val manifest = PackageManifest(packageId = PackageId.parse("example:library"), version = SemVer.parse(version), license = "MIT",
                        features = listOf(FeatureDefinition("extra")))
                    Files.write(directory.resolve("library-$version.mcfpkg"), CanonicalJson.encodeManifest(manifest))
                }
            }
            val manifest = Files.writeString(root.resolve("manifest.toml"), """
                schema = 1
                [package]
                id = "example:consumer"
                version = "1.0.0"
                license = "MIT"
                [dependencies]
                "example:library" = "^1.0.0"
                [tool]
                default-repository = "local"
                [tool.repositories]
                local = "${repository.toUri()}"
                [tool.bindings]
                example = "local"
            """.trimIndent())
            val lock = root.resolve("project.lock")
            val input = mapOf<String, Any>("manifest" to manifest, "lockfile" to lock, "cacheDirectory" to root.resolve("cache"))
            publish(listOf("1.0.0"))
            val first = ProjectPackageApi.prepare(input)
            assertEquals(true, first["success"], first.toString())
            assertFalse(Files.exists(lock), "The facade returns candidate bytes without writing user files")
            Files.write(lock, first["lock"] as ByteArray)
            publish(listOf("1.0.0", "1.1.0"))
            val reused = ProjectPackageApi.prepare(input + ("locked" to true))
            assertContentEquals(first["lock"] as ByteArray, reused["lock"] as ByteArray)
            val updated = ProjectPackageApi.prepare(input + ("update" to true))
            assertEquals("1.1.0", LockfileCodec.decode(updated["lock"] as ByteArray).packages.single().version.toString())
            Files.writeString(manifest, Files.readString(manifest).replace("^1.0.0", "^2.0.0"))
            val failed = ProjectPackageApi.prepare(input + ("locked" to true))
            assertEquals(false, failed["success"])
            assertContentEquals(first["lock"] as ByteArray, Files.readAllBytes(lock))
            val plainManifest = Files.readString(manifest).replace("^2.0.0", "^1.0.0")
            Files.writeString(manifest, plainManifest.replace("\"example:library\" = \"^1.0.0\"",
                "\"example:library\" = { version = \"^1.0.0\", features = [\"extra\"] }"))
            val featured = ProjectPackageApi.prepare(input)
            assertEquals(true, featured["success"], featured.toString())
            assertEquals(listOf("extra"), LockfileCodec.decode(featured["lock"] as ByteArray).packages.single().selectedFeatures)
            Files.write(lock, featured["lock"] as ByteArray)
            Files.writeString(manifest, plainManifest)
            assertEquals(false, ProjectPackageApi.prepare(input + ("locked" to true))["success"], "Removing a feature invalidates its selection")
            assertContentEquals(featured["lock"] as ByteArray, Files.readAllBytes(lock))
            val unfeatured = ProjectPackageApi.prepare(input)
            assertEquals(true, unfeatured["success"], unfeatured.toString())
            assertEquals(emptyList(), LockfileCodec.decode(unfeatured["lock"] as ByteArray).packages.single().selectedFeatures)
        } finally { root.toFile().deleteRecursively() }
    }
}
