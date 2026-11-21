package dev.mixinmcp.tools.source

import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.AdditionalLibraryRootsProvider
import com.intellij.openapi.roots.DependencyScope
import com.intellij.openapi.roots.JdkOrderEntry
import com.intellij.openapi.roots.LibraryOrderEntry
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.OrderEntry
import com.intellij.openapi.roots.OrderEnumerator
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassOwner
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.concurrency.annotations.RequiresReadLock
import dev.mixinmcp.cache.DecompilationCacheService
import dev.mixinmcp.cache.compareGradlePluginVersions
import dev.mixinmcp.cache.isGradlePluginVersionAtLeast
import dev.mixinmcp.resolve.FqcnResolver
import dev.mixinmcp.startup.declaredGradlePluginVersion
import dev.mixinmcp.startup.hasGradlePlugin
import dev.mixinmcp.tools.resolveAgainstBase
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

/**
 * Known `.java` paths (relative to a Library SOURCES jar root) used to detect whether
 * vanilla / Forge / NeoForge game API sources are attached — avoids false negatives from
 * sampling files in alphabetical tree order (e.g. `com/mojang/...` before `net/minecraft/...`).
 */
internal val VANILLA_LIBRARY_SOURCE_SENTINELS: List<String> = listOf(
    // Mojang-mapped names
    "net/minecraft/world/level/Level.java",
    "net/minecraft/world/item/Item.java",
    "net/minecraft/core/Registry.java",
    // Yarn names (Fabric Loom with yarn, neo-loom with Modern Yarn)
    "net/minecraft/world/World.java",
    "net/minecraft/item/Item.java",
    "net/minecraft/entity/Entity.java",
)

internal val FORGE_EVENT_LIBRARY_SOURCE_SENTINELS: List<String> = listOf(
    "net/minecraftforge/event/entity/EntityLeaveLevelEvent.java",
    "net/minecraftforge/event/entity/EntityEvent.java",
)

internal val NEOFORGE_NEOFORGE_EVENT_SOURCE_SENTINELS: List<String> = listOf(
    "net/neoforged/neoforge/event/entity/EntityEvent.java",
    "net/neoforged/neoforge/event/Event.java",
    "net/neoforged/neoforge/common/NeoForge.java",
)

internal data class SourceRootInfo(val root: VirtualFile, val typeLabel: String)

internal const val DECOMPILED_CACHE_LABEL: String = "Decompiled cache (MixinMCP)"
internal const val LIBRARY_SOURCES_LABEL_PREFIX: String = "Library SOURCES"
internal const val JDK_LABEL_SUFFIX: String = "(JDK)"

internal fun isDecompiledCacheLabel(label: String): Boolean =
    label == DECOMPILED_CACHE_LABEL || label.startsWith("$DECOMPILED_CACHE_LABEL: ")

internal fun isLibrarySourcesLabel(label: String): Boolean = label.startsWith(LIBRARY_SOURCES_LABEL_PREFIX)

internal fun isJdkLabel(label: String): Boolean = isLibrarySourcesLabel(label) && label.endsWith(JDK_LABEL_SUFFIX)

internal fun decompiledCacheLabel(project: Project, root: VirtualFile): String {
    val info: DecompilationCacheService.CachedLibraryInfo =
        DecompilationCacheService.getInstance(project).cachedRootInfo(root) ?: return DECOMPILED_CACHE_LABEL
    return "$DECOMPILED_CACHE_LABEL: ${info.displayName}"
}

internal data class DepSearchHit(
    val url: String,
    val filePath: String,
    val rootLabel: String,
    val lineNum: Int,
    val highlighted: String,
)

/**
 * Collects all source roots: SOURCES from library and JDK order entries plus
 * source roots from every AdditionalLibraryRootsProvider (decompiled cache,
 * Kotlin script dependencies, other plugins' synthetic libraries).
 */
@RequiresReadLock
internal fun collectAllSourceRoots(project: Project, module: Module? = null): List<VirtualFile> {
    return collectSourceRootsWithMetadata(project, module).map { it.root }
}

/**
 * Collects source roots with type metadata for diagnostic output.
 * Returns (root, typeLabel) pairs. When [module] is non-null, restricts roots to that module's
 * transitive order entries (library sources, JDK sources, and decompiled-cache roots matching
 * its classes jars).
 */
@RequiresReadLock
internal fun collectSourceRootsWithMetadata(project: Project, module: Module? = null): List<SourceRootInfo> {
    val seen = mutableSetOf<VirtualFile>()
    val result = mutableListOf<SourceRootInfo>()
    val moduleClassesJars: MutableSet<String>? = if (module != null) HashSet() else null

    fun visitEntry(entry: OrderEntry) {
        if (entry is LibraryOrderEntry) {
            val lib = entry.library ?: return
            val libName: String = lib.name ?: "(unnamed)"
            if (moduleClassesJars != null) {
                for (clsRoot in lib.getFiles(OrderRootType.CLASSES)) {
                    moduleClassesJars.add(DecompilationCacheService.normalizeJarDiskPath(clsRoot.path))
                }
            }
            lib.getFiles(OrderRootType.SOURCES)?.forEach { root ->
                if (seen.add(root)) {
                    // Cache dirs attached by SourceAutoAttacher keep their decompiled label so the
                    // library/decompiled roots contract of mixin_search_in_deps holds.
                    val label: String = if (DecompilationCacheService.isDecompiledCachePath(root.path)) {
                        DECOMPILED_CACHE_LABEL
                    } else {
                        "$LIBRARY_SOURCES_LABEL_PREFIX: $libName"
                    }
                    result.add(SourceRootInfo(root, label))
                }
            }
        } else if (entry is JdkOrderEntry) {
            val jdk = entry.jdk ?: return
            for (root in jdk.rootProvider.getFiles(OrderRootType.SOURCES)) {
                if (seen.add(root)) {
                    result.add(SourceRootInfo(root, "$LIBRARY_SOURCES_LABEL_PREFIX: ${jdk.name} $JDK_LABEL_SUFFIX"))
                }
            }
        }
    }

    if (module != null) {
        OrderEnumerator.orderEntries(module).recursively().forEach { entry ->
            visitEntry(entry)
            true
        }
        val cacheService: DecompilationCacheService = DecompilationCacheService.getInstance(project)
        val classesJars: Set<String> = moduleClassesJars!!
        for (info in cacheService.getCachedRoots()) {
            if (info.classpathKind == "buildscript") continue
            if (classesJars.any { jarPath -> cacheService.isClassesJarOf(info, jarPath) } && seen.add(info.root)) {
                result.add(SourceRootInfo(info.root, "$DECOMPILED_CACHE_LABEL: ${info.displayName}"))
            }
        }
    } else {
        for (m in ModuleManager.getInstance(project).modules) {
            for (entry in ModuleRootManager.getInstance(m).orderEntries) {
                visitEntry(entry)
            }
        }

        for (provider in AdditionalLibraryRootsProvider.EP_NAME.extensionList) {
            val labeled: LabeledSyntheticRootsProvider? = provider as? LabeledSyntheticRootsProvider
            for (synthLib in provider.getAdditionalProjectLibraries(project)) {
                for (root in synthLib.sourceRoots) {
                    if (!seen.add(root)) continue
                    val label: String = labeled?.labelFor(project, root)
                        ?: "$LIBRARY_SOURCES_LABEL_PREFIX (foreign: ${provider.javaClass.simpleName}): ${sourceRootDisplayName(root)}"
                    result.add(SourceRootInfo(root, label))
                }
            }
            labeled?.textSearchOnlyRoots(project)?.forEach { root ->
                if (seen.add(root)) {
                    result.add(SourceRootInfo(root, labeled.labelFor(project, root)))
                }
            }
        }
    }

    // Cache dirs attached as library SOURCES were labeled before the cache service had
    // enumerated its roots (the provider loop above does that), so name them last.
    return result.map { info ->
        if (info.typeLabel == DECOMPILED_CACHE_LABEL) info.copy(typeLabel = decompiledCacheLabel(project, info.root)) else info
    }
}

internal val SEARCH_ROOTS_MODES: Set<String> = setOf("all", "library", "decompiled", "buildscript", "jdk", "game")

/**
 * Source roots split into the tiers the text-search tools scan in order: game roots first,
 * then other library sources, then the decompiled cache, then JDK sources, then the
 * buildscript classpath. JDK roots sit at the front of every module's order entries, so
 * without this the JDK would fill every result set before a game or mod root was reached.
 */
internal class SearchTiers(
    val game: List<SourceRootInfo>,
    val library: List<SourceRootInfo>,
    val cache: List<SourceRootInfo>,
    val jdk: List<SourceRootInfo>,
    val buildscript: List<SourceRootInfo>,
) {
    /** Scan order for the given `roots` mode; each list is scanned in sequence with cross-tier dedupe. */
    fun tiersFor(mode: String): List<List<SourceRootInfo>> = when (mode) {
        "library" -> listOf(game, library, jdk)
        "decompiled" -> listOf(cache)
        "buildscript" -> listOf(buildscript)
        "jdk" -> listOf(jdk)
        "game" -> listOf(game)
        else -> listOf(game, library, cache, jdk, buildscript)
    }

    val total: Int get() = game.size + library.size + cache.size + jdk.size + buildscript.size
}

@RequiresReadLock
internal fun searchTiers(project: Project, roots: List<SourceRootInfo>): SearchTiers {
    val cache: List<SourceRootInfo> = roots.filter { isDecompiledCacheLabel(it.typeLabel) }
    val jdk: List<SourceRootInfo> = roots.filter { isJdkLabel(it.typeLabel) }
    val buildscript: List<SourceRootInfo> = roots.filter { it.typeLabel.startsWith(BUILDSCRIPT_LABEL_PREFIX) }
    val placed: Set<VirtualFile> = (cache + jdk + buildscript).map { it.root }.toSet()
    val (game, library) = roots.filter { it.root !in placed }.partition { isGameSourceRoot(project, it.root) }
    return SearchTiers(game, library, cache, jdk, buildscript)
}

/**
 * True when [vf] lives on the buildscript classpath (classes or sources side).
 * Delegates through [LabeledSyntheticRootsProvider] so always-loaded callers
 * (ClassVariants) never reference the optional Gradle module.
 */
@RequiresReadLock
fun isBuildscriptClasspathFile(project: Project, vf: VirtualFile): Boolean {
    return AdditionalLibraryRootsProvider.EP_NAME.extensionList.any { provider ->
        (provider as? LabeledSyntheticRootsProvider)?.isBuildscriptClasspathFile(project, vf) == true
    }
}

const val BUILDSCRIPT_LABEL_PREFIX: String = "Buildscript classpath"

/**
 * Determines which source root type a VirtualFile belongs to.
 */
@RequiresReadLock
internal fun classifySourceFile(project: Project, vf: VirtualFile): String {
    val vfUrl = vf.url
    for (info in collectSourceRootsWithMetadata(project)) {
        val rootUrl = info.root.url.trimEnd('/')
        if (vfUrl.startsWith(rootUrl)) {
            return info.typeLabel
        }
    }
    val normPath: String = vf.path.replace('\\', '/')
    val projectPath = project.basePath?.replace('\\', '/')
    val inJar: Boolean = vf.url.startsWith("jar://")
    val isClass: Boolean = vf.extension.equals("class", ignoreCase = true)
    if (inJar && !isClass) return "Jar entry (not a source root): ${normPath.substringBefore("!/").substringAfterLast('/')}"
    if (projectPath != null && normPath.startsWith(projectPath)) {
        if (isLoomCacheArtifactPath(normPath, projectPath)) {
            return "Loom toolchain artifact (binary under .gradle/loom-cache; genSources provides real sources)"
        }
        if (isGradleToolchainMergedOrBinaryInBuild(normPath, projectPath)) {
            return "MDG merged artifact (binary .class under build/)"
        }
        if (!inJar) return "Project source"
    }
    return if (isClass) "Classes JAR (binary)" else "Jar entry (not a source root)"
}

/**
 * Loom-family toolchains (Fabric Loom, Architectury Loom, neo-loom) keep processed game and
 * remapped mod jars under the project-local `.gradle/loom-cache/`; without this check they
 * classify as "Project source". Deliberately NOT part of [isGradleToolchainMergedOrBinaryInBuild]:
 * these are proper GAV libraries whose sources come from genSources, so the MDG merged-artifact
 * sections and hints must not claim them.
 */
internal fun isLoomCacheArtifactPath(filePath: String, projectPath: String): Boolean {
    val rel: String = filePath.replace('\\', '/').removePrefix(projectPath.replace('\\', '/')).trimStart('/').lowercase()
    return rel.startsWith(".gradle/loom-cache/") || "/.gradle/loom-cache/" in rel
}

private val SUBPROJECT_BUILD_PREFIX = Regex("""^(?:versions/[^/]+/|[^/]+/)?(build/.*)$""")

/**
 * True for MDG (ModDevGradle) / NeoGradle merged jars and similar under the project's build directory
 * (including subprojects such as `neoforge/build/` or Stonecutter `versions/<ver>/build/`).
 * These are not hand-written project sources; [classifySourceFile] used to label them "Project source".
 *
 * Only applies to paths already known to be under the project directory.
 * ForgeGradle (older toolchain) puts its artifacts in `~/.gradle/caches/forge_gradle/` instead,
 * which are NOT under the project path; those are correctly handled as normal Gradle library
 * entries and have proper Library SOURCES roots (making vanilla MC searchable).
 */
internal fun isGradleToolchainMergedOrBinaryInBuild(filePath: String, projectPath: String): Boolean {
    val rel: String = filePath.replace('\\', '/').removePrefix(projectPath.replace('\\', '/')).trimStart('/').lowercase()
    val buildRel: String? = SUBPROJECT_BUILD_PREFIX.matchEntire(rel)?.groupValues?.get(1)
    if (buildRel != null && buildRel.startsWith("build/tmp/")) return false
    return (buildRel != null && buildRel.startsWith("build/moddev/")) ||
        rel.contains("-merged.jar") ||
        (buildRel != null && buildRel.contains("neoforge")) ||
        (buildRel != null && buildRel.contains("minecraft") && buildRel.endsWith(".jar"))
}

/**
 * Detects MDG merged JARs (vanilla, Forge, or NeoForge) and similar Minecraft artifacts in the project build directory.
 * They contain vanilla + loader game classes; MixinMCP also registers them as Library SOURCES when possible
 * so dependency grep can see `.java` entries (or Gradle universal *-sources.jar fallback).
 */
internal fun detectMergedJars(project: Project, module: Module? = null): List<String> {
    val projectPath = project.basePath?.replace('\\', '/') ?: return emptyList()
    val results = mutableListOf<String>()
    fun visitEntry(entry: OrderEntry) {
        if (entry is LibraryOrderEntry) {
            val lib = entry.library ?: return
            lib.getFiles(OrderRootType.CLASSES)?.forEach { root ->
                val path = root.path.replace('\\', '/')
                if (path.startsWith(projectPath) && isGradleToolchainMergedOrBinaryInBuild(path, projectPath)) {
                    results.add(path)
                }
            }
        }
    }
    if (module != null) {
        OrderEnumerator.orderEntries(module).recursively().forEach { entry ->
            visitEntry(entry)
            true
        }
    } else {
        for (m in ModuleManager.getInstance(project).modules) {
            for (entry in ModuleRootManager.getInstance(m).orderEntries) {
                visitEntry(entry)
            }
        }
    }
    return results.distinct()
}

/**
 * True if a Library SOURCES root contains at least one of the given paths (slash-separated, relative to jar root).
 */
internal fun libraryRootContainsAnySentinelJava(root: VirtualFile, relativeJavaPaths: List<String>): Boolean {
    for (rel: String in relativeJavaPaths) {
        ProgressManager.checkCanceled()
        if (root.findFileByRelativePath(rel) != null) return true
    }
    return false
}

/**
 * True if Library SOURCES roots contain Forge **game** events (`net.minecraftforge.event.*`),
 * distinct from `net.minecraftforge.eventbus` and `net.minecraftforge.fml`.
 */
internal fun hasForgeGameEventApiInLibrarySources(libRoots: List<SourceRootInfo>): Boolean {
    return libRoots.any { info: SourceRootInfo ->
        libraryRootContainsAnySentinelJava(info.root, FORGE_EVENT_LIBRARY_SOURCE_SENTINELS)
    }
}

/**
 * True if Library SOURCES roots contain NeoForge **game** API (`net.neoforged.neoforge.event.*`),
 * distinct from `net.neoforged.bus` and other loader artifacts.
 */
internal fun hasNeoForgeNeoforgeEventApiInLibrarySources(libRoots: List<SourceRootInfo>): Boolean {
    return libRoots.any { info: SourceRootInfo ->
        libraryRootContainsAnySentinelJava(info.root, NEOFORGE_NEOFORGE_EVENT_SOURCE_SENTINELS)
    }
}

private class SentinelCheck(val vfsStructureStamp: Long, val isGame: Boolean)

// Keyed on the VFS structure stamp: a directory root checked before its files reached the VFS
// would otherwise stay out of the game tier for the whole session.
private val gameRootSentinelCache: MutableMap<VirtualFile, SentinelCheck> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())

/**
 * True for Library SOURCES roots holding game code: loom-cache or MDG merged
 * artifacts under the project, or any root containing a vanilla / Forge /
 * NeoForge sentinel. These keep full detail in condensed mixin_list_source_roots output.
 */
@RequiresReadLock
internal fun isGameSourceRoot(project: Project, root: VirtualFile): Boolean {
    val path: String = root.path.replace('\\', '/')
    val projectPath: String? = project.basePath?.replace('\\', '/')
    if (projectPath != null && path.startsWith(projectPath) &&
        (isLoomCacheArtifactPath(path, projectPath) || isGradleToolchainMergedOrBinaryInBuild(path, projectPath))
    ) {
        return true
    }
    val vfsStamp: Long = VirtualFileManager.getInstance().structureModificationCount
    gameRootSentinelCache[root]?.takeIf { it.vfsStructureStamp == vfsStamp }?.let { return it.isGame }
    val hasSentinel: Boolean =
        libraryRootContainsAnySentinelJava(root, VANILLA_LIBRARY_SOURCE_SENTINELS) ||
            libraryRootContainsAnySentinelJava(root, FORGE_EVENT_LIBRARY_SOURCE_SENTINELS) ||
            libraryRootContainsAnySentinelJava(root, NEOFORGE_NEOFORGE_EVENT_SOURCE_SENTINELS)
    gameRootSentinelCache[root] = SentinelCheck(vfsStamp, hasSentinel)
    return hasSentinel
}

/**
 * Jar file name for a jar root, last path segment for a directory root.
 */
internal fun sourceRootDisplayName(root: VirtualFile): String {
    return root.url.substringBefore("!/").trimEnd('/').substringAfterLast('/')
}

private fun hasLocalForgeLikeMergedArtifacts(project: Project, module: Module? = null): Boolean {
    return detectMergedJars(project, module).any { path: String ->
        val low: String = path.lowercase()
        low.contains("forge") && !low.contains("neoforge") &&
            (low.contains("merged") || low.contains("moddev"))
    }
}

private fun hasLocalNeoForgeLikeMergedArtifacts(project: Project, module: Module? = null): Boolean {
    return detectMergedJars(project, module).any { path: String ->
        val low: String = path.lowercase()
        low.contains("neoforge") && (low.contains("merged") || low.contains("moddev"))
    }
}

internal fun describeEmptyScan(
    scannedFiles: Int,
    fileMask: String?,
    pathPrefix: String?,
    usedIndex: Boolean = false,
    indexCandidatesFilteredOut: Int = 0,
): String {
    val mask: String? = fileMask?.trim()?.takeUnless { it.isBlank() || it == "*" }
    val filterDesc: String? = when {
        mask != null && pathPrefix != null -> "fileMask \"$mask\" under pathPrefix \"$pathPrefix\""
        mask != null -> "fileMask \"$mask\""
        pathPrefix != null -> "pathPrefix \"$pathPrefix\""
        else -> null
    }
    val maskHint = " Without wildcards, fileMask matches as a case-insensitive path substring; with wildcards, as a glob."
    val files: String = if (scannedFiles == 1) "file" else "files"
    return when {
        scannedFiles == 0 && filterDesc != null && indexCandidatesFilteredOut > 0 -> buildString {
            val n: Int = indexCandidatesFilteredOut
            append("$n ${if (n == 1) "file contains" else "files contain"} the pattern's literals, but none match ")
            append("$filterDesc, so the regex was never tested. Check the filter.")
            if (mask != null) append(maskHint)
        }
        scannedFiles == 0 && usedIndex && filterDesc != null ->
            "No file matching $filterDesc contains the pattern's literals (the trigram index found no candidates)."
        scannedFiles == 0 && usedIndex ->
            "No file in the searched roots contains the pattern's literals (the trigram index found no candidates)."
        scannedFiles == 0 && filterDesc != null -> buildString {
            append("$filterDesc matched no files in the searched roots; the regex was never tested.")
            if (mask != null) append(maskHint)
        }
        scannedFiles == 0 -> "The searched roots contain no source files."
        filterDesc != null ->
            "$filterDesc matched $scannedFiles $files; the regex matched no lines in ${if (scannedFiles == 1) "it" else "them"}."
        else -> "The regex matched no lines in the $scannedFiles $files scanned."
    }
}

private const val MAX_UNFINISHED_ROOTS_LISTED: Int = 5

// Roots in a tier are scanned in parallel, so unfinished roots need not be the last ones.
internal fun describeUnfinishedRoots(rootsScanned: Int, rootsTotal: Int, unfinished: List<String>): String? {
    if (unfinished.isEmpty()) return null
    val listed: String = unfinished.take(MAX_UNFINISHED_ROOTS_LISTED).joinToString(", ")
    val more: String = if (unfinished.size > MAX_UNFINISHED_ROOTS_LISTED) " and ${unfinished.size - MAX_UNFINISHED_ROOTS_LISTED} more" else ""
    return "$rootsScanned of $rootsTotal roots were fully searched; not fully searched: $listed$more."
}

internal fun describeTimeoutDiagnostics(usesRe2j: Boolean, patternHasTrigrams: Boolean, indexBuildsPending: Int): String? =
    buildList {
        if (!usesRe2j) {
            add(
                "Note: pattern uses Java-only regex syntax (such as lookaround or backreferences), so it fell back " +
                    "from linear-time RE2J to java.util.regex; simplifying the pattern may avoid backtracking.",
            )
        }
        if (!patternHasTrigrams) {
            add(
                "Note: pattern had no 3+ character identifier literals for the trigram index, so a full scan was required.",
            )
        } else if (indexBuildsPending > 0) {
            val roots: String = if (indexBuildsPending == 1) "1 root" else "$indexBuildsPending roots"
            add(
                "Note: the trigram index for $roots is still being built in the background, so they were scanned in " +
                    "full. Retry once mixin_ide_status no longer lists index builds.",
            )
        }
    }.takeIf { it.isNotEmpty() }?.joinToString("\n")

internal fun describeUnreadableFiles(unreadableByRoot: Map<String, Int>): String? {
    if (unreadableByRoot.isEmpty()) return null
    val total: Int = unreadableByRoot.values.sum()
    val worst: String = unreadableByRoot.entries
        .sortedByDescending { it.value }
        .take(5)
        .joinToString("; ") { (label, n) -> "$n under $label" }
    val files: String = if (total == 1) "file" else "files"
    return "$total $files could not be read ($worst); the jar may have changed on disk since the IDE opened it. " +
        "Run mixin_refresh_vfs or mixin_sync_project and retry."
}

internal fun buildNoMatchHintsForDepSearch(
    project: Project,
    normalizedPathPrefix: String?,
    rootsMode: String,
    module: Module? = null,
): List<String> {
    val allRoots: List<SourceRootInfo> = collectSourceRootsWithMetadata(project, module)
    val libRoots: List<SourceRootInfo> =
        allRoots.filter { isLibrarySourcesLabel(it.typeLabel) }
    val hasCacheRoots: Boolean = allRoots.any {
        isDecompiledCacheLabel(it.typeLabel) ||
            it.typeLabel.startsWith("$BUILDSCRIPT_LABEL_PREFIX (decompiled cache)")
    }
    val hasForgeGameEvents: Boolean = hasForgeGameEventApiInLibrarySources(libRoots)
    val hasNeoForgeGameEvents: Boolean = hasNeoForgeNeoforgeEventApiInLibrarySources(libRoots)
    val hasVanilla: Boolean = libRoots.any { info: SourceRootInfo ->
        libraryRootContainsAnySentinelJava(info.root, VANILLA_LIBRARY_SOURCE_SENTINELS)
    }
    val merged: List<String> = detectMergedJars(project, module)
    val hasForgeMerged: Boolean = hasLocalForgeLikeMergedArtifacts(project, module)
    val hasNeoForgeMerged: Boolean = hasLocalNeoForgeLikeMergedArtifacts(project, module)

    val prefix: String = normalizedPathPrefix?.lowercase() ?: ""
    val targetsForgeGameEvents: Boolean =
        prefix.startsWith("net/minecraftforge/event/") || prefix == "net/minecraftforge/event"
    val targetsNeoForgeGameEvents: Boolean =
        prefix.startsWith("net/neoforged/neoforge/event/") || prefix == "net/neoforged/neoforge/event"
    val targetsVanillaPrefix: Boolean = prefix.startsWith("net/minecraft/")
    val targetsForgeTree: Boolean = prefix.startsWith("net/minecraftforge/")
    val targetsNeoForgeTree: Boolean = prefix.startsWith("net/neoforged/")

    val hints: MutableList<String> = mutableListOf()
    val loomStyleHint: String =
        "No MDG merged artifacts detected; on a Loom-style toolchain (Fabric Loom, Architectury Loom, neo-loom) " +
            "run ./gradlew genSources then mixin_sync_project. Until then, ./gradlew genDependencySources makes " +
            "the game jars searchable via the decompiled cache."
    val genDepSourcesMemoryNote: String =
        "Fallback ./gradlew genDependencySources needs org.gradle.jvmargs=-Xmx4g in gradle.properties " +
            "to decompile the game jars."

    if (targetsForgeGameEvents && !hasForgeGameEvents) {
        if (merged.isNotEmpty()) {
            hints.add(
                "Forge game API (net.minecraftforge.event.*) should be in Library SOURCES after MixinMCP auto-attaches the MDG merged jar " +
                    "(or a Gradle *-sources.jar fallback when the merged jar has no .java entries).",
            )
            hints.add(
                "If search is still empty: run mixin_list_source_roots (MDG auto-attach section), then try mixin_find_class(includeSource=true), mixin_search_symbols, or drop pathPrefix.",
            )
            hints.add(
                "This project uses MDG merged artifacts — if mixin_list_source_roots shows auto-attach warnings, attachment failed and universal API sources may be missing.",
            )
            hints.add(genDepSourcesMemoryNote)
        } else {
            hints.add("Forge game API (net.minecraftforge.event.*) is not in any Library SOURCES root. $loomStyleHint")
        }
    }
    if (targetsNeoForgeGameEvents && !hasNeoForgeGameEvents) {
        if (merged.isNotEmpty()) {
            hints.add(
                "NeoForge game API (net.neoforged.neoforge.event.*) should be in Library SOURCES after MixinMCP auto-attaches the MDG merged jar " +
                    "(or a Gradle *-sources.jar fallback when the merged jar has no .java entries).",
            )
            hints.add(
                "If search is still empty: run mixin_list_source_roots (MDG auto-attach section), then try mixin_find_class(includeSource=true), mixin_search_symbols, or drop pathPrefix.",
            )
            hints.add(
                "This project uses MDG merged artifacts — if mixin_list_source_roots shows auto-attach warnings, attachment failed and universal API sources may be missing.",
            )
            hints.add(genDepSourcesMemoryNote)
        } else {
            hints.add("NeoForge game API (net.neoforged.neoforge.event.*) is not in any Library SOURCES root. $loomStyleHint")
        }
    }
    if (!targetsForgeGameEvents &&
        targetsForgeTree &&
        !hasForgeGameEvents &&
        hasForgeMerged
    ) {
        hints.add(
            "Under net/minecraftforge/, mixin_search_in_deps only sees packages present in Library SOURCES. " +
                "Confirm mixin_list_source_roots reports a successful MDG auto-attach for the merged jar.",
        )
    }
    if (!targetsNeoForgeGameEvents &&
        targetsNeoForgeTree &&
        !hasNeoForgeGameEvents &&
        hasNeoForgeMerged
    ) {
        hints.add(
            "Under net/neoforged/, mixin_search_in_deps only sees packages present in Library SOURCES. " +
                "Confirm mixin_list_source_roots reports a successful MDG auto-attach for the merged jar.",
        )
    }
    if (targetsVanillaPrefix && !hasVanilla) {
        if (merged.isNotEmpty()) {
            hints.add(
                "Vanilla (net/minecraft/*) should appear in Library SOURCES when the MDG merged jar is auto-attached. " +
                    "Check mixin_list_source_roots (MDG auto-attach warnings), then try mixin_find_class(includeSource=true).",
            )
            hints.add(genDepSourcesMemoryNote)
        } else {
            hints.add("Vanilla (net/minecraft/*) is not in any Library SOURCES root. $loomStyleHint")
        }
    }

    when (rootsMode) {
        "library" -> {
            hints.add(
                "roots=library searched only published -sources.jar roots (JDK last); the decompiled cache and " +
                    "buildscript tiers were not searched. Retry with roots=all to include them.",
            )
            return hints
        }
        "game" -> {
            hints.add(
                "roots=game searched only Minecraft / loader game source roots; retry with roots=all for mods, " +
                    "libraries, the decompiled cache, and the JDK.",
            )
            return hints
        }
        "jdk" -> {
            hints.add("roots=jdk searched only the project SDK's src.zip; retry with roots=all for everything else.")
            return hints
        }
    }

    val projectRoot: java.nio.file.Path? = project.basePath?.let { java.nio.file.Path.of(it) }
    if (projectRoot != null) {
        val pluginPresent: Boolean = hasGradlePlugin(projectRoot)
        if (!hasCacheRoots) {
            val cacheStats = DecompilationCacheService.getInstance(project).lastScanStats
            if (cacheStats.noVirtualFile > 0) {
                hints.add(
                    "${cacheStats.noVirtualFile} decompiled cache entries exist on disk but are not yet visible " +
                        "to the IDE; run mixin_sync_project. No re-decompile is needed.",
                )
            } else if (pluginPresent) {
                hints.add(
                    "The MixinMCP decompiled cache is empty; dependencies without a published -sources.jar are " +
                        "not searchable yet. Run ./gradlew genDependencySources, then mixin_sync_project.",
                )
            } else {
                hints.add(
                    "The MixinMCP decompiled cache is empty and the dev.mixinmcp.decompile Gradle plugin is not " +
                        "detected. Dependencies without a published -sources.jar stay invisible to this search " +
                        "until the plugin is applied and ./gradlew genDependencySources runs.",
                )
            }
            if (cacheStats.missingCacheDir > 0) {
                hints.add(
                    "The cache manifest lists ${cacheStats.missingCacheDir} entries whose cache directories " +
                        "are gone; rerun ./gradlew genDependencySources to restore them.",
                )
            }
        }
        if (pluginPresent) {
            val required: String = DecompilationCacheService.REQUIRED_GRADLE_PLUGIN_VERSION
            val installed: String? = listOfNotNull(
                DecompilationCacheService.getInstance(project).installedGradlePluginVersion(),
                declaredGradlePluginVersion(projectRoot),
            ).maxWithOrNull(::compareGradlePluginVersions)
            if (!isGradlePluginVersionAtLeast(installed, required)) {
                hints.add(
                    "The applied MixinMCP Gradle plugin (${installed ?: "pre-$required"}) is older than this " +
                        "MixinMCP release expects, so some cache entries may be missing. This affects only " +
                        "dependencies without a published -sources.jar; results from -sources.jar roots are " +
                        "complete. Update dev.mixinmcp.decompile to $required or newer and rerun " +
                        "./gradlew genDependencySources.",
                )
            }
        }
    }
    return hints
}

/**
 * Collects up to maxSamples .java file paths from a root (for diagnostic output).
 */
@RequiresReadLock
internal fun collectSamplePaths(root: VirtualFile, maxSamples: Int): List<String> {
    val samples = mutableListOf<String>()
    collectSamplePathsRecursive(root, root, samples, maxSamples)
    return samples
}

private fun collectSamplePathsRecursive(
    vf: VirtualFile,
    root: VirtualFile,
    samples: MutableList<String>,
    maxSamples: Int,
) {
    ProgressManager.checkCanceled()
    if (samples.size >= maxSamples) return
    if (vf.isDirectory) {
        for (child in vf.children) {
            collectSamplePathsRecursive(child, root, samples, maxSamples)
        }
    } else if (vf.name.endsWith(".java") || vf.name.endsWith(".kt")) {
        samples.add(getPathForMask(root, vf))
    }
}

/**
 * Every copy of a classpath-relative [path] (e.g. io/redspace/.../Utils.java or
 * data/minecraft/enchantment/sharpness.json): exact matches in source roots, then in library
 * classes jars, where vanilla data and assets live, then the first suffix match walking source
 * roots. Several jars can ship one resource path (a datapack overriding a vanilla file), so
 * callers read the first and name the rest. A non-null [scope] limits the search (module pinning).
 */
@RequiresReadLock
internal fun locateDepFilesByPath(
    project: Project,
    path: String,
    scope: GlobalSearchScope? = null,
): List<VirtualFile> {
    val normalizedPath: String = path.replace('\\', '/').removePrefix("/")
    val sourceRoots: List<VirtualFile> = collectAllSourceRoots(project).filter { scope == null || scope.contains(it) }
    val exact = LinkedHashSet<VirtualFile>()
    for (root in sourceRoots + libraryClassesRoots(project, scope)) {
        root.findFileByRelativePath(normalizedPath)?.takeUnless { it.isDirectory }?.let(exact::add)
    }
    if (exact.isNotEmpty()) return exact.toList()
    for (root in sourceRoots) {
        findFileByPathInTree(root, normalizedPath)?.let { return listOf(it) }
    }
    return emptyList()
}

@RequiresReadLock
private fun libraryClassesRoots(project: Project, scope: GlobalSearchScope?): List<VirtualFile> {
    val roots = LinkedHashSet<VirtualFile>()
    for (module in ModuleManager.getInstance(project).modules) {
        for (entry in ModuleRootManager.getInstance(module).orderEntries) {
            val lib = (entry as? LibraryOrderEntry)?.library ?: continue
            lib.getFiles(OrderRootType.CLASSES).filterTo(roots) { scope == null || scope.contains(it) }
        }
    }
    return roots.toList()
}

/**
 * Classpath jars that no text-search root covers (no attached sources, no decompiled-cache copy),
 * split by cause. genDependencySources decompiles only the compile classpath, so runtime- and
 * test-only jars are skipped by design; a compile-classpath jar here just hasn't been decompiled yet.
 */
internal data class UnsearchedJars(val outsideCompileClasspath: List<String>, val notYetDecompiled: List<String>) {
    val isEmpty: Boolean get() = outsideCompileClasspath.isEmpty() && notYetDecompiled.isEmpty()

    companion object {
        val NONE = UnsearchedJars(emptyList(), emptyList())
    }
}

private val COMPILE_SCOPES: Set<DependencyScope> = setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED)

@RequiresReadLock
internal fun unsearchableClasspathJars(project: Project, module: Module? = null): UnsearchedJars {
    val covered = HashSet<String>()
    val compileVisible = HashSet<String>()
    val names = LinkedHashMap<String, String>()
    fun visitEntry(entry: OrderEntry) {
        val libraryEntry = entry as? LibraryOrderEntry ?: return
        val lib = libraryEntry.library ?: return
        val hasSources: Boolean = lib.getFiles(OrderRootType.SOURCES).isNotEmpty()
        for (root in lib.getFiles(OrderRootType.CLASSES)) {
            val disk: String = DecompilationCacheService.normalizeJarDiskPath(root.path)
            if (!disk.endsWith(".jar")) continue
            names.putIfAbsent(disk, root.path.replace('\\', '/').substringBefore("!/").substringAfterLast('/'))
            if (hasSources) covered.add(disk)
            if (libraryEntry.scope in COMPILE_SCOPES) compileVisible.add(disk)
        }
    }
    if (module != null) {
        OrderEnumerator.orderEntries(module).recursively().forEach { entry ->
            visitEntry(entry)
            true
        }
    } else {
        for (m in ModuleManager.getInstance(project).modules) {
            for (entry in ModuleRootManager.getInstance(m).orderEntries) {
                visitEntry(entry)
            }
        }
    }
    val service: DecompilationCacheService = DecompilationCacheService.getInstance(project)
    val cachedRoots: List<DecompilationCacheService.CachedLibraryInfo> = service.getCachedRoots()
    cachedRoots.forEach { covered.add(DecompilationCacheService.normalizeJarDiskPath(it.classesJarPath)) }
    val cachedHashes: Set<String> = cachedRoots.mapTo(HashSet()) { it.artifactHash }
    val uncovered: Map<String, String> = names.filterKeys { disk ->
        disk !in covered && service.artifactHashFor(disk) !in cachedHashes
    }
    return UnsearchedJars(
        outsideCompileClasspath = uncovered.filterKeys { it !in compileVisible }.values.distinct().sorted(),
        notYetDecompiled = uncovered.filterKeys { it in compileVisible }.values.distinct().sorted(),
    )
}

internal fun describeUnsearchableJars(jars: UnsearchedJars): String? {
    if (jars.isEmpty) return null
    return buildString {
        if (jars.outsideCompileClasspath.isNotEmpty()) {
            append(
                "${jars.outsideCompileClasspath.size} runtime- or test-only jar(s) were not searched: " +
                    "${sampleOf(jars.outsideCompileClasspath, 8)}. This is not a missing-sources problem: " +
                    "genDependencySources decompiles only the compile classpath, by design. Declare one as " +
                    "compileOnly (then sync) to make it searchable here, or search them as they are with " +
                    "mixin_search_bytecode(patterns=[...]) (pass jar=\"<name>\" for one) or " +
                    "mixin_list_jar_entries(jar=\"<name>\", regexPattern=...). ",
            )
        }
        if (jars.notYetDecompiled.isNotEmpty()) {
            append(
                "${jars.notYetDecompiled.size} compile-classpath jar(s) have not been decompiled yet: " +
                    "${sampleOf(jars.notYetDecompiled, 8)}. Run ./gradlew genDependencySources, then mixin_sync_project. ",
            )
        }
        append("mixin_get_dep_source(className=...) still reads any class in them.")
    }
}

internal fun describeUnsearchedJarsBriefly(jars: UnsearchedJars): String? {
    if (jars.isEmpty) return null
    val parts: MutableList<String> = mutableListOf()
    if (jars.outsideCompileClasspath.isNotEmpty()) {
        parts.add(
            "${jars.outsideCompileClasspath.size} runtime/test-only jar(s), not decompiled by design: " +
                sampleOf(jars.outsideCompileClasspath, 5),
        )
    }
    if (jars.notYetDecompiled.isNotEmpty()) {
        parts.add("${jars.notYetDecompiled.size} compile jar(s) not decompiled yet: ${sampleOf(jars.notYetDecompiled, 5)}")
    }
    return "(Not searched: ${parts.joinToString("; ")}. Search them with mixin_search_bytecode(patterns=[...]) or pass jar=\"<name>\" for one.)"
}

private fun sampleOf(names: List<String>, limit: Int): String =
    names.take(limit).joinToString(", ") + if (names.size > limit) ", and ${names.size - limit} more" else ""

private fun findFileByPathInTree(vf: VirtualFile, targetPath: String): VirtualFile? {
    ProgressManager.checkCanceled()
    if (vf.isDirectory) {
        for (child in vf.children) {
            findFileByPathInTree(child, targetPath)?.let { return it }
        }
        return null
    }
    val pathInJar: String? = vf.url.substringAfter("!/", "").takeIf { it.isNotEmpty() }
    val normalized: String = (pathInJar ?: vf.path).replace('\\', '/')
    return if (normalized == targetPath || normalized.endsWith("/$targetPath")) vf else null
}

internal fun cacheRootDisplayName(info: SourceRootInfo): String =
    info.typeLabel.substringAfter("$DECOMPILED_CACHE_LABEL: ", sourceRootDisplayName(info.root))

internal fun looksLikeUrlOrDiskPath(logicalPath: String): Boolean =
    logicalPath.contains("://") || logicalPath.contains("!/") || Regex("^[A-Za-z]:/").containsMatchIn(logicalPath)

/**
 * `jar://` or `file://` form of [raw]; a bare disk path becomes a jar URL when it contains `!/`,
 * and a relative disk part resolves against [basePath].
 */
internal fun normalizeSourceUrl(raw: String, basePath: String? = null): String {
    val trimmed: String = raw.trim().replace('\\', '/')
    val (scheme: String, rest: String) = when {
        trimmed.startsWith("jar://") -> "jar://" to trimmed.removePrefix("jar://")
        trimmed.startsWith("file://") -> "file://" to trimmed.removePrefix("file://")
        trimmed.contains("://") -> return trimmed
        trimmed.contains("!/") -> "jar://" to trimmed
        else -> "file://" to trimmed
    }
    val entry: String = if ("!/" in rest) "!/" + rest.substringAfter("!/") else ""
    return scheme + resolveAgainstBase(basePath, rest.substringBefore("!/")) + entry
}

internal fun jarEntryUrl(jarPath: String, entry: String): String =
    "jar://" + jarPath.trim().replace('\\', '/').trimEnd('/') + "!/" + entry.trim().replace('\\', '/').trimStart('/')

internal fun looksBinary(bytes: ByteArray): Boolean {
    val limit: Int = minOf(bytes.size, 8000)
    for (i in 0 until limit) {
        if (bytes[i] == 0.toByte()) return true
    }
    return false
}

internal sealed class ClassSourceLookup {
    /** [file] is a .java/.kt source, or the .class itself when no source exists (read through the IDE decompiler). */
    class Found(val file: VirtualFile) : ClassSourceLookup()
    data object NotFound : ClassSourceLookup()
}

/**
 * The best readable file for a class, in the order mixin_find_class uses: an attached source on any
 * classpath copy (the default-resolved copy can be the IDE's bundled binary while another copy has
 * sources), then the MixinMCP decompiled-cache copy, then the .class for the IDE decompiler.
 */
@RequiresReadLock
internal fun lookupClassSource(project: Project, className: String, scope: GlobalSearchScope?): ClassSourceLookup {
    val searchScope: GlobalSearchScope = scope ?: GlobalSearchScope.everythingScope(project)
    val psiClass: PsiClass = FqcnResolver.resolveNested(project, className, searchScope)
        ?: return ClassSourceLookup.NotFound
    val fqcn: String = psiClass.qualifiedName ?: className
    val copies: List<PsiClass> =
        (listOf(psiClass) + JavaPsiFacade.getInstance(project).findClasses(fqcn, searchScope)).distinct()
    val file: VirtualFile = copies.firstNotNullOfOrNull { attachedSource(it) }
        ?: copies.firstNotNullOfOrNull { decompiledCacheSource(project, it) }
        ?: psiClass.containingFile?.virtualFile
        ?: return ClassSourceLookup.NotFound
    return ClassSourceLookup.Found(file)
}

internal fun attachedSource(psiClass: PsiClass): VirtualFile? =
    (psiClass.navigationElement.containingFile ?: psiClass.containingFile)?.virtualFile
        ?.takeUnless { it.extension.equals("class", ignoreCase = true) }

/**
 * The decompiled-cache copy of [psiClass]'s top-level source file. IntelliJ never links a classes jar
 * to a synthetic cache root, so navigationElement stays on the .class; the copy decompiled from the
 * jar the class resolved from wins over other versions of the same mod.
 */
@RequiresReadLock
internal fun decompiledCacheSource(project: Project, psiClass: PsiClass): VirtualFile? {
    var top: PsiClass = psiClass
    while (true) top = top.containingClass ?: break
    val base: String = top.qualifiedName?.replace('.', '/') ?: return null
    val classJar: String? = psiClass.containingFile?.virtualFile?.path?.let { DecompilationCacheService.normalizeJarDiskPath(it) }
    val service: DecompilationCacheService = DecompilationCacheService.getInstance(project)
    val hits: List<Pair<VirtualFile, VirtualFile>> = collectSourceRootsWithMetadata(project)
        .filter { isDecompiledCacheLabel(it.typeLabel) || it.typeLabel.startsWith("$BUILDSCRIPT_LABEL_PREFIX (decompiled cache)") }
        .mapNotNull { info ->
            val file: VirtualFile? = info.root.findFileByRelativePath("$base.java")
                ?: info.root.findFileByRelativePath("$base.kt")
            file?.let { info.root to it }
        }
    val sameJar: VirtualFile? = hits.firstOrNull { (root, _) ->
        val info: DecompilationCacheService.CachedLibraryInfo? = service.cachedRootInfo(root)
        classJar != null && info != null && service.isClassesJarOf(info, classJar)
    }?.second
    return sameJar ?: hits.firstOrNull()?.second
}

/** [psiClass] as declared in its decompiled-cache source file, for source views whose line numbers match that file. */
@RequiresReadLock
internal fun decompiledCacheClass(project: Project, psiClass: PsiClass): PsiClass? {
    val file: VirtualFile = decompiledCacheSource(project, psiClass) ?: return null
    val owner: PsiClassOwner = PsiManager.getInstance(project).findFile(file) as? PsiClassOwner ?: return null
    val chain: List<String> = generateSequence(psiClass) { it.containingClass }.mapNotNull { it.name }.toList().asReversed()
    if (chain.isEmpty()) return null
    var current: PsiClass? = owner.classes.firstOrNull { it.name == chain.first() }
    for (name in chain.drop(1)) current = current?.findInnerClassByName(name, false)
    return current
}

/**
 * If the query looks like an FQCN (contains dots with lowercase segments, e.g.
 * "net.minecraft.world.entity.LivingEntity"), extracts the simple name so it
 * can be matched against PsiShortNamesCache which only stores short names.
 * Also handles slash-separated paths ("net/minecraft/.../LivingEntity").
 */
internal fun extractSimpleName(query: String): String {
    val trimmed = query.trim()
    if ('/' in trimmed) return trimmed.substringAfterLast('/')
    if ('.' in trimmed) {
        val parts = trimmed.split('.')
        if (parts.size >= 3 && parts.dropLast(1).any { it.first().isLowerCase() }) {
            return parts.last()
        }
    }
    return trimmed
}

/**
 * Builds a file-mask matcher from user input. Supports three modes:
 * - null / blank / "*" → match everything
 * - No glob characters (* ?) → case-insensitive substring match against the
 *   full path, so bare names like "LivingEntity" or "LivingEntity.java" work
 *   without requiring agents to wrap in wildcards.
 * - Contains glob characters → case-insensitive unanchored glob over the full
 *   path (single `*` crosses `/`); every other character is literal, so braces,
 *   parentheses, and `$` never reach the regex engine as syntax.
 * Backslashes are treated as path separators, matching the forward-slash paths
 * produced by [getPathForMask]. The regex is pre-compiled once instead of per-file.
 */
internal fun buildFileMaskMatcher(fileMask: String?): (String) -> Boolean {
    val mask: String? = fileMask?.trim()?.replace('\\', '/')
    if (mask.isNullOrBlank() || mask == "*") return { true }

    val hasGlob = '*' in mask || '?' in mask
    if (!hasGlob) {
        val lower = mask.lowercase()
        return { path -> path.lowercase().contains(lower) }
    }

    val compiled = Regex(globToRegex(mask), RegexOption.IGNORE_CASE)
    return { path -> compiled.containsMatchIn(path) }
}

internal fun globToRegex(glob: String): String = buildString {
    var literalStart = 0
    for ((i, ch) in glob.withIndex()) {
        if (ch != '*' && ch != '?') continue
        if (i > literalStart) append(Pattern.quote(glob.substring(literalStart, i)))
        append(if (ch == '*') ".*" else ".")
        literalStart = i + 1
    }
    if (literalStart < glob.length) append(Pattern.quote(glob.substring(literalStart)))
}

private const val MAX_GREP_FILE_BYTES: Long = 4L * 1024 * 1024

private val BINARY_ENTRY_EXTENSIONS: Set<String> = setOf(
    "class", "jar", "zip", "png", "jpg", "jpeg", "gif", "webp", "bmp", "ogg", "wav", "mp3", "flac",
    "mp4", "webm", "ttf", "otf", "woff", "woff2", "nbt", "dat", "bin", "ser", "so", "dll", "dylib",
    "ico", "icns", "jks", "keystore", "p12", "dsa", "rsa", "sf",
)

internal fun isBinaryEntryName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in BINARY_ENTRY_EXTENSIONS

/**
 * True when a directory at root-relative path [dirRel] (trailing slash) can hold files whose
 * root-relative path starts with [prefix]: the directory is an ancestor of the prefix, or lies
 * inside it.
 */
internal fun directoryMayContainPrefix(dirRel: String, prefix: String): Boolean =
    prefix.startsWith(dirRel, ignoreCase = true) || dirRel.startsWith(prefix, ignoreCase = true)
/**
 * Returns the path used for fileMask matching: the path of [vf] relative to
 * [root] (e.g. net/minecraft/world/entity/LivingEntity.java). Falls back to
 * the jar-internal path for files outside [root].
 */
internal fun getPathForMask(root: VirtualFile, vf: VirtualFile): String {
    // Relative to the root, not the jar: JDK src.zip roots are per-module directories
    // inside the zip (src.zip!/java.base), and jar-relative paths would prefix every
    // JDK file with the module name, breaking natural pathPrefix values like java/util/.
    val rootUrl: String = root.url.trimEnd('/')
    if (vf.url.startsWith("$rootUrl/")) {
        return vf.url.removePrefix("$rootUrl/").replace('\\', '/')
    }
    val pathInJar: String? = vf.url.substringAfter("!/", "").takeIf { it.isNotEmpty() }
    if (pathInJar != null) return pathInJar.replace('\\', '/')
    val rootPath: String = root.path.replace('\\', '/').trimEnd('/')
    val vfPath: String = vf.path.replace('\\', '/')
    return if (vfPath.startsWith(rootPath)) {
        vfPath.removePrefix(rootPath).trimStart('/')
    } else {
        vf.name
    }
}

@RequiresReadLock
internal fun collectRegexHits(
    vf: VirtualFile,
    root: VirtualFile,
    pattern: Pattern,
    matchesMask: (String) -> Boolean,
    hits: MutableList<DepSearchHit>,
    maxResults: Int,
    startTime: Long,
    timeout: Long,
    rootLabel: String = "",
    pathPrefix: String? = null,
    skipPath: (String) -> Boolean = { false },
    scannedFiles: IntArray? = null,
    unreadableFiles: IntArray? = null,
    prefilter: RegexLiteralPlanner.LiteralPrefilter = RegexLiteralPlanner.LiteralPrefilter.None,
) {
    collectRegexHits(
        vf = vf,
        root = root,
        regex = CompiledRegex.fromJavaPattern(pattern),
        matchesMask = matchesMask,
        hits = hits,
        maxResults = maxResults,
        startTime = startTime,
        timeout = timeout,
        rootLabel = rootLabel,
        pathPrefix = pathPrefix,
        skipPath = skipPath,
        scannedFiles = scannedFiles,
        unreadableFiles = unreadableFiles,
        prefilter = prefilter,
    )
}

@RequiresReadLock
internal fun collectRegexHits(
    vf: VirtualFile,
    root: VirtualFile,
    regex: CompiledRegex,
    matchesMask: (String) -> Boolean,
    hits: MutableList<DepSearchHit>,
    maxResults: Int,
    startTime: Long,
    timeout: Long,
    rootLabel: String = "",
    pathPrefix: String? = null,
    skipPath: (String) -> Boolean = { false },
    scannedFiles: IntArray? = null,
    unreadableFiles: IntArray? = null,
    prefilter: RegexLiteralPlanner.LiteralPrefilter = RegexLiteralPlanner.LiteralPrefilter.None,
    session: CompiledRegex.LineSession = regex.newLineSession(),
) {
    ProgressManager.checkCanceled()
    if (hits.size >= maxResults) return
    if (System.currentTimeMillis() - startTime > timeout) return

    if (vf.isDirectory) {
        if (pathPrefix != null && vf != root) {
            val dirRel: String = getPathForMask(root, vf) + "/"
            if (!directoryMayContainPrefix(dirRel, pathPrefix)) return
        }
        for (child in vf.children) {
            collectRegexHits(
                child,
                root,
                regex,
                matchesMask,
                hits,
                maxResults,
                startTime,
                timeout,
                rootLabel,
                pathPrefix,
                skipPath,
                scannedFiles,
                unreadableFiles,
                prefilter,
                session,
            )
        }
    } else {
        if (isBinaryEntryName(vf.name)) return
        if (vf.length > MAX_GREP_FILE_BYTES) return
        val pathToMatch: String = getPathForMask(root, vf)
        if (pathPrefix != null && !pathToMatch.startsWith(pathPrefix, ignoreCase = true)) return
        if (skipPath(pathToMatch)) return
        if (!matchesMask(pathToMatch)) return
        val bytes: ByteArray = try {
            vf.contentsToByteArray()
        } catch (e: Exception) {
            unreadableFiles?.let { count -> count[0]++ }
            return
        }
        if (looksBinary(bytes)) return
        val content = String(bytes, StandardCharsets.UTF_8)
        scannedFiles?.let { count -> count[0]++ }
        val remaining: Int = maxResults - hits.size
        if (remaining <= 0) return
        hits.addAll(
            matchContentLines(
                content = content,
                url = vf.url,
                filePath = pathToMatch,
                rootLabel = rootLabel,
                session = session,
                prefilter = prefilter,
                maxHits = remaining,
            ),
        )
    }
}

/**
 * Formats search hits grouped by file. Each file header shows the logical
 * path and URL once; matching lines are listed compactly underneath.
 */
internal fun formatGroupedHits(sb: StringBuilder, hits: List<DepSearchHit>) {
    val grouped: Map<String, List<DepSearchHit>> = hits.groupBy { it.url }
    for ((_, fileHits) in grouped) {
        val first = fileHits.first()
        sb.appendLine("--- ${first.filePath} [${first.rootLabel}] ---")
        sb.appendLine("url: ${first.url}")
        for (hit in fileHits) {
            sb.appendLine("  ${hit.lineNum}: ${hit.highlighted}")
        }
        sb.appendLine()
    }
}

/**
 * Formats hits with [contextLines] of surrounding lines per match, merging
 * overlapping windows per file so a short method body shows only once even
 * when the regex matches multiple lines inside it. Match lines keep the
 * `||markers||` highlighting from [collectRegexHits] and are prefixed with
 * `>`; context lines are prefixed with two spaces. Windows separated by gaps
 * are split with a `--` divider.
 *
 * Falls back to [formatGroupedHits] when [contextLines] is 0 or the file
 * content can't be read (binary entry, JAR closed, etc.).
 */
internal fun formatGroupedHitsWithContext(
    sb: StringBuilder,
    hits: List<DepSearchHit>,
    contextLines: Int,
    preloadedContent: Map<String, String> = emptyMap(),
) {
    if (contextLines <= 0) {
        formatGroupedHits(sb, hits)
        return
    }
    val grouped: Map<String, List<DepSearchHit>> = hits.groupBy { it.url }
    for ((url, fileHits) in grouped) {
        val first = fileHits.first()
        sb.appendLine("--- ${first.filePath} [${first.rootLabel}] ---")
        sb.appendLine("url: $url")
        val lines: List<String>? = preloadedContent[url]?.lines()
            ?: VirtualFileManager.getInstance().findFileByUrl(url)?.let {
                try {
                    String(it.contentsToByteArray(), StandardCharsets.UTF_8).lines()
                } catch (_: Exception) {
                    null
                }
            }
        if (lines == null) {
            for (hit in fileHits) {
                sb.appendLine("  ${hit.lineNum}: ${hit.highlighted}")
            }
            sb.appendLine()
            continue
        }

        val hitsByLine: Map<Int, DepSearchHit> = fileHits.associateBy { it.lineNum }
        val windows: List<IntRange> = mergeWindows(
            fileHits.map { it.lineNum }.sorted().distinct(),
            contextLines,
            lines.size,
        )
        for ((idx, window: IntRange) in windows.withIndex()) {
            if (idx > 0) sb.appendLine("--")
            for (lineNum in window) {
                val match: DepSearchHit? = hitsByLine[lineNum]
                if (match != null) {
                    sb.appendLine("> $lineNum: ${match.highlighted}")
                } else {
                    val raw: String = lines.getOrNull(lineNum - 1) ?: ""
                    sb.appendLine("  $lineNum: $raw")
                }
            }
        }
        sb.appendLine()
    }
}

/**
 * Builds a list of disjoint, sorted line ranges by expanding each match line
 * by [context] in both directions and merging adjacent/overlapping ranges.
 * Clamps to `1..lineCount`.
 */
private fun mergeWindows(matchLines: List<Int>, context: Int, lineCount: Int): List<IntRange> {
    if (matchLines.isEmpty() || lineCount <= 0) return emptyList()
    val result: MutableList<IntRange> = mutableListOf()
    var curStart: Int = (matchLines.first() - context).coerceAtLeast(1)
    var curEnd: Int = (matchLines.first() + context).coerceAtMost(lineCount)
    for (line: Int in matchLines.drop(1)) {
        val windowStart: Int = (line - context).coerceAtLeast(1)
        val windowEnd: Int = (line + context).coerceAtMost(lineCount)
        if (windowStart <= curEnd + 1) {
            curEnd = maxOf(curEnd, windowEnd)
        } else {
            result.add(curStart..curEnd)
            curStart = windowStart
            curEnd = windowEnd
        }
    }
    result.add(curStart..curEnd)
    return result
}