package dev.mixinmcp.mappings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McVersionDetectorTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parsesStonecutterActiveKotlinAndGroovyForms() {
        assertEquals("26.3", McVersionDetector.parseStonecutterActiveMcVersion("""stonecutter active "26.3-fabric""""))
        assertEquals("1.21.1", McVersionDetector.parseStonecutterActiveMcVersion("""stonecutter active "1.21.1-neoforge""""))
        assertEquals("1.20.1", McVersionDetector.parseStonecutterActiveMcVersion("""stonecutter active '1.20.1-forge'"""))
        assertEquals("1.21.4", McVersionDetector.parseStonecutterActiveMcVersion("""stonecutter active "1.21.4""""))
        assertEquals("1.21.11", McVersionDetector.parseStonecutterActiveMcVersion("""stonecutter.active("1.21.11-fabric")"""))
    }

    @Test
    fun ignoresCommentedStonecutterActiveLines() {
        val script = """
            // stonecutter active "1.20.1-forge"
            /* stonecutter active "1.20.4-fabric" */
            stonecutter active "26.3-neoforge"
        """.trimIndent()
        assertEquals("26.3", McVersionDetector.parseStonecutterActiveMcVersion(script))
    }

    @Test
    fun returnsNullWhenStonecutterActiveMissing() {
        assertNull(McVersionDetector.parseStonecutterActiveMcVersion("stonecutter parameters {}"))
    }

    @Test
    fun prefersGradlePropertiesOverStonecutterFallback() {
        File(folder.root, "gradle.properties").writeText("minecraft_version=1.21.1\n")
        File(folder.root, "stonecutter.gradle.kts").writeText("""stonecutter active "26.3-fabric"""")
        assertEquals("1.21.1", McVersionDetector.detectIn(folder.root.toPath()))
    }

    @Test
    fun fallsBackToStonecutterKtsWhenGradlePropertiesHasNoMcVersion() {
        File(folder.root, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx4g\n")
        File(folder.root, "stonecutter.gradle.kts").writeText("""stonecutter active "26.3-fabric"""")
        assertEquals("26.3", McVersionDetector.detectIn(folder.root.toPath()))
    }

    @Test
    fun fallsBackToStonecutterGroovyScript() {
        File(folder.root, "stonecutter.gradle").writeText("""stonecutter active '1.21.11-neoforge'""")
        assertEquals("1.21.11", McVersionDetector.detectIn(folder.root.toPath()))
    }

    @Test
    fun returnsNullWhenNoSourceDeclaresVersion() {
        assertNull(McVersionDetector.detectIn(folder.root.toPath()))
    }
}
