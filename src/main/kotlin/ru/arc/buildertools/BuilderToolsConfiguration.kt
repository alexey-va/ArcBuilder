package ru.arc.buildertools

import ru.arc.autobuild.SystemBuildBookCatalog
import ru.arc.config.Config
import ru.arc.config.ConfigFileSnapshot
import ru.arc.text.LocalizedMiniMessage
import java.nio.file.Path

/** Loaded during startup/reload; its Config trees are never reloaded in place. */
internal data class BuilderToolsPreparedConfiguration(
    val dataRoot: Path,
    val settings: BuilderToolsConfig,
    val builder: Config,
    val autoBuild: Config,
    val systemBooks: SystemBuildBookCatalog?,
    val schematicsRoot: Path? = null,
    val messages: LocalizedMiniMessage = settings.messages(),
    val sourceRevision: ConfigFileSnapshot.Revision,
    val configUpdates: Map<Path, BuilderConfigUpdate>,
    val nonPlaqueFingerprint: String? = null,
)

internal fun onlyPlaqueAppearanceChanged(previous: BuilderToolsPreparedConfiguration, next: BuilderToolsPreparedConfiguration): Boolean =
    previous.dataRoot == next.dataRoot && previous.nonPlaqueFingerprint != null &&
        previous.nonPlaqueFingerprint == next.nonPlaqueFingerprint

/** Native consumers read one already-loaded generation without probing the filesystem. */
internal object BuilderToolsConfiguration {
    @Volatile
    private var active: BuilderToolsPreparedConfiguration? = null

    fun current(dataRoot: Path? = null): BuilderToolsPreparedConfiguration =
        checkNotNull(active?.takeIf { dataRoot == null || it.dataRoot == dataRoot }) { "Builder-tools configuration is not prepared" }

    fun builder(dataRoot: Path): Config = current(dataRoot).builder

    fun autoBuild(): Config = current().autoBuild

    fun install(prepared: BuilderToolsPreparedConfiguration) {
        active = prepared
    }

    fun clear() {
        active = null
    }
}
