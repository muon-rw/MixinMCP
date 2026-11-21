package dev.mixinmcp.tools.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolchainPathClassificationTest {

    private val projectPath = "/p"

    @Test
    fun loomCacheArtifactsAreLoomNotMerged() {
        val nfrtMerged =
            "/p/.gradle/loom-cache/minecraftMaven/net/minecraft/" +
                "nfrt-net.neoforged.neoforge_26.1.2-minecraft-merged-deobf/26.1.2/" +
                "nfrt-net.neoforged.neoforge_26.1.2-minecraft-merged-deobf-26.1.2.jar"
        val remappedMod = "/p/.gradle/loom-cache/remapped_mods/net_fabricmc_yarn/some/mod/mod-1.0.jar"
        assertTrue(isLoomCacheArtifactPath(nfrtMerged, projectPath))
        assertTrue(isLoomCacheArtifactPath(remappedMod, projectPath))
        assertFalse(isGradleToolchainMergedOrBinaryInBuild(nfrtMerged, projectPath))
        assertFalse(isGradleToolchainMergedOrBinaryInBuild(remappedMod, projectPath))
    }

    @Test
    fun mdgArtifactsAreNotLoom() {
        val mdg = "/p/build/moddev/artifacts/vanilla-26.1.2-1-merged.jar"
        assertFalse(isLoomCacheArtifactPath(mdg, projectPath))
        assertTrue(isGradleToolchainMergedOrBinaryInBuild(mdg, projectPath))
    }

    @Test
    fun zipTreeExpandedJarsUnderBuildTmpAreNotMerged() {
        val expanded = "/p/build/tmp/.cache/expanded/zip_abc/META-INF/jarjar/burnt_additions-0.1.5-neoforge-1.21.1.jar"
        assertFalse(isGradleToolchainMergedOrBinaryInBuild(expanded, projectPath))
    }

    @Test
    fun stonecutterVersionBuildAndLoomCachePathsAreClassified() {
        val versionMdg = "/p/versions/1.21.1-neoforge/build/moddev/artifacts/neoforge-21.1.1-merged.jar"
        val versionNeo = "/p/versions/26.3-neoforge/build/neoForge/classes.jar"
        val versionMc = "/p/versions/1.21.11-neoforge/build/minecraft-1.21.11.jar"
        val versionTmp = "/p/versions/1.21.1-neoforge/build/tmp/.cache/expanded/zip_abc/neoforge-helper.jar"
        val versionLoom = "/p/versions/1.21.1-fabric/.gradle/loom-cache/remapped_mods/mod-1.0.jar"

        assertTrue(isGradleToolchainMergedOrBinaryInBuild(versionMdg, projectPath))
        assertTrue(isGradleToolchainMergedOrBinaryInBuild(versionNeo, projectPath))
        assertTrue(isGradleToolchainMergedOrBinaryInBuild(versionMc, projectPath))
        assertFalse(isGradleToolchainMergedOrBinaryInBuild(versionTmp, projectPath))
        assertTrue(isLoomCacheArtifactPath(versionLoom, projectPath))
        assertFalse(isGradleToolchainMergedOrBinaryInBuild(versionLoom, projectPath))
    }

    @Test
    fun audioAndSerializedResourceExtensionsAreBinary() {
        assertTrue(isBinaryEntryName("WintersBreath.mp3"))
        assertTrue(isBinaryEntryName("ambient.flac"))
        assertTrue(isBinaryEntryName("sfd.ser"))
        assertTrue(isBinaryEntryName("CERT.RSA"))
        assertFalse(isBinaryEntryName("LivingEntity.java"))
    }
}
