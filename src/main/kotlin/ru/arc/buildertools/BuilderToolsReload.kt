package ru.arc.buildertools

import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import ru.arc.autobuild.BuildBookLore
import ru.arc.autobuild.BuildBookSettings
import ru.arc.autobuild.BuilderStoragePaths
import ru.arc.autobuild.SystemBuildBookCatalog
import ru.arc.config.Config
import ru.arc.config.ConfigFileSnapshot
import ru.arc.config.ConfigManager
import ru.arc.persistence.AtomicFileStore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Comparator

internal enum class BuilderToolsReloadBlocker {
    STARTING_OR_RECOVERING,
    ACTIVE_OPERATION,
    PENDING_PREVIEW,
    VOLATILE_PLAYER_STATE,
    ACTIVE_CONSTRUCTION,
    DURABLE_BOOK_FLOW,
}

internal fun builderConstructionReloadBlocked(writesInFlight: Int, completionsInFlight: Int): Boolean {
    require(writesInFlight >= 0 && completionsInFlight >= 0)
    return writesInFlight > 0 || completionsInFlight > 0
}

internal sealed interface BuilderToolsReloadResult<out C> {
    data class Applied<C>(val config: C, val inPlace: Boolean = false) : BuilderToolsReloadResult<C>
    data class Busy(val blocker: BuilderToolsReloadBlocker) : BuilderToolsReloadResult<Nothing>
    data class Rejected(val failure: Throwable, val rollbackFailure: Throwable? = null) : BuilderToolsReloadResult<Nothing>
}

/** Sequential maintenance transaction; gameplay admission is checked before touching the active runtime. */
internal class BuilderToolsReloadService<C, R : AutoCloseable>(
    initialConfig: C,
    initialRuntime: R?,
    private val loadCandidate: () -> C,
    private val createRuntime: (C) -> R?,
    private val reloadBlocker: (R) -> BuilderToolsReloadBlocker?,
    private val publishConfig: (C) -> (() -> Unit),
    private val validateCandidate: (C) -> Unit = {},
    private val canRefreshInPlace: (C, C) -> Boolean = { _, _ -> false },
    private val refreshInPlace: ((R, C) -> Unit)? = null,
) : AutoCloseable {
    var config: C = initialConfig
        private set
    var runtime: R? = initialRuntime
        private set
    private var closed = false

    fun reload(): BuilderToolsReloadResult<C> {
        if (closed) return BuilderToolsReloadResult.Busy(BuilderToolsReloadBlocker.STARTING_OR_RECOVERING)
        val blocker = runtime?.let(reloadBlocker)
        if (blocker != null && (refreshInPlace == null || blocker == BuilderToolsReloadBlocker.STARTING_OR_RECOVERING)) {
            return BuilderToolsReloadResult.Busy(blocker)
        }
        val candidate = try {
            loadCandidate().also(validateCandidate)
        } catch (failure: Throwable) {
            return BuilderToolsReloadResult.Rejected(failure)
        }
        val previous = runtime
        if (previous != null && refreshInPlace != null && canRefreshInPlace(config, candidate)) {
            var rollback: (() -> Unit)? = null
            var refreshStarted = false
            return try {
                rollback = publishConfig(candidate)
                refreshStarted = true
                refreshInPlace.invoke(previous, candidate)
                config = candidate
                BuilderToolsReloadResult.Applied(candidate, inPlace = true)
            } catch (failure: Throwable) {
                var restoreFailure = (failure as? BuilderToolsConfigPublicationException)?.rollbackFailure
                fun restore(action: () -> Unit) {
                    try { action() } catch (error: Throwable) {
                        if (restoreFailure == null) restoreFailure = error else restoreFailure!!.addSuppressed(error)
                    }
                }
                rollback?.let { restore(it) }
                if (refreshStarted) restore { refreshInPlace.invoke(previous, config) }
                BuilderToolsReloadResult.Rejected(failure, restoreFailure)
            }
        }
        if (blocker != null) return BuilderToolsReloadResult.Busy(blocker)
        runtime = null
        try {
            // close seals native callbacks and finishes accepted I/O before returning.
            previous?.close()
        } catch (failure: Throwable) {
            return BuilderToolsReloadResult.Rejected(failure, failure)
        }
        var rollback: (() -> Unit)? = null
        return try {
            rollback = publishConfig(candidate)
            runtime = createRuntime(candidate)
            config = candidate
            BuilderToolsReloadResult.Applied(candidate)
        } catch (failure: Throwable) {
            var restoreFailure = (failure as? BuilderToolsConfigPublicationException)?.rollbackFailure
                ?: (failure as? BuilderToolsRuntimeActivationException)?.cleanupFailure
            try { rollback?.invoke() } catch (rollbackFailure: Throwable) {
                if (restoreFailure == null) restoreFailure = rollbackFailure else restoreFailure.addSuppressed(rollbackFailure)
            }
            if (restoreFailure == null) {
                try { runtime = createRuntime(config) } catch (rollbackFailure: Throwable) {
                    restoreFailure = rollbackFailure
                }
            }
            BuilderToolsReloadResult.Rejected(failure, restoreFailure)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val previous = runtime
        runtime = null
        previous?.close()
    }
}

/** Strict, side-effect-free validation of the files consumed by a new runtime. */
internal object BuilderToolsReloadPreflight {
    fun load(dataRoot: Path): BuilderToolsConfig = prepare(dataRoot).settings.validated()

    fun prepare(dataRoot: Path, afterCapture: () -> Unit = {}): BuilderToolsPreparedConfiguration {
        val builderPath = ConfigManager.moduleYamlPath(dataRoot, "builder-tools.yml")
        val runtimePath = ConfigManager.moduleYamlPath(dataRoot, "builder-tools-runtime.yml")
        val autoBuildPath = ConfigManager.moduleYamlPath(dataRoot, "auto-build.yml")
        val systemBooksPath = dataRoot.resolve("modules/system-build-books.yml")
        val sources = ConfigFileSnapshot.capture(mapOf(
            builderPath to MAX_CONFIG_SNAPSHOT_BYTES, autoBuildPath to MAX_CONFIG_SNAPSHOT_BYTES,
            runtimePath to MAX_CONFIG_SNAPSHOT_BYTES, systemBooksPath to SystemBuildBookCatalog.MAX_CATALOG_BYTES,
        ))
        afterCapture()
        val booksText = requireNotNull(sources.open(systemBooksPath)) { "system-build-books.yml is missing" }
            .reader(Charsets.UTF_8).use { it.readText() }
        val booksMapping = requireYamlMapping(booksText, "system-build-books.yml", SystemBuildBookCatalog.MAX_CATALOG_BYTES)
        val stagingRoot = Files.createTempDirectory(dataRoot, ".builder-reload-")
        return try {
            val modules = Files.createDirectories(stagingRoot.resolve(ConfigManager.MODULE_YAML_DIR))
            fun stage(path: Path, schema: Map<String, YamlValueType>, required: Boolean = true): Config? {
                val label = path.fileName.toString()
                val input = sources.open(path)
                if (input == null) {
                    require(!required) { "$label is missing" }
                    return null
                }
                val staged = modules.resolve(label)
                val original = input.use { it.readBytes() }
                validateTypes(requireYamlMapping(original.decodeToString(throwOnInvalidSequence = true), label), schema, label)
                Files.write(staged, original)
                return Config(stagingRoot, "modules/$label")
            }
            val builder = requireNotNull(stage(builderPath, BUILDER_TYPES))
            val autoBuild = requireNotNull(stage(autoBuildPath, AUTO_BUILD_TYPES))
            val runtimeOverride = stage(runtimePath, RUNTIME_OVERRIDE_TYPES, required = false)
            val updates = mutableMapOf<Path, BuilderConfigUpdate>()
            fun normalized(path: Path, config: Config, mergeDefaults: Boolean): MappingNode {
                val name = path.fileName.toString()
                val changed = mergeDefaults && config.mergeMissingFromBundled("modules/$name")
                if (!changed) config.saveStrict()
                val normalized = Files.readAllBytes(modules.resolve(name))
                if (changed) {
                    require(normalized.size <= MAX_CONFIG_SNAPSHOT_BYTES) { "Merged configuration is too large: $name" }
                    val original = requireNotNull(sources.open(path)).use { it.readBytes() }
                    updates[path] = BuilderConfigUpdate(original, normalized)
                }
                return requireYamlMapping(normalized.decodeToString(), name)
            }
            val builderMapping = normalized(builderPath, builder, mergeDefaults = true)
            val autoBuildMapping = normalized(autoBuildPath, autoBuild, mergeDefaults = true)
            val runtimeMapping = runtimeOverride?.let { normalized(runtimePath, it, mergeDefaults = false) }
            BuildBookSettings.validate(autoBuild, mergeForward = false)
            val settings = BuilderToolsConfig(builder, runtimeOverride).validated(validateNativeMaterials = false)
            val schematicsRoot = BuilderStoragePaths.resolveCandidate(dataRoot, settings.schematicsRoot)
            BuilderToolsPreparedConfiguration(
                dataRoot = dataRoot,
                settings = settings,
                builder = builder,
                autoBuild = autoBuild,
                systemBooks = if (settings.enabled) SystemBuildBookCatalog.parse(booksText) else null,
                schematicsRoot = schematicsRoot,
                sourceRevision = sources.revision,
                configUpdates = updates,
                nonPlaqueFingerprint = com.google.gson.Gson().toJson(listOf(
                    semanticYaml(builderMapping, ignorePlaque = true),
                    semanticYaml(autoBuildMapping),
                    runtimeMapping?.let { semanticYaml(it) },
                    semanticYaml(booksMapping),
                )),
            )
        } finally {
            Files.walk(stagingRoot).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    /** Compare every non-appearance value, including unknown keys, independently of comments and mapping order. */
    private fun semanticYaml(node: Node, path: String = "", ignorePlaque: Boolean = false): Any? = when (node) {
        is MappingNode -> node.value.associate { tuple ->
            val key = (tuple.keyNode as ScalarNode).value
            key to tuple.valueNode
        }.toSortedMap().mapNotNull { (key, value) ->
            val child = if (path.isEmpty()) key else "$path.$key"
            if (ignorePlaque && child in BuilderPlaqueAppearance.RELOAD_PATHS) null
            else key to semanticYaml(value, child, ignorePlaque)
        }.toMap()
        is SequenceNode -> node.value.map { semanticYaml(it, path, ignorePlaque) }
        is ScalarNode -> listOf(node.tag.value, node.value)
        else -> error("Unsupported YAML value in $path")
    }

    private fun requireYamlMapping(content: String, label: String, codePointLimit: Int? = null): MappingNode {
        // SnakeYAML Engine 3.0.1 can overrun its reader buffer at a split surrogate pair.
        val settings = LoadSettings.builder().setBufferSize(maxOf(1024, content.length + 1)).apply {
            // The input snapshot already enforces a byte limit. Use the same bound for the
            // catalogue's structural pass, before Bukkit validates its individual entries.
            if (codePointLimit != null) setCodePointLimit(codePointLimit)
        }.build()
        val document = Compose(settings).composeString(content).orElse(null)
        require(document is MappingNode) { "$label must contain a YAML mapping" }
        fun validateKeys(node: Node, depth: Int = 0) {
            require(depth <= 64) { "$label contains recursive or excessively nested YAML" }
            when (node) {
                is MappingNode -> {
                    val keys = hashSetOf<String>()
                    node.value.forEach { tuple ->
                        val key = tuple.keyNode as? ScalarNode ?: error("$label must use scalar mapping keys")
                        require(keys.add(key.value)) { "$label contains duplicate key '${key.value}'" }
                        validateKeys(tuple.valueNode, depth + 1)
                    }
                }
                is SequenceNode -> node.value.forEach { validateKeys(it, depth + 1) }
            }
        }
        validateKeys(document)
        return document
    }

    private fun validateTypes(root: MappingNode, schema: Map<String, YamlValueType>, label: String) {
        schema.forEach { (path, expected) ->
            val node = findNode(root, path) ?: return@forEach
            require(expected.accepts(node)) { "$label value '$path' must be ${expected.description}" }
        }
    }

    private fun findNode(root: MappingNode, path: String): Node? {
        var current: Node = root
        path.split('.').forEach { part ->
            val mapping = current as? MappingNode ?: return null
            current = mapping.value
                .firstOrNull { (it.keyNode as? ScalarNode)?.value == part }
                ?.valueNode
                ?: return null
        }
        return current
    }

    private enum class YamlValueType(val description: String) {
        MAPPING("a YAML mapping") {
            override fun accepts(node: Node): Boolean = node is MappingNode
        },
        BOOLEAN("a boolean") {
            override fun accepts(node: Node): Boolean = scalar(node)?.trim()?.lowercase() in BOOLEAN_VALUES
        },
        INT("an integer") {
            override fun accepts(node: Node): Boolean = scalar(node)?.trim()?.toIntOrNull() != null
        },
        LONG("a long integer") {
            override fun accepts(node: Node): Boolean = scalar(node)?.trim()?.toLongOrNull() != null
        },
        DOUBLE("a finite number") {
            override fun accepts(node: Node): Boolean = scalar(node)?.trim()?.toDoubleOrNull()?.isFinite() == true
        },
        DURATION("a duration such as 30s or 1h 30m") {
            override fun accepts(node: Node): Boolean = scalar(node)?.matches(DURATION_VALUE) == true
        },
        DECIMAL("a decimal number") {
            override fun accepts(node: Node): Boolean = scalar(node)?.trim()?.toBigDecimalOrNull() != null
        },
        STRING("a scalar string") {
            override fun accepts(node: Node): Boolean = node is ScalarNode
        },
        STRING_LIST("a list of scalar strings") {
            override fun accepts(node: Node): Boolean = node is SequenceNode && node.value.all { it is ScalarNode }
        };

        abstract fun accepts(node: Node): Boolean

        companion object {
            private val BOOLEAN_VALUES = setOf("true", "false", "yes", "no", "1", "0")
            private val DURATION_VALUE = Regex(
                """\s*(?:\d+\s*(?:ms|s|sec|m|min|h|hour|d|day)?\s*)+""",
                RegexOption.IGNORE_CASE,
            )

            fun scalar(node: Node): String? = (node as? ScalarNode)?.value
        }
    }

    private val BUILDER_TYPES = mapOf(
        "construction" to YamlValueType.MAPPING,
        "construction.site" to YamlValueType.MAPPING,
        "construction.site.panel" to YamlValueType.MAPPING,
        "construction.site.panel.glow" to YamlValueType.MAPPING,
        "construction.site.panel.border-trail" to YamlValueType.MAPPING,
        "preview" to YamlValueType.MAPPING,
        "preview.book-controls" to YamlValueType.MAPPING,
        "preview.book-plaque" to YamlValueType.MAPPING,
        "enabled" to YamlValueType.BOOLEAN,
        "allowed-worlds" to YamlValueType.STRING_LIST,
        "default-locale" to YamlValueType.STRING,
        "presentation.font" to YamlValueType.STRING,
        "locale.follow-client" to YamlValueType.BOOLEAN,
        "storage.schematics-root" to YamlValueType.STRING,
        "limits.max-changes" to YamlValueType.INT,
        "limits.max-clipboard-blocks" to YamlValueType.INT,
        "limits.max-scan-volume" to YamlValueType.LONG,
        "limits.absolute-max-axis" to YamlValueType.INT,
        "limits.blocks-per-tick" to YamlValueType.INT,
        "limits.base-hourly-changes" to YamlValueType.INT,
        "limits.maximum-range" to YamlValueType.DOUBLE,
        "timers.plan-ttl" to YamlValueType.DURATION,
        "timers.clipboard-ttl" to YamlValueType.DURATION,
        "timers.undo-ttl" to YamlValueType.DURATION,
        "timers.journal-retention" to YamlValueType.DURATION,
        "construction.container-radius" to YamlValueType.INT,
        "construction.online-inventory-range" to YamlValueType.DOUBLE,
        "construction.blocks-per-cycle" to YamlValueType.INT,
        "construction.tick-period-ticks" to YamlValueType.LONG,
        "construction.max-container-probes-per-tick" to YamlValueType.INT,
        "construction.max-cached-containers-per-project" to YamlValueType.INT,
        "construction.max-resolved-containers-per-call" to YamlValueType.INT,
        "construction.site.enabled" to YamlValueType.BOOLEAN,
        "construction.site.view-range" to YamlValueType.DOUBLE,
        "construction.site.outline.enabled" to YamlValueType.BOOLEAN,
        "construction.site.outline.material" to YamlValueType.STRING,
        "construction.site.outline.thickness" to YamlValueType.DOUBLE,
        "construction.site.outline.glow-color" to YamlValueType.STRING,
        "construction.site.panel.enabled" to YamlValueType.BOOLEAN,
        "construction.site.panel.face" to YamlValueType.STRING,
        "construction.site.panel.height-offset" to YamlValueType.DOUBLE,
        "construction.site.panel.front-offset" to YamlValueType.DOUBLE,
        "construction.site.panel.interaction-width" to YamlValueType.DOUBLE,
        "construction.site.panel.interaction-height" to YamlValueType.DOUBLE,
        "construction.site.panel.line-width" to YamlValueType.INT,
        "construction.site.panel.max-material-lines" to YamlValueType.INT,
        "construction.site.panel.background-color" to YamlValueType.STRING,
        "construction.site.panel.background-opacity" to YamlValueType.DOUBLE,
        "construction.site.panel.glow.enabled" to YamlValueType.BOOLEAN,
        "construction.site.panel.glow.color" to YamlValueType.STRING,
        "construction.site.panel.glow.material" to YamlValueType.STRING,
        "construction.site.panel.glow.thickness" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.enabled" to YamlValueType.BOOLEAN,
        "construction.site.panel.border-trail.particle" to YamlValueType.STRING,
        "construction.site.panel.border-trail.color" to YamlValueType.STRING,
        "construction.site.panel.border-trail.size" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.speed" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.tail-length" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.spacing" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.padding" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.update-interval-ticks" to YamlValueType.INT,
        "construction.site.panel.border-trail.view-range" to YamlValueType.DOUBLE,
        "construction.site.panel.border-trail.max-viewers" to YamlValueType.INT,
        "construction.site.menu.rows" to YamlValueType.INT,
        "construction.site.menu.refresh-period-ticks" to YamlValueType.LONG,
        "construction.site.menu.background-item" to YamlValueType.STRING,
        "construction.site.menu.background-fallback" to YamlValueType.STRING,
        "construction.site.menu.slots.overview" to YamlValueType.INT,
        "construction.site.menu.slots.progress" to YamlValueType.INT,
        "construction.site.menu.slots.resources" to YamlValueType.INT,
        "construction.site.menu.slots.control" to YamlValueType.INT,
        "construction.site.menu.materials.overview" to YamlValueType.STRING,
        "construction.site.menu.materials.progress" to YamlValueType.STRING,
        "construction.site.menu.materials.resources" to YamlValueType.STRING,
        "construction.site.menu.materials.pause" to YamlValueType.STRING,
        "construction.site.menu.materials.resume" to YamlValueType.STRING,
        "construction.site.menu.materials.unavailable" to YamlValueType.STRING,
        "construction.effects.enabled" to YamlValueType.BOOLEAN,
        "construction.effects.interval-blocks" to YamlValueType.INT,
        "construction.effects.sounds.enabled" to YamlValueType.BOOLEAN,
        "construction.effects.sounds.volume" to YamlValueType.DOUBLE,
        "construction.effects.sounds.pitch" to YamlValueType.DOUBLE,
        "construction.effects.particles.enabled" to YamlValueType.BOOLEAN,
        "construction.effects.particles.count" to YamlValueType.INT,
        "construction.effects.particles.spread" to YamlValueType.DOUBLE,
        "runtime.health-refresh-period-ticks" to YamlValueType.LONG,
        "runtime.player-recovery-retry-period-ticks" to YamlValueType.LONG,
        "runtime.progress-every-batches" to YamlValueType.INT,
        "preview.period-ticks" to YamlValueType.LONG,
        "selection-panel.distance" to YamlValueType.DOUBLE,
        "selection-panel.max-selection-distance" to YamlValueType.DOUBLE,
        "selection-panel.side-offset" to YamlValueType.DOUBLE,
        "selection-panel.height-offset" to YamlValueType.DOUBLE,
        "selection-panel.row-spacing" to YamlValueType.DOUBLE,
        "selection-panel.column-spacing" to YamlValueType.DOUBLE,
        "selection-panel.button-width" to YamlValueType.DOUBLE,
        "selection-panel.button-height" to YamlValueType.DOUBLE,
        "selection-panel.label-scale" to YamlValueType.DOUBLE,
        "selection-panel.reach" to YamlValueType.DOUBLE,
        "selection-panel.suppress-selection-glow" to YamlValueType.BOOLEAN,
        "selection-panel.obstacle-max-shift" to YamlValueType.DOUBLE,
        "preview.movement-period-ticks" to YamlValueType.LONG,
        "preview.radius" to YamlValueType.DOUBLE,
        "preview.outline-spacing" to YamlValueType.DOUBLE,
        "preview.max-selection-particles" to YamlValueType.INT,
        "preview.max-plan-displays" to YamlValueType.INT,
        "preview.anti-z-fighting" to YamlValueType.BOOLEAN,
        "preview.block-display-scale" to YamlValueType.DOUBLE,
        "preview.plan-display-range" to YamlValueType.DOUBLE,
        "preview.guidance-period-ticks" to YamlValueType.LONG,
        "preview.book-controls.enabled" to YamlValueType.BOOLEAN,
        "preview.book-plaque.follow-player" to YamlValueType.BOOLEAN,
        "preview.plan-title.fade-in-ticks" to YamlValueType.INT,
        "preview.plan-title.stay-ticks" to YamlValueType.INT,
        "preview.plan-title.fade-out-ticks" to YamlValueType.INT,
        "shop.enabled" to YamlValueType.BOOLEAN,
        "shop.max-quoted-materials" to YamlValueType.INT,
        "shop.max-auto-buy-items" to YamlValueType.INT,
        "shop.max-auto-buy-price" to YamlValueType.DECIMAL,
        "book-contracts.enabled" to YamlValueType.BOOLEAN,
        "book-contracts.construction-markup-percent" to YamlValueType.DECIMAL,
        "book-contracts.max-issue-price" to YamlValueType.DECIMAL,
        "book-contracts.auction-recovery-retry" to YamlValueType.DURATION,
        "book-contracts.player-materials-summary-limit" to YamlValueType.INT,
        "book-contracts.mysql.enabled" to YamlValueType.BOOLEAN,
        "book-contracts.mysql.host" to YamlValueType.STRING,
        "book-contracts.mysql.port" to YamlValueType.INT,
        "book-contracts.mysql.database" to YamlValueType.STRING,
        "book-contracts.mysql.username" to YamlValueType.STRING,
        "book-contracts.mysql.password" to YamlValueType.STRING,
        "book-contracts.mysql.ssl-mode" to YamlValueType.STRING,
        "book-contracts.mysql.fail-fast" to YamlValueType.BOOLEAN,
        "book-contracts.mysql.pool.minimum-idle" to YamlValueType.INT,
        "book-contracts.mysql.pool.maximum-size" to YamlValueType.INT,
        "book-contracts.mysql.pool.connection-timeout-ms" to YamlValueType.LONG,
        "book-contracts.mysql.pool.socket-timeout-ms" to YamlValueType.LONG,
        "book-contracts.mysql.pool.validation-timeout-ms" to YamlValueType.LONG,
        "book-contracts.mysql.pool.max-lifetime-ms" to YamlValueType.LONG,
        "safety.require-lands" to YamlValueType.BOOLEAN,
        "safety.require-coreprotect" to YamlValueType.BOOLEAN,
        "safety.replaceable-materials" to YamlValueType.STRING_LIST,
    )

    private val RUNTIME_OVERRIDE_TYPES = BUILDER_TYPES.filterKeys {
        it == "enabled" || it == "allowed-worlds" || it == "storage.schematics-root" || it == "presentation.font" ||
            it == "preview" || it == "preview.book-controls" || it == "preview.book-controls.enabled" ||
            it == "preview.book-plaque" || it == "preview.book-plaque.follow-player" ||
            it == "book-contracts.enabled" || it == "book-contracts.construction-markup-percent" ||
            it == "book-contracts.max-issue-price" || it.startsWith("book-contracts.mysql.")
    }

    private val AUTO_BUILD_TYPES = mapOf(
        "build-book.player-copy.max-offset" to YamlValueType.INT,
        "build-book.player-copy.max-per-player" to YamlValueType.INT,
        "build-book.player-copy.custom-model-data" to YamlValueType.INT,
        "build-book.player-copy.draft-custom-model-data" to YamlValueType.INT,
        "build-book.player-copy.active-custom-model-data" to YamlValueType.INT,
        "build-book.player-copy.active-custom-model-data-pool" to YamlValueType.STRING_LIST,
        "build-book.editor.overview.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.axis-x.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.axis-y.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.axis-z.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.rotation.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.reset.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.copy.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.preview-inactive.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.preview-book-mismatch.lore" to YamlValueType.STRING_LIST,
        "build-book.editor.preview-protection-denied.lore" to YamlValueType.STRING_LIST,
    ) + BuildBookLore.keys.associateWith { YamlValueType.STRING }
}

internal class BuilderToolsConfigPublicationException(
    cause: Throwable,
    val rollbackFailure: Throwable?,
) : RuntimeException("Builder-tools configuration publication failed", cause)

internal class BuilderConfigUpdate(val original: ByteArray, val merged: ByteArray)

/**
 * Merge-forwards both live YAML files with best-effort cross-file rollback. Each individual
 * replacement is atomic; if either merge fails, the exact previous bytes are restored.
 * Config trees are not reloaded in place: the module installs its prepared generation on main.
 */
internal object BuilderToolsConfigPublication {
    fun publish(prepared: BuilderToolsPreparedConfiguration): () -> Unit {
        val changed = prepared.sourceRevision.firstChanged()
        require(changed == null) { "Builder-tools configuration changed during preparation: ${changed?.fileName}; retry reload" }
        val snapshots = linkedMapOf<Path, FileSnapshot>()
        try {
            for ((path, update) in prepared.configUpdates) {
                val permissions = runCatching { Files.getPosixFilePermissions(path) }.getOrNull()
                // Include the current path before writing: an exception can follow a successful replacement.
                snapshots[path] = FileSnapshot(update.original, permissions)
                writeExact(path, FileSnapshot(update.merged, permissions))
            }
        } catch (failure: Throwable) {
            val rollbackFailure = runCatching { restoreAll(snapshots) }.exceptionOrNull()
            throw BuilderToolsConfigPublicationException(failure, rollbackFailure)
        }
        return { restoreAll(snapshots) }
    }

    private fun restoreAll(snapshots: Map<Path, FileSnapshot>) {
        var firstFailure: Throwable? = null
        snapshots.forEach { (path, snapshot) ->
            runCatching { writeExact(path, snapshot) }.exceptionOrNull()?.let { failure ->
                val previous = firstFailure
                if (previous == null) firstFailure = failure else previous.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }

    private fun writeExact(path: Path, snapshot: FileSnapshot) {
        val parent = checkNotNull(path.parent) { "Builder-tools publication path has no parent" }
        AtomicFileStore<ByteArray>(
            root = parent,
            relativePath = path.fileName,
            maxBytes = MAX_CONFIG_SNAPSHOT_BYTES.toLong(),
            encode = { it },
            decode = { it },
            validate = { restored ->
                require(restored.contentEquals(snapshot.bytes)) {
                    "Builder-tools configuration readback differs: ${path.fileName}"
                }
            },
        ).write(snapshot.bytes)
        snapshot.permissions?.let { Files.setPosixFilePermissions(path, it) }
    }

    private data class FileSnapshot(
        val bytes: ByteArray,
        val permissions: Set<PosixFilePermission>?,
    )

}

private const val MAX_CONFIG_SNAPSHOT_BYTES = 4 * 1024 * 1024
