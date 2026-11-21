package dev.mixinmcp.mappings

import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Properties

object McVersionDetector {
    private val KEYS = listOf(
        "minecraft_version",
        "mc_version",
        "minecraftVersion",
        "mcVersion",
        "minecraft.version",
        "mc.version",
    )

    private val STONECUTTER_FILES = listOf("stonecutter.gradle.kts", "stonecutter.gradle")
    private val STONECUTTER_ACTIVE_REGEX = Regex("""\bstonecutter(?:\s+active\s+|\.active\s*\(\s*)["']([^"']+)["']""")
    private val LOADER_SUFFIX_REGEX = Regex("""(?i)-(?:fabric|neoforge|forge)$""")

    fun detect(project: Project): String? {
        val root = project.basePath?.let { Paths.get(it) } ?: return null
        return detectIn(root)
    }

    internal fun detectIn(root: Path): String? {
        readFrom(root)?.let { return it }
        val fromChild: String? = try {
            Files.list(root).use { stream ->
                stream.filter { Files.isDirectory(it) }
                    .filter { !it.fileName.toString().startsWith(".") }
                    .map(::readFrom)
                    .filter { it != null }
                    .findFirst()
                    .orElse(null)
            }
        } catch (_: Exception) {
            null
        }
        if (fromChild != null) return fromChild
        return readStonecutterActive(root)
    }

    private fun readFrom(dir: Path): String? {
        val file = dir.resolve("gradle.properties")
        if (!Files.isRegularFile(file)) return null
        val props = Properties()
        Files.newInputStream(file).use(props::load)
        for (key in KEYS) {
            val v = props.getProperty(key)?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    private fun readStonecutterActive(root: Path): String? {
        for (name in STONECUTTER_FILES) {
            val file: Path = root.resolve(name)
            if (!Files.isRegularFile(file)) continue
            val content: String = try {
                Files.readString(file)
            } catch (_: Exception) {
                continue
            }
            parseStonecutterActiveMcVersion(content)?.let { return it }
        }
        return null
    }

    internal fun parseStonecutterActiveMcVersion(content: String): String? {
        for (rawLine in content.lineSequence()) {
            val line: String = rawLine.trim()
            if (line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")) continue
            val active: String = STONECUTTER_ACTIVE_REGEX.find(line)?.groupValues?.get(1)?.trim() ?: continue
            val stripped: String = active.replace(LOADER_SUFFIX_REGEX, "").trim()
            if (stripped.isNotEmpty()) return stripped
        }
        return null
    }
}
