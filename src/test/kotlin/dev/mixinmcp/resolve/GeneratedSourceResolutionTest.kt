package dev.mixinmcp.resolve

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratedSourceResolutionTest {

    private data class Candidate(val name: String, val inContent: Boolean, val generated: Boolean)

    @Test
    fun detectsStonecutterGeneratedSourcePaths() {
        assertTrue(
            FqcnResolver.isGeneratedSourcePath(
                "/p/versions/1.21.1-fabric/build/generated/stonecutter/main/java/com/example/Foo.java",
            ),
        )
        assertTrue(
            FqcnResolver.isGeneratedSourcePath(
                """C:\p\versions\26.3-neoforge\build\generated\stonecutter\main\java\com\example\Foo.java""",
            ),
        )
        assertTrue(
            FqcnResolver.isGeneratedSourcePath("build/generated/stonecutter/main/java/com/example/Foo.java"),
        )
        assertFalse(FqcnResolver.isGeneratedSourcePath("/p/src/main/java/com/example/Foo.java"))
        assertFalse(FqcnResolver.isGeneratedSourcePath("/p/versions/1.21.1-fabric/build/classes/java/main/Foo.class"))
    }

    @Test
    fun prefersHandWrittenContentOverGeneratedContentAndLibraries() {
        val lib = Candidate("lib", inContent = false, generated = false)
        val gen = Candidate("gen", inContent = true, generated = true)
        val active = Candidate("active", inContent = true, generated = false)

        assertEquals(
            active,
            FqcnResolver.selectPreferredCandidate(listOf(lib, gen, active), { it.inContent }, { it.generated }),
        )
        assertEquals(
            gen,
            FqcnResolver.selectPreferredCandidate(listOf(lib, gen), { it.inContent }, { it.generated }),
        )
        assertEquals(
            lib,
            FqcnResolver.selectPreferredCandidate(listOf(lib), { it.inContent }, { it.generated }),
        )
        assertNull(
            FqcnResolver.selectPreferredCandidate(emptyList<Candidate>(), { it.inContent }, { it.generated }),
        )
    }

    @Test
    fun analyzedVariantCapCoversMultiVersionStonecutterProjects() {
        assertEquals(16, ClassVariants.MAX_ANALYZED_VARIANTS)
    }
}
