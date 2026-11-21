<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# MixinMCP Changelog

## [Unreleased]

## [1.7.1]

### Added

- Stonecutter support. This mostly already worked, but there were a few minor issues when using both plugins together.

## [1.7.0] - 2026-11-19

### Added

- New tool `mixin_get_mc_sources`: Pull minecraft (or loader-patched) sources for a version not on your active project. Useful for porting!
- - Caching multiple mc versions can get quite big. Also added `mixin_manage_mc_sources_cache` for when this needs manual cleaning. 
- New tool `mixin_get_loader_sources`: NeoForge, Forge, Fabric Loader, or Fabric API sources for any version, without decompiling Minecraft. Also useful for porting.
- - Long generations run in the background: calls return a progress status after `timeoutMs` instead of timing out, and `mixin_ide_status` shows running jobs
- - `loaderVersion` is optional; the newest release for `mcVersion` is used
- LRU cleanup of the decompiled sources and search index caches in `~/.cache/mixinmcp`. Dependencies of open projects are never removed
- - Absolute cache limits are under Settings | Tools | MixinMCP (6 GiB decompiled sources, 512 MiB search index by default); anything unused for 30 days is removed regardless

### Changed

- Massive performance improvements to `mixin_search_in_deps` and `mixin_list_jar_entries(regexPattern=...)` (4x to 80x faster in testing)
- - Details: Scan in parallel off the read lock using persistent per-jar trigram shards (`~/.cache/mixinmcp/trigrams/`) 
- - Use linear-time RE2J matching, falling back to `java.util.regex` for Java-only syntax
- - Shards build in the background on first search, which scans in full until they finish; `mixin_ide_status` shows builds still running
- - Search timeout errors report when a pattern fell back from RE2J or the trigram index to plain regex

## [1.6.0]

### Added

- New tool `mixin_search_bytecode`: search compiled classes in any jar, a mods folder, or the classpath, jar-in-jar included. Hits are labeled by role (declares, extends/implements, refs, strings), `kinds` filters them, and literal patterns accept dotted class names and `Owner.member` / `Owner#member` forms
- `mixin_find_targeting_mixins` can now pass `jarPath` to read mixins from bytecode in any jar or mods folder, jar-in-jar included; before 26.x it also matches Mojang, intermediary, and Yarn names (`mcVersion`), and `methodName` matches both `method` selectors and `@At(target = ...)` references on the target class
- Gradle plugin gains `--decompiler-heap` / `mixinmcp { decompilerHeap }`

### Changed

- Gradle plugin: decompiles in a separate JVM, so large jars can no longer run a sync out of memory; out-of-memory jars retry once with double the heap
- The IDE warns when the Gradle plugin is older than 1.6.0
- `mixin_search_in_deps`: "Not searched" separates runtime-only jars (not decompiled by design) from compile jars not decompiled yet
- `mixin_get_dep_source`: header shows total lines, where to continue, and the jar a decompiled class came from
- `jarPath` calls no longer wait for indexing or a sync

### Fixed

- `mixin_sync_project` hanging when a sync was already running
- `mixin_sync_project` reporting the import done before it started
- Moved or duplicated jars reported as not decompiled
- Large audio and binary resources (such as `.mp3` and `.ser` files) in the decompiled cache triggering false unreadable-file warnings during `mixin_search_in_deps`
- `zipTree`-expanded NeoForge jars under `build/tmp/` misclassified as MDG merged game artifacts

## [1.5.3]

### Added

- Support for Antigravity

## [1.5.2] - 2026-09-18

### Added

- `mixin_list_jar_entries` can grep: `regexPattern` searches the text files of each jar, and `jarPath` accepts a folder of jars. This answers questions like "which mods in this pack depend on X" and reaches runtime-only jars that `mixin_search_in_deps` cannot
- `mixin_method_bytecode`: `regexPattern` shows only the matching instructions, each with its line and Mixin ordinal. Searching for a lambda's name finds where it is created
- `mixin_move_file`: `dryRun` and `ignoreConflicts`, matching the other refactor tools
- `mixin_safe_delete` removes a deleted mixin class's entries from its mixin configs, instead of refusing deletion by considering the json a blocking usage
- `mixin_search_in_deps` names the jars it could not search (runtime-only, or never decompiled)
- Class-not-found errors suggest classes with the same simple name, and point out a newly created file the IDE has not picked up yet

### Changed

- `mixin_call_hierarchy` lists each calling method once, with the Mixin ordinal and line of every call when it calls the target more than once
- `mixin_get_dep_source(path=...)` lists the other jars that ship the same path, such as a datapack overriding a vanilla file

### Fixed

- `mixin_get_dep_source(className=...)` failing on binary-only mods and runtime-only classes
- `mixin_find_class` line numbers for binary-only mods not matching `mixin_get_dep_source` and `mixin_search_in_deps`
- `mixin_get_dep_source(path=...)` missing vanilla data and asset files
- `mixin_move_file` moving a class despite access conflicts, breaking the build
- `methodDescriptor` picking the wrong overload for methods with generic parameters
- `mixin_call_hierarchy` including callers of other overloads
- Relative paths not working in `mixin_refresh_vfs`, `jarPath`, and `jar://` URLs
- Misleading labels: a repeated scope tag in `mixin_find_class`, data files shown as `.class` artifacts in `mixin_get_dep_source`, and a wrong "source not available" note in `mixin_call_hierarchy`

## [1.5.1]

### Fixed

- `mixin_find_class` marking `compileOnly` dependencies as not compile-visible in its `Modules:` line
- `mixin_get_dep_source` with `className` reporting no attached source when another classpath copy of the class has sources
- `mixin_sync_project` reporting that no resolve started when the resolve took longer than 10 seconds to begin
- Bumped required gradle plugin version to 1.5.0+

## [1.5.0]

### Added

- New tool `mixin_ide_status`: reports dumb mode, in-progress Gradle resolves or project imports, most recent sync outcome and its error text, and linked Gradle roots
- New tool `mixin_list_jar_entries`: lists a jar's entries with their sizes, by `jarPath` (any jar on disk) or `jar` (a substring of a classpath jar's file name or coordinates). narrowable using `pathPrefix` / `fileMask`
- `mixin_sync_project` now waits for the resolve and the project-data import that follows it and reports back with success, build failure, cancellation, or timeout; use `wait=false` to return as soon as the resolve starts and `timeoutMs` (default 90000, max 600000) to cap the wait
- `mixin_get_dep_source` can address any remote file by `className` or by `jarPath` + `entry`, so any jar on disk (a mod in a modpack folder), any standalone `.class` file (decompiled on demand), and any text resource (`mods.toml`, `fabric.mod.json`, lang files, recipes, mixin configs) can be read
- `mixin_class_bytecode` and `mixin_method_bytecode` also get `jarPath` to read a class straight from a jar on disk
- `mixin_search_in_deps`: new `roots` types: `game` and `jdk`, newly separable for minecraft/jdk sources from the existing `all`, `library`, `decompiled`, and `buildscript`
- `mixin_list_source_roots`: new `filter` "is jar X attached" in one call, matched against each root's label, jar name, Maven coordinates, and URL
- `mixin_find_class` prints a `Modules:` line naming the modules whose classpath provides the class, tagging every non-compile dependency scope
- Added several aliases for parameters that could be accepted outright when they only mean one thing on that tool (`pattern` for `regexPattern`, `class` for `className`, `limit` for `maxResults`); the rest are suggested in the unknown-parameter error (`file` for `path`, `offset` for `lineNumber`)
- Gradle plugin: `genDependencySources --jar <path>` (repeatable) and `mixinmcp { extraJars.from(...) }` decompile jars that are on no classpath, tracked in `.gradle/mixinmcp/adhoc-manifest.json`. These source roots are marked `[ad hoc jar]`

### Changed

- Every tool now waits at most 30 seconds for a busy IDE (indexing, a Gradle resolve, or the project-data import) and returns an error naming what it's waiting on instead of hanging. Exempt: `mixin_sync_project`, `mixin_refresh_vfs`, `mixin_ide_status`, and `mixin_mappings_lookup` 
- Three parameters renamed for consistency: `path` -> `filePath` on `mixin_refresh_vfs`, `force` -> `ignoreConflicts` on `mixin_safe_delete` (matching other refactor tools), and `methodName` -> `newMethodName` on `mixin_extract_method`. Added old names as aliases
- `mixin_search_in_deps` scan order is now: 1. game roots -> 2. other libraries `-sources.jar` -> 3. decompiled cache -> 4. JDK `src.zip` -> 5. buildscript. (JDK scans were often first in results before)
- `mixin_search_in_deps` now reports per root how many files could not be read. On timeout, it names the root where the scan stopped
- `mixin_list_source_roots` names decompiled-cache roots by Maven coordinates plus jar file name, then condenses them to a name grid (like other library roots)
- `mixin_sync_project` no longer attempts Maven (this was never actually implemented. might do so later)
- Jar entries not in any source root are now labeled `Jar entry (not a source root)` instead of `Classes JAR (binary)`
- Gradle plugin: local `files(...)` jar dependencies are now decompiled, named by their file name, instead of skipped. `cleanSourcesCache` removes both manifests and both sets of cache entries

### Fixed

- `mixin_sync_project` getting passed a Windows backslash erroring with "No Gradle project is linked at this path"
- `mixin_search_in_deps`: `fileMask` values holding regex metacharacters or backslashes (`{Foo,Bar}*.java`, `com\intellij*`) throwing a raw regex error
- `mixin_search_in_deps`: `pathPrefix` being case-sensitive, and an issue when passing URL or disk path as `pathPrefix`
- Decompiled cache and source auto-attach not refreshing after a sync whose Gradle root differed from the IDE project directory, or was passed in a non-canonical form
- `mixin_find_class` with `module=` reporting a class as missing when it exists on the classpath but outside that module's compile scope

## [1.4.1]

### Added

- `mixin_get_dep_source` now accepts an explicit inclusive range via `startLine` / `endLine`, which overrides the `lineNumber` window; `startLine` alone reads to end of file, `endLine` alone reads from line 1
- Every `mixin_*` tool now rejects parameter names it does not declare, listing the accepted ones, instead of silently dropping bad args and running on defaults.
- Re-added `direction="down"` to `mixin_move_members` (now supported by IntelliJ API)

### Fixed

- Buildscript classpath roots are now served from a snapshot recomputed on project open, after Gradle sync, and when the indexing setting changes. Fixes a VFS refresh related IDE process hang related to File System Synchronization
- Guard against underflows in `mixin_get_dep_source`'s `linesBefore` / `linesAfter`
- Mixin MCP no longer bundles its own `kotlinx-serialization-json`; now uses the IDE's copy.

### Changed

- Tools now register through one `mcpToolsProvider` extension (`MixinMcpToolsProvider`) instead of one `mcpToolset` entry per class, so each reflected tool can be wrapped with the unknown-parameter check

## [1.4.0]

### Added

- Claude Code plugin: the `mixinmcp-tools` and `mixin-writing` skills now install once per machine with `/plugin marketplace add muon-rw/MixinMCP` then `/plugin install mixinmcp@mixinmcp`, instead of being copied into each project

### Removed

- No longer inject skills or rules into project `.cursor`/`.claude` directories, nor auto-`.gitignore`. A one-time migration on project open moves previously injected files that MixinMCP can attribute to itself into a backup under the IDE system dir. 
- Cursor support dropped entirely for now, pending a Cursor plugin
- Now-irrelevant settings from auto-injection: automatic add, overwrite on open, and non-Minecraft JVM tool-skill injection

## [1.3.1]

### Improved

- Empty or filtered results across the toolset now always state what was scanned and why nothing matched
- Error messages better distinguish causes (filter matched nothing vs. content missed, unresolved vs. unreadable class, stale bytecode, module-pin misses)

### Fixed

- `mixin_find_targeting_mixins` with methodName no longer silently drops `@Overwrite` mixins.
- Truncation footers now appear only when further results actually exist
- Refactor tools no longer overstate their results
- Fixed bad "plugin not detected" hints on multiloader builds when the plugin was only applied to subprojects

## [1.3.0]

### Added

- All search tools now cover Gradle plugins, their transitives, buildSrc, and the Gradle API, on both groovy/kotlin script DSLs. Build plugins without published sources need the MixinMCP Gradle plugin 1.3.0.
- Dependency text search also covers JDK sources and synthetic library sources contributed by other plugins.
- The Gradle plugin warning now also fires when the applied plugin is older than this release requires, not only when it is missing.

## [1.2.1]

- Now requires IntelliJ IDEA 2026.2 or later. 2026.1 is no longer supported.

### Improved

- In `mixin_call_hierarchy`, clarify when a non-method call is an initializer.  
- For reference and hierarchy results, return project-root-relative paths instead of absolute.
- A few optimizations related to VFS and coroutines

### Fixed

- Refactor tools now flush the pending VFS write to disk before returning, to accommodate for IntelliJ 2026.2 changes to VFS. 

### Removed

- `mixin_move_members` no longer supports `direction="down"` (push members into subclasses) due to API changes in IntelliJ 2026.2. Pull-up and move-to-class are unaffected.

## [1.2.0]

### Added

- New tool `mixin_rename`. Rename a class, method, field, parameter, or local (more configurable against blocking factors than IntelliJ's built-in `rename_refactoring`, which discards conflicts silently)
- New reference-aware refactor tools: `mixin_extract_method`, `mixin_introduce_variable`, `mixin_inline` (method/field/local), and `mixin_move_members`
- Note: the above have minimal to no Kotlin support for now, and are mostly tested against Java. 

### Improved

- New setting (off by default): inject only the `mixinmcp-tools` skill into all JVM projects (not just Minecraft), since the tool is now fairly generalizable
- All tool read actions are now cancellable suspending reads that yield to IDE writes and wait for indexing; should reduce most remaining UI-freeze impact
- Same-name copies of a file (e.g. in a multiloader project with platform modules) now collapse into one annotated line (`Mob (3 variants, 2 distinct)`); a `module` parameter (e.g. `common.main`) can pin a specific version  
- `mixin_list_source_roots` is condensed by default; `verbose=true` restores the full per-root listing
- Error feedback UX improvements for a few tools
- `mixin_search_symbols` now ranks exact > prefix > substring and excludes Gradle's shaded `impldep` classes; `mixin_search_in_deps` now leads a timed-out partial result with a `Search INCOMPLETE` banner
- Version-stamp injected skills for better tracking
- Vineflower bumped to 1.12.0 (better decompiled output, mostly Kotlin related)
- Add explicit support for Loom-style NeoForge/Forge toolchains (neo-loom, likely Arch Loom)

### Fixed

- `mixin_safe_delete` and `mixin_move_file` no longer throw on Kotlin targets (light-class elements are unwrapped to their source declarations)
- `mixin_find_targeting_mixins` resolves `Outer$Inner` dollar-form input correctly and no longer lists stale copies of your own mixins from build-output jars
- Semantic searches: `mixin_find_references` no longer over-scans the classpath, and searches stop once `maxResults` is reached

## [1.1.1]

### Improved

- Minor bits of documentation and skills related to changes in 1.1.0

## [1.1.0]

**Update the Gradle Plugin for this release**!

Minimum IntelliJ version is now 2026.1

### Improved

- Source auto-attach now covers MDG vanilla-mode merged jars (typically multiloader common modules using MDG)
- Source auto-attach now covers IntelliJ Platform plugin sources: the DevKit-downloaded platform sources jar is re-attached to the dist and bundled-plugin libraries after sync. Mostly a workaround for some current IntelliJ shortcomings, for MixinMCP's own development
- Decompiled cache roots that duplicate already-attached library sources are no longer indexed; fixes the same vanilla file appearing repeatedly in Show Usages and Search Everywhere
- Gradle plugin: Minecraft jars are no longer source-mirrored into the cache; each toolchain's own sources jar is used when present, keeping decompilation as the fallback *only* when it isn't.
- Gradle plugin: the unresolved-artifact warning now lists the actual failure causes (e.g. corrupt cached jars) instead of guessing at missing mapping data
- Gradle plugin: Added QoL feature to detect and purge automatically corrupt or truncated cached downloads. Thank you Cursemaven, very cool.
- Injected skills/references updated for the above: MDG vanilla-mode coverage, the sibling sources fallback, decompiled-root dedup semantics, the corrupt-download purge flow, and synthetic fields in `mixin_class_bytecode`
- Plugin SDK compliance: source auto-attach is now a project service on a coroutine scope, removing EDT file IO, an internal Alarm constructor, and a Project-parented disposable. 
- Plugin SDK compliance: No longer bundle kotlin-stdlib or org.jetbrains annotations

### Fixed

- `mixin_class_bytecode` and `mixin_method_bytecode` now work on your own project's classes. Requires a build first 
- `mixin_find_class` still sometimes surfacing a decompiled mirror when a sources jar is attached
- `mixin_class_bytecode` with filter="synthetic" now lists synthetic fields (such as this$0, $VALUES, switch-map fields); the fields section was previously omitted entirely for that filter

## [1.0.6]

### Fixed

- `mixin_find_class` now properly lists nested/inner classes (classes, interfaces, enums, records, annotation types), in a new `--- Nested classes ---` section

## [1.0.5]

### Added

- New tool `mixin_safe_delete`: Delete a class, method, or field after a project-wide usage check. Optional flags: `force=true` (deletes anyway) `dryRun=true` (only reports)
- New tool `mixin_move_file`: Move a class to a new package, updating the package declaration and all references across the project

### Fixed

- `mixin_method_bytecode` and `mixin_class_bytecode` now read Java 25 class files (used by Minecraft 26.1+); ASM bumped 9.7.1 → 9.9.1

## [1.0.4]

### Improved

- Adjusted UX for `mixin_super_methods`, output should now be more clear about which classes own which methods

## [1.0.3]

### Added

- `mixin_find_class` now accepts `methodName` and `fieldName`. When set, the tool returns only that method's (or field's) source plus the class header instead of dumping the whole file. Overloads are listed in order; if the name is only inherited, the inherited declaration is shown with an `(inherited from X)` tag.
- `mixin_search_in_deps` now accepts `contextLines` (default 0, max 200). When set, each match is rendered with N surrounding lines, overlapping windows merged per file. Match lines stay highlighted with `||markers||` and are prefixed with `>`; this captures short method bodies inline without a follow-up `mixin_get_dep_source` call.

### Improved

- Multi-project IDE setups now return a more actionable error listing the open project paths and reminding the agent to retry with the IntelliJ's auto-injected `projectPath` argument if they miss it
- Moved Fabric/Forge/Neo vanilla source attachment debugging out of the main mixinmcp-tools skill into its own reference

## [1.0.2]

### Added

- New tool `mixin_refresh_vfs`: Force-refresh IntelliJ's VFS so on-disk changes from external tools become visible. Useful for Claude Code
- Recommend setting the above in CLAUDE.md when using Claude Code if not using the Claude Code IntelliJ plugin

## [1.0.1]

### Improved

- Overall IDE performance while the MCP server is performing broad-scoped reads

## [1.0.0]

### Added

- New tool `mixin_find_overrides`: walks down to every overrider of a method across project and dependencies, complementing `mixin_super_methods` which walks up. Abstract overrides are tagged `[abstract]`; non-overridable methods short-circuit with an explanation.
- New `maxResults` parameter on `mixin_type_hierarchy`: caps the subclasses/implementors listing (default 50). Both `maxResults` and `maxDepth` are now validated instead of silently returning empty output.

### Improved

- `mixin_type_hierarchy` now lists transitively inherited interfaces, each tagged with origin: `from X` for interfaces pulled in by a superclass, `via X` for those reached by extending another interface. Results are deduplicated across the chain.
- `mixin_super_methods` now walks the full super-method chain instead of stopping at the direct super. Output is indented by depth, tags roots and interface entries, and deduplicates across diamond hierarchies.
- `mixin_call_hierarchy` callees now cover constructor calls (`new Foo(...)`), method references (`Foo::bar`, `Foo::new`), and the real synthetic target behind each lambda, resolved through the `INVOKEDYNAMIC`/`LambdaMetafactory` bootstrap handle. Output includes the JVM descriptor ready to paste into `@At(target="...")`; constructors are tagged `[ctor]` and synthetic lambdas (`lambda$X$N`) are tagged `[lambda]`.
- `mixin_call_hierarchy` `maxDepth` now works; it was previously ignored, so the tool always returned exactly one level. Both directions now recurse, with results indented per depth (`[L1]`, `[L2]`…) and cycles marked `[cycle]`. The parameter is validated to `1..10`; the default remains `3`.
- `mixin_call_hierarchy` now handles Kotlin and other JVM languages uniformly via UAST fallbacks. Kotlin/Groovy/Scala callers surface as proper `[L1]` entries instead of `(non-method context)` leaves, and callees of Kotlin source methods are walked via UAST when the Java-PSI body is null. This avoids falling through to bytecode, which often fails for uncompiled in-project source.

## [0.9.0]

### Added

- New tool `mixin_mappings_lookup` — converts class/method/field names between mojmap, yarn, intermediary, srg, and obf. 
- - MC version is auto-detected from `gradle.properties` if a version is not passed explicitly in the tool call. 
- - Mappings are downloaded on demand from canonical sources (Mojang launcher meta, Fabric Maven, Forge/NeoForge Maven) and cached under `~/.cache/mixinmcp/mappings/`, so conversions work across loaders without needing the project to have all mappings locally.

### Improved

- Improved Plugin description and made Setup guide in README easier to follow

### Fixed

- `mixin_find_targeting_mixins` missing injector types `@ModifyReceiver`, `@ModifyReturnValue` , `@WrapWithCondition`, `@WrapMethod`

## [0.8.2]

### Added

- Attempt to auto-attach MDG merged sources again post ide sync, just in-case MDG failed

### Improved

- Improved fallback/error messages for issues with MDG merged sources access

## [0.8.1]

### Added

- Fallback hints and skill notes for agents attempting to access Forge/Neoforge merged sources

### Improved

- Improve adherence to MCP tools over built-in system-prompt/Cursor server tools for stupider agents

## [0.8.0]

### Added

- **Claude Code support** — skill and rule injection now works with Claude Code in addition to Cursor
- Automatically clean up old injected rules on startup
- **`mixin_find_references` field support** — `memberName` now resolves fields (e.g. `DATA_HEALTH_ID`), not just methods
- **`mixin_search_in_deps` new parameters** — `pathPrefix` (e.g. `net/minecraft/`) to scope searches, `roots` to select `library`/`decompiled`/`all`; automatic deduplication when library sources and decompiled cache overlap
- **`mixin_call_hierarchy` bytecode fallback** — callees direction now extracts INVOKE targets from bytecode when the source body is unavailable (binary merged JAR classes)
- **`mixin_list_source_roots` toolchain detection** — detects MDG merged JARs, categorizes roots by type, and auto-detects whether vanilla MC is searchable or binary-only

### Fixed

- `mixin_find_class` SourceKind no longer labels MDG/Forge merged JARs as "Project source" — now correctly reports "MDG/Forge merged artifact"
- `mixin_type_hierarchy` no longer emits `null` entries for anonymous/inner classes in subclass listings
- `mixin_super_methods` / `mixin_call_hierarchy` / `mixin_find_references` no longer show duplicate identical overloads in disambiguation errors; now includes declaring class
- `mixin_method_bytecode` error for non-existent methods now shows fuzzy matches and truncates large method lists instead of dumping hundreds of names

### Improved

- Migrate rule injection to use skills + references instead of inline rules
- `mixin_search_in_deps` regex errors now include a hint suggesting which metacharacters to escape
- SKILL.md rewritten with toolchain-specific guidance (ForgeGradle vs MDG vs Fabric Loom), new parameter docs, and field reference examples

## [0.7.0]

- Rewrite decompilation cache to use proper content-based hash, fixing unnecessary re-decompilation
- Improve regex handling in tools
- Fix compileOnly dependencies without published source jars not being indexed or decompiled
- Fix runtimeOnly dependencies being decompiled and indexed
- Downgrade required JDK to 17

## [0.6.7]

- More mixin reference tips

## [0.6.6]

- Improve some default mixin reference tips in the injected ruleset

## [0.6.5]

- Mirror published `-sources.jar` into the decompilation cache, to ensure dependencies using
  transformed/remapped classpath jars are always searchable
- Also index `.kt` sources from published source jars

## [0.6.4]

- Fix issues with decompilation state
- Rename `mixinDecompile` gradle task -> `genDependencySources`
- Add `cleanSourcesCache`

## [0.6.3]

- Fix unresolvable dependencies preventing full gradle sync due to decompile task
- Show pop-up warning when some dependencies were not decompiled

## [0.6.2]

- Auto gitignore injected rules

## [0.6.1]

- Only refresh the cursor rules dir when injecting rules

## [0.6.0]

- Automatically inject recommended rules for Cursor into Minecraft projects on open
- Warn when opening a Minecraft project that doesn't contain the MixinMCP-Decompile plugin
- Clean up tool descriptions a bit more
- Renamed `mixin_debug_roots` ->  `mixin_list_source_roots`

## [0.5.2]

- Automatically run decompile on project sync
- Detect and warn if the decompile task is likely to fail due to OOM
- Properly skip sources jars for decompilation

## [0.5.1]

- Fix decompilation cache handling in multiloader environments
- Each Gradle subproject now writes its own manifest; decompiled output is shared via a global content-addressed store
- Replace destructive per-run orphan cleanup with 30-day time-based eviction of untouched cache entries
- IntelliJ plugin merges per-project manifests with backward-compatible fallback to the legacy global manifest

## [0.5.0]

- New tools for finding mixins affecting target class
- Improvements to error message feedback
- Improve detection of vanilla sources in cases of loader patching

## [0.4.3]

- Changes to Decompile plugin for compatibility

## [0.4.2]

- More tool documentation improvements

## [0.4.1]

- Minor optimizations to documentation/regex lookup

## [0.4.0]

- Decompilation cache is now handled via a gradle plugin - see the README
- Fixed all known issues with decompiled pseudo-source search resolution

## [0.3.1]

- Bump supported version to 2025.3.3

## [0.3.0]

- Add decompilation + cache

## [0.2.0]

- Add path-based file resolution
- Improve tool call error handling 
- Update tool documentation and README

## [0.1.0]

- Initial Alpha

[Unreleased]: https://github.com/muon-rw/MixinMCP/compare/1.7.1...HEAD
[1.7.1]: https://github.com/muon-rw/MixinMCP/compare/1.7.0...1.7.1
[1.7.0]: https://github.com/muon-rw/MixinMCP/compare/1.6.0...1.7.0
[1.6.0]: https://github.com/muon-rw/MixinMCP/compare/1.5.3...1.6.0
[1.5.3]: https://github.com/muon-rw/MixinMCP/compare/1.5.2...1.5.3
[1.5.2]: https://github.com/muon-rw/MixinMCP/compare/1.5.1...1.5.2
[1.5.1]: https://github.com/muon-rw/MixinMCP/compare/1.5.0...1.5.1
[1.5.0]: https://github.com/muon-rw/MixinMCP/compare/1.4.1...1.5.0
[1.4.1]: https://github.com/muon-rw/MixinMCP/compare/1.4.0...1.4.1
[1.4.0]: https://github.com/muon-rw/MixinMCP/compare/1.3.1...1.4.0
[1.3.1]: https://github.com/muon-rw/MixinMCP/compare/1.3.0...1.3.1
[1.3.0]: https://github.com/muon-rw/MixinMCP/compare/1.2.1...1.3.0
[1.2.1]: https://github.com/muon-rw/MixinMCP/compare/1.2.0...1.2.1
[1.2.0]: https://github.com/muon-rw/MixinMCP/compare/1.1.1...1.2.0
[1.1.1]: https://github.com/muon-rw/MixinMCP/compare/1.1.0...1.1.1
[1.1.0]: https://github.com/muon-rw/MixinMCP/compare/1.0.6...1.1.0
[1.0.6]: https://github.com/muon-rw/MixinMCP/compare/1.0.5...1.0.6
[1.0.5]: https://github.com/muon-rw/MixinMCP/compare/1.0.4...1.0.5
[1.0.4]: https://github.com/muon-rw/MixinMCP/compare/1.0.3...1.0.4
[1.0.3]: https://github.com/muon-rw/MixinMCP/compare/1.0.2...1.0.3
[1.0.2]: https://github.com/muon-rw/MixinMCP/compare/1.0.1...1.0.2
[1.0.1]: https://github.com/muon-rw/MixinMCP/compare/1.0.0...1.0.1
[1.0.0]: https://github.com/muon-rw/MixinMCP/compare/0.9.0...1.0.0
[0.9.0]: https://github.com/muon-rw/MixinMCP/compare/0.8.2...0.9.0
[0.8.2]: https://github.com/muon-rw/MixinMCP/compare/0.8.1...0.8.2
[0.8.1]: https://github.com/muon-rw/MixinMCP/compare/0.8.0...0.8.1
[0.8.0]: https://github.com/muon-rw/MixinMCP/compare/0.7.0...0.8.0
[0.7.0]: https://github.com/muon-rw/MixinMCP/compare/0.6.7...0.7.0
[0.6.7]: https://github.com/muon-rw/MixinMCP/compare/0.6.6...0.6.7
[0.6.6]: https://github.com/muon-rw/MixinMCP/compare/0.6.5...0.6.6
[0.6.5]: https://github.com/muon-rw/MixinMCP/compare/0.6.4...0.6.5
[0.6.4]: https://github.com/muon-rw/MixinMCP/compare/0.6.3...0.6.4
[0.6.3]: https://github.com/muon-rw/MixinMCP/compare/0.6.2...0.6.3
[0.6.2]: https://github.com/muon-rw/MixinMCP/compare/0.6.1...0.6.2
[0.6.1]: https://github.com/muon-rw/MixinMCP/compare/0.6.0...0.6.1
[0.6.0]: https://github.com/muon-rw/MixinMCP/compare/0.5.2...0.6.0
[0.5.2]: https://github.com/muon-rw/MixinMCP/compare/0.5.1...0.5.2
[0.5.1]: https://github.com/muon-rw/MixinMCP/compare/0.5.0...0.5.1
[0.5.0]: https://github.com/muon-rw/MixinMCP/compare/0.4.3...0.5.0
[0.4.3]: https://github.com/muon-rw/MixinMCP/compare/0.4.2...0.4.3
[0.4.2]: https://github.com/muon-rw/MixinMCP/compare/0.4.1...0.4.2
[0.4.1]: https://github.com/muon-rw/MixinMCP/compare/0.4.0...0.4.1
[0.4.0]: https://github.com/muon-rw/MixinMCP/compare/0.3.1...0.4.0
[0.3.1]: https://github.com/muon-rw/MixinMCP/compare/0.3.0...0.3.1
[0.3.0]: https://github.com/muon-rw/MixinMCP/compare/0.2.0...0.3.0
[0.2.0]: https://github.com/muon-rw/MixinMCP/compare/0.1.0...0.2.0
[0.1.0]: https://github.com/muon-rw/MixinMCP/commits/0.1.0
