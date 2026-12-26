package ru.arc.autobuild

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.buildertools.BuilderCurrencyPresentation
import ru.arc.buildertools.BuilderMoney
import ru.arc.buildertools.BuilderToolsConfiguration
import ru.arc.config.Config
import ru.arc.config.TagResolverBuilder
import ru.arc.util.TextUtil.strip

/** A single tooltip for the physical book. Tags apply only to authored controls, never to a player's title. */
internal object BuildBookLore {
    private const val MATERIAL_ROWS = 6
    private val plain = PlainTextComponentSerializer.plainText()
    private val blank = Component.empty().decoration(TextDecoration.ITALIC, false)
    private val right = control("rmb", "ПКМ", '\uE53C')
    private val shift = control("shift", "Shift", '\uE53D')

    val keys = setOf(
        "details.volume", "details.choices", "details.author", "details.draft", "details.pending",
        "details.price", "details.included", "details.required", "details.heading", "details.row", "details.more",
        "controls.place", "controls.move", "controls.menu", "controls.edit", "controls.choose",
        "tips.draft", "tips.ready", "tips.selector", "tips.copy", "tips.pending",
        "block-unit.one", "block-unit.few", "block-unit.many",
    ).map { "build-book.$it" }

    private fun control(key: String, fallback: String, code: Char): Component {
        val icon = Component.text(code, NamedTextColor.WHITE)
            .font(Style.DEFAULT_FONT)
            .decoration(TextDecoration.BOLD, false)
            .decoration(TextDecoration.ITALIC, false)
        return Component.translatable("arc.ui.control.$key", fallback, icon)
    }

    private fun Config.line(key: String, tags: TagResolverBuilder.() -> Unit = {}): Component =
        checkNotNull(strip(componentOrNull("build-book.$key", tags))) { "Missing book text: $key" }

    fun validate(config: Config) {
        val template = checkNotNull(config.stringOrNull("build-book.details.volume"))
        require(template.indexOf("<blocks>") > 0 && "<block_unit>" in template) {
            "The build-book volume needs a label, count and unit"
        }
        for (action in listOf("place", "move", "menu", "edit", "choose")) {
            val control = checkNotNull(config.stringOrNull("build-book.controls.$action"))
            require("<rmb>" in control && (action in setOf("place", "move", "menu") || "<shift>" in control)) {
                "Missing build-book control for $action"
            }
        }
    }

    fun volume(config: Config, blocks: Int): Component {
        val form = when {
            blocks % 100 in 11..14 -> "many"
            blocks % 10 == 1 -> "one"
            blocks % 10 in 2..4 -> "few"
            else -> "many"
        }
        return config.line("details.volume") {
            tag("blocks", blocks)
            tag("block_unit", Component.text(checkNotNull(config.stringOrNull("build-book.block-unit.$form"))))
        }
    }

    private val worldControls: Boolean
        get() = BuilderToolsConfiguration.current().settings.bookPreviewWorldControlsEnabled

    fun placement(config: Config, inWorld: Boolean = worldControls): Component =
        config.line(if (inWorld) "controls.move" else "controls.menu") { tag("rmb", right) }

    fun obsoletePlacement(config: Config, lines: List<Component>): Int {
        val alternate = plain.serialize(placement(config, !worldControls))
        return lines.indexOfFirst { plain.serialize(it) == alternate }
    }

    fun render(config: Config, data: BuildBookData): List<Component> = buildList {
        val count = requireNotNull(data.blockCount) { "A build book needs a verified block count" }
        val selector = data.selectableBuildingIds.isNotEmpty()
        add(blank)
        if (data.deliveryPending) add(config.line("details.pending"))
        if (data.draft) add(config.line("details.draft"))
        add(volume(config, count))
        if (selector) add(config.line("details.choices") { tag("count", data.selectableBuildingIds.size) })
        if (data.playerCreated) data.creatorName?.let { author ->
            add(config.line("details.author") { tag("creator", Component.text(author)) })
        }
        if (data.deliveryPending) {
            add(blank)
            add(config.line("tips.pending"))
            return@buildList
        }
        if (data.registered) {
            val price = BuilderMoney.decimal(checkNotNull(data.issuePriceMinor)).toPlainString()
            add(config.line("details.price") {
                tag("price", BuilderCurrencyPresentation.amountWithCoin(Component.text(price)))
            })
        }
        when {
            data.draft -> Unit
            !data.playerCreated && data.systemMaterialsIncluded != true -> add(config.line("details.required"))
            data.playerMaterials.isEmpty() -> add(config.line("details.included"))
            else -> {
                add(blank)
                add(config.line("details.heading"))
                data.playerMaterials.take(MATERIAL_ROWS).forEach { requirement ->
                    add(config.line("details.row") {
                        tag("amount", requirement.amount)
                        tag("material", Component.translatable(requirement.material.translationKey()))
                    })
                }
                val more = data.playerMaterials.size - MATERIAL_ROWS
                if (more > 0) add(config.line("details.more") { tag("count", more) })
            }
        }

        add(blank)
        add(config.line("controls.place") { tag("rmb", right) })
        add(placement(config))
        add(config.line(if (selector) "controls.choose" else "controls.edit") {
            tag("shift", shift)
            tag("rmb", right)
        })
        add(blank)
        if (data.registered) add(config.line("tips.copy"))
        add(config.line(when {
            data.draft -> "tips.draft"
            selector -> "tips.selector"
            else -> "tips.ready"
        }))
    }

    fun updatePolicy(lines: MutableList<Component>, config: Config, included: Boolean) {
        val paid = config.line("details.included")
        val required = config.line("details.required")
        val before = plain.serialize(if (included) required else paid)
        val row = lines.indexOfFirst { plain.serialize(it) == before }
        if (row >= 0) lines[row] = if (included) paid else required
    }

    /** Match only the old, publisher-owned paragraph. Keep any unrelated prefix or suffix. */
    fun legacyRange(lines: List<Component>): IntRange? {
        if (lines.size < 12) return null
        val text = lines.map(plain::serialize)
        val footer = text.indexOf("Управление")
        if (footer < 8 || text.getOrNull(footer + 1) != "ПКМ по блоку — поставить или переставить предпросмотр" ||
            text.getOrNull(footer + 2) !in setOf(
                "ПКМ в воздух — подготовить план строительства",
                "ПКМ по светящейся голограмме — открыть единое меню",
            ) ||
            text.getOrNull(footer + 3) != "Shift+ПКМ — открыть настройки") return null
        val volume = text.indexOfFirst { it.startsWith("Объём: ") }
        if (volume !in 2 until footer || text[volume - 1].isNotBlank() ||
            !text[volume + 1].startsWith("Автор: ")) return null
        return volume - 2..footer + 3
    }
}
