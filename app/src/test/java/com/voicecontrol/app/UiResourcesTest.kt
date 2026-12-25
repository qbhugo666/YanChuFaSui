package com.voicecontrol.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** 直接读取应用资源，防止重新排版时丢失语音入口、动错服务控件类型或削弱对比度。 */
class UiResourcesTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    @Test fun builtInCapsuleMessagesKeepInstructionsSeparateAndUseNamedActions() {
        val src = res.resolve("../java/com/voicecontrol/app")
        val literal = Regex("""(?:updateBar|warnBar|setBarStatus|showBar|assistantMessage)\("([^"]*)"""")
        for (file in src.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            for (match in literal.findAll(file.readText())) {
                val copy = match.groupValues[1]
                assertTrue("${file.name} $copy", '，' !in copy && ',' !in copy && "· 已执行" !in copy)
            }
        }
        val t = SessionTiming(0L, emptyList())
        val messages = SliderControl.Result.values().flatMap { listOf(it.feedback(true), it.feedback(false)) } +
            listOf(FeedbackText.NO_REPEAT, FeedbackText.SOURCE_NOT_FOUND, FeedbackText.SMALLEST_CELL,
                FeedbackText.GRID_EXAMPLE, FeedbackText.RECORDING_FULL, t.reminder(true), t.reminder(false))
        for (copy in messages) assertTrue(copy, '，' !in copy && ',' !in copy && copy.lines().size <= 2)
        assertTrue(t.reminder(true).contains("聆听即将结束\n"))
    }

    @Test fun appOwnedMessagesDoNotUseEmojiAsStatusMarkers() {
        val source = res.resolve("../..").canonicalFile
        for (variant in listOf("main", "debug", "release")) {
            for (file in source.resolve(variant).walkTopDown().filter {
                it.isFile && (it.extension == "kt" || it.extension == "xml")
            }) {
                val content = file.readText()
                assertTrue("请使用文字表达状态 $file", FeedbackText.plain(content) == content.trim())
            }
        }
    }

    private fun nodes(path: String, name: String = "*"): List<Element> {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val elements = builder.parse(res.resolve("$path.xml")).getElementsByTagName(name)
        return (0 until elements.length).map { elements.item(it) as Element }
    }

    private fun controls(page: String) = nodes("layout/$page")
        .filter { it.hasAttribute("android:id") }
        .groupBy { it.getAttribute("android:id").substringAfter('/') }
        .mapValues { (_, views) -> views.single() }

    @Test fun mainAndSettingsKeepAllNavigationAndSessionActions() {
        val home = controls("activity_main")
        for (id in listOf("hero_idle", "hero_status", "btn_end_session", "btn_settings", "row_usage",
            "row_commands", "tv_support", "tv_about")) {
            assertTrue(id, id in home)
        }
        val settings = controls("activity_settings")
        for (id in listOf("row_shortcuts", "row_custom_say", "row_custom_vocab", "card_session_time",
            "card_appearance", "card_feedback", "card_service", "row_config_export", "row_config_import",
            "row_about", "row_contact", "row_coffee")) assertTrue(id, id in settings)
        assertEquals("Switch", settings.getValue("sw_vibrate").tagName)
        assertEquals("SeekBar", settings.getValue("seek_sensitivity").tagName)
        assertEquals("com.voicecontrol.app.LogoCircleView", home.getValue("logo_idle").tagName)
    }

    @Test fun homeKeepsOneSessionControlAndNoDuplicateVoiceIndicators() {
        val home = controls("activity_main")
        assertTrue("快捷操作保留在设置中", "home_shortcuts" !in home)
        assertTrue(nodes("layout/activity_main").none {
            it.tagName.endsWith("WaveView") || it.getAttribute("android:text") == "请说出指令"
        })
        assertEquals("com.voicecontrol.app.SettingsGear", home.getValue("btn_settings").tagName)
        val idle = home.getValue("hero_idle")
        val active = home.getValue("hero_status")
        assertEquals(idle.parentNode, active.parentNode)
        val card = active.parentNode.parentNode as Element
        assertEquals("true", card.getAttribute("app:neuTactile"))
        assertEquals("true", idle.getAttribute("android:clickable"))
        for (view in listOf(card, active)) {
            assertTrue("按压空白处不能直接结束会话", view.getAttribute("android:clickable") != "true")
        }
        val end = home.getValue("btn_end_session")
        assertEquals(active, end.parentNode)
        assertEquals("com.voicecontrol.app.NeuButton", end.tagName)
        assertEquals("结束", end.getAttribute("android:text"))
        assertEquals("com.voicecontrol.app.LogoCircleView", controls("activity_about").getValue("about_logo").tagName)
    }

    @Test fun homeLinksStayInOneVerticalGroupWithFullWidthTargets() {
        val home = controls("activity_main")
        val first = home.getValue("row_commands")
        val second = home.getValue("row_usage")
        val group = first.parentNode as Element
        assertEquals(group, second.parentNode)
        assertEquals("com.voicecontrol.app.NeuCardView", group.tagName)
        assertEquals("@style/PanelGroup", group.getAttribute("style"))
        assertEquals("SurfaceGroup", styles.getValue("PanelGroup").getAttribute("parent"))
        assertEquals("vertical", attr(group, "android:orientation"))
        assertEquals("match_parent", attr(group, "android:layout_width"))
        for (row in listOf(first, second)) {
            assertEquals("@style/ActiveRow", row.getAttribute("style"))
            assertTrue(row.getAttribute("android:minHeight").removeSuffix("dp").toInt() >= 48)
        }
    }

    @Test fun panelActionsUseTheirOwnShapeWithoutUnboundedRipples() {
        for ((page, id) in listOf("help" to "help", "dark_mode" to "dark", "contact" to "contact", "support" to "support")) {
            val done = controls("dialog_$page").getValue("btn_${id}_done")
            assertEquals("com.voicecontrol.app.NeuButton", done.tagName)
            assertEquals("@style/ReliefDone", done.getAttribute("style"))
        }
        val styles = nodes("values/ui", "style")
        assertTrue(styles.none { it.textContent.contains("selectableItemBackgroundBorderless") })
    }

    @Test fun footerMovesWithinFreeSpaceWithoutResizingTheSessionCard() {
        val home = controls("activity_main")
        val spacers = nodes("layout/activity_main", "Space")
        val weights = spacers.map { attr(it, "android:layout_weight").toDouble() }
        val card = home.getValue("hero_idle").parentNode.parentNode as Element
        assertEquals(3, weights.size)
        assertTrue(spacers.all { attr(it, "android:layout_height") == "0dp" })
        assertEquals(0.05, weights.first(), 0.001)
        assertEquals(0.20, attr(card, "android:layout_weight").toDouble(), 0.001)
        assertEquals(0.75, weights[1] + weights[2], 0.001)
        assertTrue(weights.last() in 0.05..0.10)
        assertEquals("true", attr(home.getValue("main_scroll"), "android:fillViewport"))
        for (id in listOf("tv_about", "tv_support")) {
            assertTrue(attr(home.getValue(id), "android:minHeight").removeSuffix("dp").toInt() >= 48)
        }
        val commandIcon = home.getValue("row_commands").getElementsByTagName("ImageView").item(0) as Element
        assertEquals("@drawable/ic_lucide_book_open", attr(commandIcon, "android:src"))
    }

    @Test fun onlyTheHomeSessionCardUsesTheRaisedSurface() {
        val files = listOf("activity_main", "activity_settings", "activity_about",
            "item_usage", "item_personal", "shortcut_section")
        for (file in files) {
            val cards = nodes("layout/$file", "com.voicecontrol.app.NeuCardView")
            assertTrue(file, cards.isNotEmpty())
            val (raised, panels) = cards.partition { it.getAttribute("app:neuTactile") == "true" }
            assertEquals(file, if (file == "activity_main") 1 else 0, raised.size)
            for (card in panels) {
                assertEquals(file, "19dp", attr(card, "neuCornerRadius"))
                assertTrue(file, attr(card, "android:elevation").isEmpty())
            }
        }
        assertEquals("@color/panel_face", nodes("drawable/bg_dialog", "solid").single().getAttribute("android:color"))
    }

    @Test fun aboutRetainsEveryChapterAndMatchesTheSettingsLinks() {
        val about = controls("activity_about")
        val settings = controls("activity_settings")
        val text = nodes("values/about", "string").associate { it.getAttribute("name") to it.textContent }
        val titles = nodes("layout/activity_about", "TextView")
            .filter { it.getAttribute("style") == "@style/PanelHeading" }
            .map { text.getValue(it.getAttribute("android:text").substringAfter('/')).substringAfter(" · ") }
        assertEquals(listOf("项目背景", "关于命名", "核心特性", "安全设计", "项目愿景", "支持"), titles)
        for (id in listOf("row_contact", "row_coffee")) {
            val row = about.getValue(id)
            assertEquals("@style/SupportLinks", (row.parentNode as Element).getAttribute("style"))
            for (key in listOf("android:text", "android:drawableEnd", "android:minHeight", "android:clickable")) {
                assertEquals(id, attr(settings.getValue(id), key), attr(row, key))
            }
        }
        assertEquals("TextView", about.getValue("tv_version").tagName)
        for (page in listOf("activity_about", "activity_settings", "activity_shortcuts")) {
            assertEquals("0", attr(controls(page).getValue("scroll_edge"), "android:alpha"))
        }
    }

    @Test fun headingNavigationKeepsTheSameTypographyOnOlderAndroid() {
        val newer = nodes("values-v28/ui", "style").associateBy { it.getAttribute("name") }
        for (name in listOf("PanelHeading", "AboutTopic")) {
            val base = styles.getValue(name).getAttribute("parent")
            assertTrue(base in styles)
            assertEquals(base, newer.getValue(name).getAttribute("parent"))
            assertEquals("android:accessibilityHeading",
                (newer.getValue(name).getElementsByTagName("item").item(0) as Element).getAttribute("name"))
        }
        assertTrue(nodes("values/ui", "item").none { it.getAttribute("name") == "android:accessibilityHeading" })
    }

    @Test fun homeKeepsEndKeyReachableAndMenuIconsDecorative() {
        val home = controls("activity_main")
        val end = home.getValue("btn_end_session")
        assertEquals("@color/end_ink", attr(end, "android:textColor"))
        assertEquals("@drawable/session_end_key", attr(end, "android:background"))
        assertEquals("true", attr(end, "android:clickable"))
        assertEquals("true", attr(end, "android:focusable"))
        val height = attr(end, "android:minHeight").removeSuffix("dp").toInt()
        val bg = nodes("drawable/session_end_key", "inset").single()
        val padding = listOf("Top", "Bottom").sumOf { bg.getAttribute("android:inset$it").removeSuffix("dp").toInt() }
        assertTrue(height >= 64 && height - padding >= 48)
        val icons = nodes("layout/activity_main").filter { it.getAttribute("style") == "@style/HomeIcon" }
        assertEquals(2, icons.size)
        for (icon in icons) {
            assertEquals("no", attr(icon, "android:importantForAccessibility"))
            assertTrue(attr(icon, "android:background").isEmpty())
            val path = attr(icon, "android:src").removePrefix("@")
            assertTrue(nodes(path, "path").all { it.getAttribute("android:strokeColor") == "@color/home_icon" })
        }
    }

    @Test fun aboutAndSupportAreEqualTextRowsAndStillHaveFullTargets() {
        val settings = controls("activity_settings")
        val rows = listOf("row_about", "row_contact", "row_coffee").map { settings.getValue(it) }
        val group = rows.first().parentNode as Element
        assertEquals("LinearLayout", group.tagName)
        assertEquals(0, group.getElementsByTagName("ImageView").length)
        for (row in rows) {
            assertEquals(group, row.parentNode)
            assertEquals("TextView", row.tagName)
            assertEquals("true", attr(row, "android:clickable"))
            assertTrue(attr(row, "android:drawableStart").isEmpty())
            assertEquals("16sp", attr(row, "android:textSize"))
            assertEquals("56dp", attr(row, "android:minHeight"))
        }
    }

    @Test fun settingsHintsExplainDifferentActionsAndKeepGuidanceOptional() {
        val settings = controls("activity_settings")
        fun hint(row: String) = (settings.getValue(row).getElementsByTagName("TextView").item(1) as Element)
            .getAttribute("android:text")
        assertTrue(hint("row_shortcuts").contains("步骤"))
        assertTrue(hint("row_custom_say").contains("退一步"))
        assertEquals("返回", CustomBindings.ACTION_LABELS["go_back"])
        assertEquals("gone", attr(settings.getValue("sens_guide"), "android:visibility"))
        val help = settings.getValue("btn_sens_help")
        assertTrue(attr(help, "android:minHeight").removeSuffix("dp").toInt() >= 48)
        assertEquals("怎么调", attr(help, "android:text"))
        for (row in nodes("layout/activity_settings", "com.voicecontrol.app.SettingLine")) {
            val children = (0 until row.childNodes.length).mapNotNull { row.childNodes.item(it) as? Element }
            assertEquals(2, children.size)
            assertTrue(children.all { it.tagName == "TextView" || it.tagName == "Button" })
        }
    }

    private val styles by lazy { nodes("values/ui", "style").associateBy { it.getAttribute("name") } }
    private fun attr(view: Element, name: String): String {
        if (view.hasAttribute(name)) return view.getAttribute(name)
        var key = view.getAttribute("style").substringAfter('/')
        while (key.isNotEmpty()) {
            val style = styles.getValue(key)
            val entries = style.getElementsByTagName("item")
            for (i in 0 until entries.length) {
                val item = entries.item(i) as Element
                if (item.getAttribute("name") == name) return item.textContent
            }
            key = style.getAttribute("parent")
        }
        return ""
    }

    @Test fun numberIsLegibleAndSliderKeepsItsFullTouchArea() {
        val settings = controls("activity_settings")
        val level = settings.getValue("tv_sens_value")
        val size = attr(level, "android:textSize").removeSuffix("sp").toInt()
        val text = attr(settings.getValue("tv_session_time"), "android:textSize").removeSuffix("sp").toInt()
        assertTrue(size in (text + 1)..18 && text >= 15)
        for (v in listOf(1, 8, 9, 10)) assertEquals(v.toString(), sensitivityLabel(v))
        assertEquals("tnum", attr(level, "android:fontFeatureSettings"))
        assertTrue(attr(settings.getValue("seek_sensitivity"), "android:layout_height").removeSuffix("dp").toInt() >= 48)
        assertEquals("@null", attr(controls("activity_main").getValue("btn_settings"), "android:stateListAnimator"))
    }

    @Test fun pageEdgesIncludeTheActualShadowInsets() {
        val dimensions = nodes("values/ui", "dimen").associate { it.getAttribute("name") to it.textContent }
        fun dp(value: String) = (dimensions[value.removePrefix("@dimen/")] ?: value).removeSuffix("dp").toInt()
        val edge = dp("@dimen/page_edge")
        for (page in listOf("main", "settings", "about", "usage", "vocab", "binding", "shortcuts")) {
            val container = nodes("layout/activity_$page").first { it.getAttribute("android:paddingStart").endsWith("_gutter") }
            val file = when (page) {
                "usage" -> "item_usage"
                "binding", "vocab" -> "item_personal"
                "shortcuts" -> "shortcut_section"
                else -> "activity_$page"
            }
            val card = nodes("layout/$file", "com.voicecontrol.app.NeuCardView").first()
            fun shadow(name: String) = dp(card.getAttribute("app:$name").ifEmpty { attr(card, name) })
            val inset = shadow("neuBlur") + shadow("neuOffset") + 1
            for (side in listOf("Start", "End")) {
                assertEquals(page, edge, dp(attr(container, "android:padding$side")) + inset)
            }
        }
    }

    @Test fun pageNavigationHasNamedFingerSizedTargets() {
        for (name in listOf("main", "settings", "shortcuts", "usage", "vocab", "binding", "about")) {
            val home = name == "main"
            val button = controls("activity_$name").getValue(if (home) "btn_settings" else "btn_back")
            assertEquals(if (home) "设置" else "返回", attr(button, "android:contentDescription"))
            for (axis in listOf("width", "height")) {
                assertTrue(name, attr(button, "android:layout_$axis").removeSuffix("dp").toInt() >= 48)
            }
        }
    }

    @Test fun listsAndGuideHaveCompatibleRecycledContainers() {
        for (page in listOf("usage", "vocab", "binding")) {
            val ids = controls("activity_$page")
            assertEquals("ListView", ids.getValue("${page}_container").tagName)
            assertTrue(ids.containsKey("list_empty"))
        }
        assertEquals("ListView", controls("dialog_help").getValue("help_scroll").tagName)
        assertEquals("LinearLayout", controls("dialog_help").getValue("help_topics").tagName)
        val row = controls("item_usage")
        for (name in listOf("time", "status", "result", "heard", "review", "intent")) {
            assertEquals("TextView", row.getValue("usage_$name").tagName)
        }
    }

    @Test fun bodyHintsAndButtonsHaveReadableContrastInBothThemes() {
        fun luminance(hex: String): Double {
            val rgb = hex.drop(1).chunked(2).map {
                val v = it.toInt(16) / 255.0
                if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            }
            return .2126 * rgb[0] + .7152 * rgb[1] + .0722 * rgb[2]
        }
        fun palette(folder: String) = nodes("$folder/colors", "color")
            .associate { it.getAttribute("name") to it.textContent }
        val day = palette("values") + ("white" to "#FFFFFF")
        for (theme in listOf(day, day + palette("values-night"))) {
            fun check(foreground: String, background: String) {
                val a = luminance(theme.getValue(foreground))
                val b = luminance(theme.getValue(background))
                val ratio = (max(a, b) + .05) / (min(a, b) + .05)
                assertTrue("$foreground on $background = $ratio", ratio >= 4.5)
            }
            for (fg in listOf("text_primary", "text_body", "text_secondary", "text_footer", "session_tint_text")) {
                check(fg, "page_bg")
                check(fg, "neu_bg")
            }
            check("session_tint_text", "session_tint_surface")
            check("usage_missed_ink", "usage_missed_surface")
            check("usage_failed_ink", "usage_failed_surface")
            check("shortcut_discard_text", "shortcut_discard_surface")
            check("shortcut_discard_text", "neu_bg")
            check("white", "button_blue")
            for (fg in listOf("text_primary", "text_body", "text_secondary", "panel_note",
                "session_tint_text", "home_icon", "shortcut_discard_text")) {
                check(fg, "panel_face")
            }
            for (bg in listOf("end_top", "end_bottom", "neu_groove")) check("end_ink", bg)
        }
    }
}
