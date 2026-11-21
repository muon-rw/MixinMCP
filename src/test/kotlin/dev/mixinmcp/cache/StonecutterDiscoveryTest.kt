package dev.mixinmcp.cache

import dev.mixinmcp.startup.declaredGradlePluginVersion
import dev.mixinmcp.startup.hasGradlePlugin
import dev.mixinmcp.startup.isMinecraftProject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StonecutterDiscoveryTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun discoversManifestDirsThroughDepthTwo() {
        val rootManifest = File(folder.root, ".gradle/mixinmcp").apply { mkdirs() }
        val depth1Manifest = File(folder.root, "fabric/.gradle/mixinmcp").apply { mkdirs() }
        val depth2Manifest = File(folder.root, "versions/26.3-fabric/.gradle/mixinmcp").apply { mkdirs() }
        File(folder.root, "build/ignored/.gradle/mixinmcp").mkdirs()

        val found = DecompilationCacheService.discoverManifestDirs(folder.root.toPath())
        assertTrue(rootManifest.toPath() in found)
        assertTrue(depth1Manifest.toPath() in found)
        assertTrue(depth2Manifest.toPath() in found)
        assertEquals(3, found.size)
    }

    @Test
    fun startupChecksRecognizeLoaderSpecificBuildScripts() {
        val fabricBuild = File(folder.root, "build.fabric.gradle.kts")
        fabricBuild.writeText(
            """
            plugins {
                id("net.fabricmc.fabric-loom") version "1.10-SNAPSHOT"
                id("dev.mixinmcp.decompile") version "1.7.0"
            }
            """.trimIndent(),
        )

        assertTrue(isMinecraftProject(folder.root.toPath()))
        assertTrue(hasGradlePlugin(folder.root.toPath()))
        assertEquals("1.7.0", declaredGradlePluginVersion(folder.root.toPath()))
    }

    @Test
    fun startupChecksRecognizeDepthTwoStonecutterManifests() {
        val manifest = File(folder.root, "versions/1.21.1-neoforge/.gradle/mixinmcp/manifest.json")
        manifest.parentFile.mkdirs()
        manifest.writeText("{}")

        assertTrue(hasGradlePlugin(folder.root.toPath()))
        assertTrue(isMinecraftProject(folder.root.toPath()))
    }

    @Test
    fun startupChecksStayFalseWithoutPluginOrManifest() {
        File(folder.root, "build.fabric.gradle.kts").writeText("""plugins { id("java") }""")
        assertFalse(hasGradlePlugin(folder.root.toPath()))
        assertFalse(isMinecraftProject(folder.root.toPath()))
    }
}
