package dev.mixinmcp.cache

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Project-level service that reads per-project decompilation manifests
 * and exposes cached roots. The cache is populated by the Gradle plugin;
 * the IDE is a read-only consumer.
 *
 * In multiloader builds each subproject writes its own manifest at
 * <subprojectDir>/.gradle/mixinmcp/manifest.json. This service merges
 * all discovered manifests into a single set of roots.
 *
 * Falls back to the legacy global manifest at ~/.cache/mixinmcp/decompiled/
 * for backward compatibility with older Gradle plugin versions.
 *
 * See DESIGN.md Section 11 and 11.11.5.
 */
@Service(Service.Level.PROJECT)
class DecompilationCacheService(private val project: Project) {

    private data class RootsMemo(
        val stamp: String,
        val roots: List<CachedLibraryInfo>,
    )

    @Volatile
    private var rootsMemo: RootsMemo? = null

    /**
     * Ensure the VFS knows about the entire cache directory tree. Must be
     * called outside of read lock (e.g. from startup activity) before
     * getAdditionalProjectLibraries is invoked under read lock.
     */
    fun refreshVfs() {
        rootsMemo = null
        val root = globalCacheRoot.toFile()
        if (!root.isDirectory) return

        val rootVf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root)
        if (rootVf != null) {
            rootVf.refresh(false, true)
            LOG.info("MixinMCP: VFS recursive refresh completed for $globalCacheRoot")
        }
    }

    fun getCachedRoots(): List<CachedLibraryInfo> {
        val stamp: String = computeManifestStamp()
        val memo: RootsMemo? = rootsMemo
        // The VFS can keep a deleted directory valid until its next refresh, so check the disk too.
        if (memo != null && memo.stamp == stamp && memo.roots.all { it.root.isValid && Files.isDirectory(Path.of(it.root.path)) }) {
            return memo.roots
        }

        val mergedEntries = loadMergedManifestEntries()
        val result = mutableListOf<CachedLibraryInfo>()
        var missingCache = 0
        var noVirtualFile = 0

        for ((hash, entry) in mergedEntries) {
            val cachePath = Paths.get(entry.cachePath)
            if (!Files.exists(cachePath) || !Files.isDirectory(cachePath)) {
                missingCache++
                continue
            }

            val virtualFile = LocalFileSystem.getInstance().findFileByIoFile(cachePath.toFile())
            if (virtualFile != null) {
                result.add(
                    CachedLibraryInfo(
                        entry.libraryName,
                        hash,
                        entry.classesJarPath,
                        virtualFile,
                        entry.classpathKind,
                        manifestCreatedAt = entry.createdAt,
                    ),
                )
            } else {
                noVirtualFile++
            }
        }

        rootInfoByPath = result.associateBy { it.root.path }
        artifactHashByJarPath = loadArtifactHashMemo()
        lastScanStats = CacheScanStats(
            valid = result.size,
            missingCacheDir = missingCache,
            noVirtualFile = noVirtualFile,
            totalManifestEntries = mergedEntries.size,
        )
        // Only memoize clean snapshots so missing dirs or unrefreshed VFS entries are retried.
        rootsMemo = if (missingCache == 0 && noVirtualFile == 0) RootsMemo(stamp, result) else null

        LOG.info("MixinMCP: getCachedRoots() → ${result.size} valid, " +
            "$missingCache missing cache dir, " +
            "$noVirtualFile no VirtualFile (of ${mergedEntries.size} total)")
        return result
    }

    // Covers the hash memo too: artifactHashByJarPath is only recomputed on a memo miss.
    private fun computeManifestStamp(): String = buildString {
        var found = false
        forEachManifestDir { dir ->
            for (name in MANIFEST_FILE_NAMES + DecompilationManifest.HASH_MEMO_FILE) {
                val p: Path = dir.resolve(name)
                if (Files.isRegularFile(p)) {
                    if (name in MANIFEST_FILE_NAMES) found = true
                    append(p).append('=').append(Files.size(p)).append(':').append(Files.getLastModifiedTime(p).toMillis()).append(';')
                }
            }
        }
        if (!found) {
            val global: Path = globalCacheRoot.resolve("manifest.json")
            if (Files.isRegularFile(global)) {
                append("global=").append(Files.size(global)).append(':').append(Files.getLastModifiedTime(global).toMillis())
            }
        }
    }

    /**
     * Snapshot from the last getCachedRoots pass, same lifecycle as
     * buildscriptRootNamesByPath; lets hint builders distinguish an
     * unpopulated cache from one that is on disk but not yet in the VFS.
     */
    @Volatile
    var lastScanStats: CacheScanStats = CacheScanStats(0, 0, 0, 0)
        private set

    data class CacheScanStats(
        val valid: Int,
        val missingCacheDir: Int,
        val noVirtualFile: Int,
        val totalManifestEntries: Int,
    )

    /**
     * Snapshot from the last getCachedRoots pass. labelFor runs once per root per
     * enumeration and must not re-read every manifest from disk each time.
     */
    @Volatile
    private var rootInfoByPath: Map<String, CachedLibraryInfo> = emptyMap()

    fun cachedRootInfo(root: VirtualFile): CachedLibraryInfo? = rootInfoByPath[root.path]

    /**
     * Snapshot from the last getCachedRoots pass: normalized jar path to content hash, read from
     * the Gradle plugin's hash memo. A manifest entry records only one classes-jar path per hash,
     * so a byte-identical second copy of a jar (or one an older Gradle plugin recorded at a
     * previous location) has to be matched by hash instead.
     */
    @Volatile
    private var artifactHashByJarPath: Map<String, String> = emptyMap()

    /** Content hash of the jar at [jarDiskPath] when the hash memo has it for the jar's current size and mtime. */
    fun artifactHashFor(jarDiskPath: String): String? = artifactHashByJarPath[normalizeJarDiskPath(jarDiskPath)]

    /** True when [jarDiskPath] is the classes jar of [info], by recorded path or by content hash. */
    fun isClassesJarOf(info: CachedLibraryInfo, jarDiskPath: String): Boolean =
        normalizeJarDiskPath(info.classesJarPath) == normalizeJarDiskPath(jarDiskPath) ||
            artifactHashFor(jarDiskPath) == info.artifactHash

    private fun loadArtifactHashMemo(): Map<String, String> {
        val out = HashMap<String, String>()
        forEachManifestDir { dir -> out.putAll(currentArtifactHashes(DecompilationManifest.loadHashMemo(dir))) }
        return out
    }

    fun buildscriptCacheLibraryName(root: VirtualFile): String? =
        cachedRootInfo(root)?.takeIf { it.classpathKind == "buildscript" }?.libraryName

    /**
     * Discover per-project manifests from the root project and immediate subdirectories,
     * then merge all entries. Falls back to the legacy global manifest if no per-project
     * manifests are found.
     */
    private fun loadMergedManifestEntries(): Map<String, CacheEntry> {
        val allEntries = mutableMapOf<String, CacheEntry>()
        var manifestCount = 0
        forEachManifest { manifest ->
            allEntries.putAll(manifest.entries)
            manifestCount++
        }

        if (manifestCount > 0) {
            LOG.info("MixinMCP: loaded $manifestCount per-project manifest(s) " +
                "with ${allEntries.size} unique entries")
            return allEntries
        }

        LOG.info("MixinMCP: no per-project manifests found, falling back to global manifest")
        val globalManifest = DecompilationManifest().load(globalCacheRoot)
        return globalManifest.entries
    }

    /** Every cache directory the project's manifests reference, including ones the VFS hasn't seen yet. */
    fun manifestCacheDirs(): Map<String, Path> =
        loadMergedManifestEntries().mapValues { (_, entry) -> Paths.get(entry.cachePath) }

    /**
     * Newest Gradle-plugin version stamped across the project's manifests; null when no
     * manifest carries one (plugin absent, or every manifest predates version stamping).
     */
    fun installedGradlePluginVersion(): String? {
        var newest: String? = null
        forEachManifest { manifest ->
            val v: String = manifest.pluginVersion ?: return@forEachManifest
            if (newest == null || compareGradlePluginVersions(v, newest!!) > 0) newest = v
        }
        return newest
    }

    private fun forEachManifest(consume: (DecompilationManifest) -> Unit) {
        forEachManifestDir { manifestDir ->
            for (fileName in MANIFEST_FILE_NAMES) {
                if (Files.exists(manifestDir.resolve(fileName))) {
                    consume(DecompilationManifest().load(manifestDir, fileName))
                }
            }
        }
    }

    /** `.gradle/mixinmcp` of the root project and of depth-1 and depth-2 subproject directories (such as Stonecutter `versions/<ver>/`). */
    private fun forEachManifestDir(consume: (Path) -> Unit) {
        val projectDir = project.basePath?.let { Paths.get(it) } ?: return
        for (dir in discoverManifestDirs(projectDir)) consume(dir)
    }

    data class CachedLibraryInfo(
        val libraryName: String,
        val artifactHash: String,
        val classesJarPath: String,
        val root: VirtualFile,
        val classpathKind: String = "compile",
        val manifestCreatedAt: Long = 0L,
    ) {
        val jarFileName: String
            get() = classesJarPath.replace('\\', '/').trimEnd('/').substringAfterLast('/')

        /** Coordinates plus jar file name, e.g. `com.example:foo:1.0 (foo-1.0.jar)`; ad hoc jars are marked. */
        val displayName: String
            get() {
                val base: String = if (libraryName == jarFileName) libraryName else "$libraryName ($jarFileName)"
                return if (classpathKind == "adhoc") "$base [ad hoc jar]" else base
            }
    }

    companion object {
        private val LOG = Logger.getInstance(DecompilationCacheService::class.java)

        /**
         * Oldest Gradle plugin we don't warn about: its manifests cover everything this IDE plugin
         * surfaces, and it has no known sync-breaking bug (before 1.6.0, decompiling in the Gradle
         * daemon could run the sync out of memory). See ManifestSchemaGuardTest.
         */
        const val REQUIRED_GRADLE_PLUGIN_VERSION: String = "1.6.0"

        /** Per-project manifests: the classpath one and the one for jars named via `--jar` / `extraJars`. */
        val MANIFEST_FILE_NAMES: List<String> = listOf("manifest.json", "adhoc-manifest.json")

        val globalCacheRoot: Path
            get() = Paths.get(System.getProperty("user.home"), ".cache", "mixinmcp", "decompiled")

        fun isDecompiledCachePath(path: String): Boolean {
            val norm: String = path.replace('\\', '/').trimEnd('/')
            val root: String = globalCacheRoot.toString().replace('\\', '/').trimEnd('/')
            return norm == root || norm.startsWith("$root/")
        }

        /**
         * Normalized jar path to content hash for the memo entries (`<absolute path>|<size>|<mtime>`)
         * whose jar still has that size and mtime; entries for since-changed or deleted jars are dropped.
         */
        internal fun currentArtifactHashes(memo: Map<String, String>): Map<String, String> {
            val out = HashMap<String, String>()
            for ((key, hash) in memo) {
                val parts: List<String> = key.split('|')
                if (parts.size < 3) continue
                val path: String = parts.dropLast(2).joinToString("|")
                val size: Long = parts[parts.size - 2].toLongOrNull() ?: continue
                val modified: Long = parts.last().toLongOrNull() ?: continue
                val file = java.io.File(path)
                if (file.isFile && file.length() == size && file.lastModified() == modified) out[normalizeJarDiskPath(path)] = hash
            }
            return out
        }

        fun normalizeJarDiskPath(path: String): String {
            var p: String = path.replace('\\', '/')
            val bang: Int = p.indexOf('!')
            if (bang >= 0) p = p.substring(0, bang)
            return p.trimEnd('/').lowercase()
        }

        fun getInstance(project: Project): DecompilationCacheService =
            project.service()

        private val SKIP_SUBPROJECT_DIRS: Set<String> = setOf("build", "src", "out", "node_modules")

        internal fun discoverManifestDirs(projectDir: Path): List<Path> {
            val found = LinkedHashSet<Path>()

            fun tryDir(dir: Path) {
                val manifestDir = dir.resolve(".gradle").resolve("mixinmcp")
                if (Files.isDirectory(manifestDir)) found.add(manifestDir)
            }

            fun scannableChildDirs(parent: Path): List<Path> = try {
                Files.list(parent).use { stream ->
                    stream.filter { Files.isDirectory(it) }
                        .filter {
                            val name = it.fileName.toString()
                            !name.startsWith(".") && name !in SKIP_SUBPROJECT_DIRS
                        }
                        .toList()
                }
            } catch (_: Exception) {
                emptyList()
            }

            tryDir(projectDir)
            for (child in scannableChildDirs(projectDir)) {
                tryDir(child)
                for (grandchild in scannableChildDirs(child)) {
                    tryDir(grandchild)
                }
            }
            return found.toList()
        }
    }
}

/** Numeric per dot segment, non-digit suffixes ignored; missing segments count as zero. */
internal fun compareGradlePluginVersions(a: String, b: String): Int {
    fun segments(v: String): List<Int> = v.split('.').map { seg ->
        seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
    }
    val sa: List<Int> = segments(a)
    val sb: List<Int> = segments(b)
    for (i in 0 until maxOf(sa.size, sb.size)) {
        val cmp: Int = (sa.getOrElse(i) { 0 }).compareTo(sb.getOrElse(i) { 0 })
        if (cmp != 0) return cmp
    }
    return 0
}

internal fun isGradlePluginVersionAtLeast(installed: String?, required: String): Boolean =
    installed != null && compareGradlePluginVersions(installed, required) >= 0
