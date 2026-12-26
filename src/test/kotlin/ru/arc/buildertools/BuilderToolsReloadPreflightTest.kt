package ru.arc.buildertools

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import java.nio.file.Files
import java.nio.file.Path

class BuilderToolsReloadPreflightTest : FunSpec({
    fun configRoot(): Path = Files.createTempDirectory("arc-builder-reload-preflight-").also { root ->
        Config(root, "modules/builder-tools.yml")
        Config(root, "modules/auto-build.yml")
        Config(root, "modules/system-build-books.yml")
    }

    test("valid disabled configuration can be preflighted without starting external services") {
        val root = configRoot()

        val candidate = BuilderToolsReloadPreflight.load(root)

        candidate.enabled shouldBe false
        candidate.constructionMaxContainerProbesPerTick shouldBe 512
        candidate.constructionBlocksPerCycle shouldBe 10
        candidate.constructionTickPeriod shouldBe 3L
        candidate.previewMovementPeriodTicks shouldBe 2L
        candidate.followClientLocale shouldBe false
        candidate.selectionPanelMaxSelectionDistance shouldBe 8.0
        candidate.selectionPanelSettings().sideOffset shouldBe 0.0
        candidate.selectionPanelSettings().heightOffset shouldBe 0.0
        candidate.selectionPanelSettings().suppressSelectionGlow shouldBe true
        candidate.selectionPanelSettings().obstacleMaxShift shouldBe 1.25
        candidate.bookPreviewWorldControlsEnabled shouldBe true
        candidate.bookPreviewPlaqueFollowPlayer shouldBe true
        val plain = PlainTextComponentSerializer.plainText()
        plain.serialize(candidate.messages().render("selection-panel.actions.previous-page", "ru")) shouldBe "<"
        plain.serialize(candidate.messages().render("selection-panel.actions.next-page", "ru")) shouldBe ">"
    }

    test("book world controls and plaque following are independent typed runtime overrides") {
        val root = configRoot()
        val base = Config(root, "modules/builder-tools.yml")
        base.setBoolean("preview.book-controls.enabled", false)
        base.setBoolean("preview.book-plaque.follow-player", true)
        base.saveStrict()
        BuilderToolsReloadPreflight.load(root).bookPreviewWorldControlsEnabled shouldBe false
        BuilderToolsReloadPreflight.load(root).bookPreviewPlaqueFollowPlayer shouldBe true
        val override = Config(root, "modules/builder-tools-runtime.yml")
        for (controls in listOf(false, true)) for (follow in listOf(false, true)) {
            override.setBoolean("preview.book-controls.enabled", controls)
            override.setBoolean("preview.book-plaque.follow-player", follow)
            override.saveStrict()
            val candidate = BuilderToolsReloadPreflight.load(root)
            candidate.bookPreviewWorldControlsEnabled shouldBe controls
            candidate.bookPreviewPlaqueFollowPlayer shouldBe follow
        }
        BuilderToolsConfig.mergeBundledDefaults(root)
        val merged = Config(root, "modules/builder-tools.yml")
        merged.boolean("preview.book-controls.enabled") shouldBe false
        merged.boolean("preview.book-plaque.follow-player") shouldBe true
    }

    test("book placement mode switches require a generation reload even alongside plaque appearance") {
        for (key in listOf("preview.book-controls.enabled", "preview.book-plaque.follow-player")) {
            val root = configRoot()
            val original = BuilderToolsReloadPreflight.prepare(root)
            val base = Config(root, "modules/builder-tools.yml")
            base.setBoolean(key, false)
            base.setDouble("construction.site.panel.background-opacity", .4)
            base.saveStrict()
            onlyPlaqueAppearanceChanged(original, BuilderToolsReloadPreflight.prepare(root)) shouldBe false
        }
    }

    test("book placement parents and mode booleans reject malformed base and runtime values before merge") {
        for (file in listOf("builder-tools.yml", "builder-tools-runtime.yml")) {
            for ((key, value) in listOf(
                "preview" to "broken",
                "preview.book-controls" to false,
                "preview.book-plaque" to emptyList<String>(),
                "preview.book-controls.enabled" to "legacy",
                "preview.book-plaque.follow-player" to "nearest",
            )) {
                val root = configRoot()
                val path = root.resolve("modules/$file")
                Config(root, "modules/$file").apply { setStructured(key, value); saveStrict() }
                val before = Files.readString(path)
                shouldThrowAny { BuilderToolsReloadPreflight.prepare(root) }.message.orEmpty() shouldContain key
                Files.readString(path) shouldBe before
            }
        }
    }

    test("dialogue font is an explicit validated runtime override and can be opted out") {
        val root = configRoot()
        BuilderToolsReloadPreflight.load(root).dialogDecorationFont shouldBe ""
        val base = Config(root, "modules/builder-tools.yml")
        base.setString("presentation.font", "arc:dialog_ui")
        base.saveStrict()
        BuilderToolsReloadPreflight.load(root).dialogDecorationFont shouldBe "arc:dialog_ui"
        val override = Config(root, "modules/builder-tools-runtime.yml")
        override.setString("presentation.font", "")
        override.saveStrict()
        BuilderToolsReloadPreflight.load(root).dialogDecorationFont shouldBe ""
        override.setString("presentation.font", "arc:dialog_ui")
        override.saveStrict()
        BuilderToolsReloadPreflight.load(root).dialogDecorationFont shouldBe "arc:dialog_ui"
        override.setString("presentation.font", "invalid font")
        override.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }.message.orEmpty() shouldContain "presentation.font"
        override.setInt("presentation.font", 7)
        override.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }.message.orEmpty() shouldContain "presentation.font"
    }

    test("appearance-only classification includes all other YAML values and preserves old ARGB during merge") {
        val root = configRoot()
        val original = BuilderToolsReloadPreflight.prepare(root)
        val config = Config(root, "modules/builder-tools.yml")
        config.setString("construction.site.panel.background-color", "#B21C2328")
        config.setDouble("construction.site.panel.background-opacity", .4)
        config.setBoolean("construction.site.panel.glow.enabled", true)
        config.setDouble("construction.site.panel.border-trail.speed", 3.0)
        config.saveStrict()
        val appearance = BuilderToolsReloadPreflight.prepare(root)
        onlyPlaqueAppearanceChanged(original, appearance) shouldBe true
        appearance.settings.plaqueAppearance().background.alpha shouldBe 71
        config.setInt("limits.blocks-per-tick", 8)
        config.saveStrict()
        onlyPlaqueAppearanceChanged(appearance, BuilderToolsReloadPreflight.prepare(root)) shouldBe false
        config.setInt("limits.blocks-per-tick", original.settings.blocksPerTick)
        config.saveStrict()
        val withoutUnknown = Files.readString(root.resolve("modules/builder-tools.yml"))
        config.setString("operator-unknown-key", "must-not-be-silently-applied")
        config.saveStrict()
        onlyPlaqueAppearanceChanged(appearance, BuilderToolsReloadPreflight.prepare(root)) shouldBe false
        Files.writeString(root.resolve("modules/builder-tools.yml"), withoutUnknown)
        onlyPlaqueAppearanceChanged(appearance, BuilderToolsReloadPreflight.prepare(root)) shouldBe true
        val auto = Config(root, "modules/auto-build.yml")
        auto.setInt("confirm-time", 250)
        auto.saveStrict()
        onlyPlaqueAppearanceChanged(appearance, BuilderToolsReloadPreflight.prepare(root)) shouldBe false
    }

    test("malformed appearance parents and boolean types reject before defaults can repair them") {
        for ((key, value) in listOf(
            "construction.site.panel.glow" to "broken",
            "construction.site.panel.border-trail" to emptyList<String>(),
            "construction.site.panel" to "broken",
            "construction.site.panel.glow.enabled" to "perhaps",
        )) {
            val root = configRoot()
            val config = Config(root, "modules/builder-tools.yml")
            config.setStructured(key, value)
            config.saveStrict()
            val before = Files.readString(root.resolve("modules/builder-tools.yml"))
            shouldThrowAny { BuilderToolsReloadPreflight.prepare(root) }.message.orEmpty() shouldContain key
            Files.readString(root.resolve("modules/builder-tools.yml")) shouldBe before
        }
    }

    test("duplicate domain keys cannot conceal a mixed edit from appearance-only classification") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        val original = Files.readString(path)
        val duplicated = original.replace("blocks-per-tick: 16", "blocks-per-tick: 8\n  blocks-per-tick: 16")
        check(duplicated != original)
        Files.writeString(path, duplicated)
        shouldThrowAny { BuilderToolsReloadPreflight.prepare(root) }.message.orEmpty() shouldContain "duplicate key 'blocks-per-tick'"
        Files.readString(path) shouldBe duplicated
    }

    test("reload validates the movement cadence and preserves operator overrides") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        for (invalid in listOf(0L, 21L)) {
            config.setLong("preview.movement-period-ticks", invalid)
            config.saveStrict()
            shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
                .message.orEmpty() shouldContain "preview movement period"
        }
        config.setLong("preview.movement-period-ticks", 1L)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).previewMovementPeriodTicks shouldBe 1L
        BuilderToolsConfig.mergeBundledDefaults(root)
        Config(root, "modules/builder-tools.yml").long("preview.movement-period-ticks") shouldBe 1L

        config.setString("preview.movement-period-ticks", "quickly")
        config.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
            .message.orEmpty() shouldContain "preview.movement-period-ticks"
    }

    test("panel selection distance is validated and retains a reload override") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        for (invalid in listOf(0.0, 65.0)) {
            config.setDouble("selection-panel.max-selection-distance", invalid)
            config.saveStrict()
            shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
                .message.orEmpty() shouldContain "selection distance"
        }
        config.setDouble("selection-panel.max-selection-distance", 12.0)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).selectionPanelMaxSelectionDistance shouldBe 12.0
        BuilderToolsConfig.mergeBundledDefaults(root)
        Config(root, "modules/builder-tools.yml").double("selection-panel.max-selection-distance") shouldBe 12.0
    }

    test("selection glow suppression can be disabled and retains its reload override") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        config.setBoolean("selection-panel.suppress-selection-glow", false)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).selectionPanelSettings().suppressSelectionGlow shouldBe false
        BuilderToolsConfig.mergeBundledDefaults(root)
        Config(root, "modules/builder-tools.yml").boolean("selection-panel.suppress-selection-glow") shouldBe false

        config.setString("selection-panel.suppress-selection-glow", "sometimes")
        config.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
            .message.orEmpty() shouldContain "selection-panel.suppress-selection-glow"
    }

    test("adaptive panel shift is bounded and keeps the operator override on reload") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        for (invalid in listOf(-0.1, 1.51, Double.NaN)) {
            config.setDouble("selection-panel.obstacle-max-shift", invalid)
            config.saveStrict()
            shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
        }
        config.setDouble("selection-panel.obstacle-max-shift", 0.0)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).selectionPanelSettings().obstacleMaxShift shouldBe 0.0
        BuilderToolsConfig.mergeBundledDefaults(root)
        Config(root, "modules/builder-tools.yml").double("selection-panel.obstacle-max-shift") shouldBe 0.0
    }

    test("client language can be re-enabled through validated configuration") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        config.setBoolean("locale.follow-client", true)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).followClientLocale shouldBe true
        config.setString("locale.follow-client", "automatic")
        config.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
            .message.orEmpty() shouldContain "locale.follow-client"
    }

    test("selection panel geometry is checked before replacing the runtime") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml")
        config.setDouble("selection-panel.distance", 0.0)
        config.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }

        config.setDouble("selection-panel.distance", 2.5)
        config.saveStrict()
        BuilderToolsReloadPreflight.load(root).selectionPanelSettings().distance shouldBe 2.5
        config.setString("selection-panel.distance", "nearby")
        config.saveStrict()
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
            .message.orEmpty() shouldContain "selection-panel.distance"
    }

    test("malformed YAML is rejected before Config can degrade it into default values") {
        val root = configRoot()
        Files.writeString(
            root.resolve("modules/builder-tools.yml"),
            "enabled: true\nallowed-worlds: [world\n",
        )

        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
    }

    test("semantic limit failure reports the invalid candidate without accepting enabled defaults") {
        val root = configRoot()
        val base = Config(root, "modules/builder-tools.yml").apply {
            setBoolean("enabled", true)
            setStringList("allowed-worlds", listOf("*"))
            setInt("limits.blocks-per-tick", 0)
            saveStrict()
        }

        val failure = shouldThrowAny { BuilderToolsReloadPreflight.load(root) }

        failure.message.orEmpty() shouldContain "blocks-per-tick"
        base.integer("limits.blocks-per-tick") shouldBe 0
    }

    test("valid config accepts an emoji across the YAML reader buffer boundary") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        Files.writeString(path, "#" + "x".repeat(1023) + "🛠\n" + Files.readString(path))
        BuilderToolsReloadPreflight.load(root).selectionPanelMaxSelectionDistance shouldBe 8.0
    }

    test("malformed auto-build YAML is rejected even while builder tools are disabled") {
        val root = configRoot()
        Files.writeString(root.resolve("modules/auto-build.yml"), "build-book: {editor: [}\n")

        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
    }

    test("invalid numeric scalar is rejected instead of silently using a default") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        Files.writeString(
            path,
            Files.readString(path).replace("blocks-per-tick: 16", "blocks-per-tick: \"nope\""),
        )

        val failure = shouldThrowAny { BuilderToolsReloadPreflight.load(root) }

        failure.message.orEmpty() shouldContain "limits.blocks-per-tick"
    }

    test("reload preflight strictly validates cosmetic effect settings") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        Files.writeString(
            path,
            Files.readString(path).replace("volume: 0.55", "volume: loud"),
        )

        val failure = shouldThrowAny { BuilderToolsReloadPreflight.load(root) }

        failure.message.orEmpty() shouldContain "construction.effects.sounds.volume"
    }

    test("reload preflight strictly validates construction site presentation settings") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        Files.writeString(
            path,
            Files.readString(path).replace("interaction-width: 3.0", "interaction-width: wide"),
        )

        val failure = shouldThrowAny { BuilderToolsReloadPreflight.load(root) }

        failure.message.orEmpty() shouldContain "construction.site.panel.interaction-width"
    }

    test("invalid boolean and partial duration syntax are rejected strictly") {
        val root = configRoot()
        val path = root.resolve("modules/builder-tools.yml")
        val original = Files.readString(path)
        Files.writeString(path, original.replace("enabled: false", "enabled: perhaps"))
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }.message.orEmpty() shouldContain "enabled"

        Files.writeString(path, original.replace("plan-ttl: 30s", "plan-ttl: eventually-30s"))
        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }.message.orEmpty() shouldContain "timers.plan-ttl"
    }

    test("reload publication merge-forward restores new defaults and preserves operator keys idempotently") {
        val root = configRoot()
        val config = Config(root, "modules/builder-tools.yml").apply {
            removeKey("runtime.progress-every-batches")
            removeKey("preview.movement-period-ticks")
            setString("operator-owned-note", "keep-me")
            saveStrict()
        }

        BuilderToolsConfig.mergeBundledDefaults(root) shouldBe true
        val merged = Config(root, "modules/builder-tools.yml")
        merged.integer("runtime.progress-every-batches") shouldBe 10
        merged.integer("construction.blocks-per-cycle") shouldBe 10
        merged.long("construction.tick-period-ticks") shouldBe 3L
        merged.integer("preview.max-plan-displays") shouldBe 4096
        merged.long("preview.movement-period-ticks") shouldBe 2L
        merged.double("preview.block-display-scale") shouldBe 1.0
        merged.integer("construction.effects.interval-blocks") shouldBe 4
        merged.string("construction.site.outline.material") shouldBe "ORANGE_STAINED_GLASS"
        merged.string("construction.site.panel.face") shouldBe "MAX_Z"
        merged.double("construction.site.panel.interaction-width") shouldBe 3.0
        merged.integer("construction.site.menu.slots.control") shouldBe 16
        merged.string("operator-owned-note") shouldBe "keep-me"
        BuilderToolsConfig.mergeBundledDefaults(root) shouldBe false
    }

    test("existing configs gain system-book issuance messages without replacing operator text") {
        val root = configRoot()
        Config(root, "modules/builder-tools.yml").apply {
            removeKey("locales.ru.book.system-issue")
            removeKey("locales.en.book.system-issue")
            setString("locales.ru.book.system-issue.failed", "<prefix><red>Сообщите администратору")
            setString("operator-owned-note", "keep-me")
            saveStrict()
        }

        BuilderToolsConfig.mergeBundledDefaults(root) shouldBe true
        val candidate = BuilderToolsReloadPreflight.load(root)
        val plain = PlainTextComponentSerializer.plainText()
        plain.serialize(candidate.messages().render("book.system-issue.loading", "ru")) shouldContain "Загружаем схему"
        plain.serialize(candidate.messages().render("book.system-issue.loading", "en")) shouldContain "Loading the schematic"
        plain.serialize(candidate.messages().render("book.system-issue.failed", "ru")) shouldContain "Сообщите администратору"
        Config(root, "modules/builder-tools.yml").string("operator-owned-note") shouldBe "keep-me"
        BuilderToolsConfig.mergeBundledDefaults(root) shouldBe false
    }

    test("reload preflight rejects overlapping construction menu slots") {
        val root = configRoot()
        Config(root, "modules/builder-tools.yml").apply {
            setInt("construction.site.menu.slots.control", 14)
            saveStrict()
        }

        shouldThrowAny { BuilderToolsReloadPreflight.load(root) }
            .message.orEmpty() shouldContain "menu slots"
    }

    test("preflight validates a merge-forward candidate without mutating the live YAML") {
        val root = configRoot()
        val live = Config(root, "modules/builder-tools.yml").apply {
            removeKey("locales.ru.reload.success")
            removeKey("runtime.progress-every-batches")
            saveStrict()
        }
        live.stringOrNull("locales.ru.reload.success") shouldBe null
        live.stringOrNull("runtime.progress-every-batches") shouldBe null

        val candidate = BuilderToolsReloadPreflight.load(root)

        candidate.progressEveryBatches shouldBe 10
        candidate.messages().render("reload.success", "ru-RU").toString().isNotBlank() shouldBe true
        val unchanged = Config(root, "modules/builder-tools.yml")
        unchanged.stringOrNull("locales.ru.reload.success") shouldBe null
        unchanged.stringOrNull("runtime.progress-every-batches") shouldBe null
        Files.list(root).use { entries ->
            entries.noneMatch { it.fileName.toString().startsWith(".builder-reload-") } shouldBe true
        }
    }

    test("publication merge-forwards both files and keeps operator values") {
        val root = configRoot()
        ConfigManager.clear()
        Config(root, "modules/builder-tools.yml").apply {
            removeKey("runtime.progress-every-batches")
            setString("operator-owned-note", "keep-me")
            saveStrict()
        }
        Config(root, "modules/auto-build.yml").apply {
            removeKey("build-book.player-copy.max-offset")
            setString("operator-owned-note", "keep-auto")
            saveStrict()
        }

        BuilderToolsConfigPublication.publish(BuilderToolsReloadPreflight.prepare(root))

        Config(root, "modules/builder-tools.yml").apply {
            integer("runtime.progress-every-batches") shouldBe 10
            string("operator-owned-note") shouldBe "keep-me"
        }
        Config(root, "modules/auto-build.yml").apply {
            integer("build-book.player-copy.max-offset") shouldBe 16
            string("operator-owned-note") shouldBe "keep-auto"
        }
        ConfigManager.clear()
    }

    test("publication rollback restores exact operator bytes without mutating the prepared generation") {
        val root = configRoot()
        val builderPath = root.resolve("modules/builder-tools.yml")
        val autoBuildPath = root.resolve("modules/auto-build.yml")
        Config(root, "modules/builder-tools.yml").apply {
            removeKey("runtime.progress-every-batches")
            setString("operator-owned-note", "before publication")
            saveStrict()
        }
        Config(root, "modules/auto-build.yml").apply {
            removeKey("build-book.player-copy.max-offset")
            saveStrict()
        }
        val builderBytes = Files.readAllBytes(builderPath)
        val autoBuildBytes = Files.readAllBytes(autoBuildPath)
        val prepared = BuilderToolsReloadPreflight.prepare(root)
        val previousMessages = prepared.settings.messages().render("reload.success", "ru")

        val rollback = BuilderToolsConfigPublication.publish(prepared)
        Config(root, "modules/builder-tools.yml").integer("runtime.progress-every-batches") shouldBe 10
        rollback()

        Files.readAllBytes(builderPath).contentEquals(builderBytes) shouldBe true
        Files.readAllBytes(autoBuildPath).contentEquals(autoBuildBytes) shouldBe true
        prepared.settings.progressEveryBatches shouldBe 10
        prepared.settings.messages().render("reload.success", "ru") shouldBe previousMessages
    }


    test("publication rejects edits made while asynchronous preparation was in flight") {
        val root = configRoot()
        val prepared = BuilderToolsReloadPreflight.prepare(root)
        val path = root.resolve("modules/builder-tools.yml")
        Config(root, "modules/builder-tools.yml").apply {
            setString("operator-owned-note", "newer edit")
            saveStrict()
        }
        val editedBytes = Files.readAllBytes(path)

        val failure = shouldThrowAny { BuilderToolsConfigPublication.publish(prepared) }

        failure.message.orEmpty() shouldContain "changed during preparation"
        Files.readAllBytes(path).contentEquals(editedBytes) shouldBe true
    }

    test("the captured catalogue may cross three MiB and still receives structural and count validation") {
        val root = configRoot()
        Config(root, "modules/builder-tools.yml").apply {
            setBoolean("enabled", true)
            setStringList("allowed-worlds", listOf("world"))
            saveStrict()
        }
        val books = root.resolve("modules/system-build-books.yml")
        // Cross the scanner limit without retaining fifteen thousand YAML nodes in the test.
        val padding = "# " + "x".repeat(3 * 1024 * 1024) + "\n"
        val entry = "books:\n  - building-id: cabin\n    title: Дом\n    player-enabled: true\n    block-count: 5182\n"
        Files.writeString(books, padding + entry)
        val loaded = checkNotNull(BuilderToolsReloadPreflight.prepare(root).systemBooks)
        loaded.resolve(ru.arc.autobuild.BuildBookData("cabin", "Дом"))?.blockCount shouldBe 5182
        Files.writeString(books, padding + entry + "    block-count: 1\n")
        shouldThrowAny { BuilderToolsReloadPreflight.prepare(root) }.message.orEmpty() shouldContain "duplicate key"
        Files.writeString(books, entry.replace("5182", "-1"))
        shouldThrowAny { BuilderToolsReloadPreflight.prepare(root) }.message.orEmpty() shouldContain "block count"
    }

    test("transient edits cannot change the validated catalog or publish uncaptured defaults") {
        val root = configRoot()
        val builder = root.resolve("modules/builder-tools.yml")
        val books = root.resolve("modules/system-build-books.yml")
        Config(root, "modules/builder-tools.yml").apply {
            removeKey("runtime.progress-every-batches")
            saveStrict()
        }
        val original = Files.readAllBytes(builder)
        val catalog = Files.readAllBytes(books)
        val prepared = BuilderToolsReloadPreflight.prepare(root) {
            Files.writeString(builder, "enabled: true\n")
            Files.writeString(books, "[invalid catalog]\n")
        }
        prepared.settings.enabled shouldBe false
        Files.write(builder, original)
        Files.write(books, catalog)

        val rollback = BuilderToolsConfigPublication.publish(prepared)
        Config(root, "modules/builder-tools.yml").intOrNull("runtime.progress-every-batches") shouldBe 10
        rollback()
        Files.readAllBytes(builder).contentEquals(original) shouldBe true
    }

})
