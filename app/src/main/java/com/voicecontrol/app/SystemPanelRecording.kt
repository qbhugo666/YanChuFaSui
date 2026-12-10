package com.voicecontrol.app

import com.voicecontrol.app.ShortcutStep.SystemAction

/** A missing window tree during an animation is not proof that an open panel closed. */
internal sealed class PanelScene {
    object Unknown : PanelScene()
    object Closed : PanelScene()
    data class Open(val action: SystemAction, val windowId: Int) : PanelScene()
}

internal object SystemPanelLayout {
    fun systemOwner(owner: String?) = owner == "com.android.systemui" ||
        owner == "miui.systemui.plugin" || owner == "com.miui.systemui.plugin"

    fun coversScreen(left: Int, top: Int, right: Int, bottom: Int, w: Int, h: Int): Boolean =
        w > 0 && h > 0 && left <= w * .17 && right >= w * .83 && top <= h * .16 && bottom >= h * .64

    private val controlTitles = setOf("控制中心", "快捷设置", "快速设置", "control center", "control centre", "controlcenter", "quick settings")
    private val notificationTitles = setOf("通知", "通知中心", "通知栏", "通知面板", "notifications", "notification center",
        "notification centre", "notification panel")
    fun title(text: CharSequence?): SystemAction? = when (text?.toString()?.trim()?.lowercase()) {
        in controlTitles -> SystemAction.CONTROLS
        in notificationTitles -> SystemAction.NOTIFICATIONS
        else -> null
    }

    fun transient(name: String): Boolean {
        val key = name.lowercase().replace("_", "").replace(" ", "")
        return "headsup" in key || "volumedialog" in key || "volumepanel" in key ||
            "volumeoverlay" in key || "toast" in key || "notificationbanner" in key ||
            "keyguardbouncer" in key || "biometricprompt" in key || "音量弹窗" in key
    }

    fun notificationRow(id: String, cls: String) = id == "expandable_notification_row" ||
        id == "status_bar_latest_event_content" || id == "notification_children_container" ||
        id == "notification_content" || cls.endsWith("ExpandableNotificationRow") ||
        cls.endsWith("NotificationContentView")

    // The tree callback is reached only for a trusted, non-transient system surface.
    fun windowScene(owner: String?, systemWindow: Boolean, windowId: Int, focused: Boolean,
                    cls: String, rootId: String, recognize: () -> SystemAction?): PanelScene? {
        if (owner.isNullOrEmpty()) return PanelScene.Unknown
        if (owner != "com.android.systemui" && !(systemWindow && systemOwner(owner)))
            return if (systemWindow) null else PanelScene.Closed
        if (transient(cls) || transient(rootId)) return null
        return recognize()?.let { PanelScene.Open(it, windowId) } ?: if (focused) PanelScene.Unknown else null
    }

    fun possibleEdgePull(from: TracePoint, to: TracePoint, height: Int, edge: Int, slop: Int): Boolean =
        height > 1 && from.y * (height - 1) <= edge && (to.y - from.y) * (height - 1) > slop

    fun shadeScroller(id: String, cls: String) = id == "notification_stack_scroller" ||
        id == "notification_stack_scroll_layout" || id == "notification_scroller" ||
        id == "qs_pager" || id == "qs_tile_layout" || cls.endsWith("NotificationStackScrollLayout") ||
        cls.endsWith("PagedTileLayout")
}

/** Facts about visible SystemUI chrome. A shared NotificationShade host may also be a heads-up banner. */
internal class SystemPanelEvidence(windowTitle: CharSequence?) {
    private val sharedShade = windowTitle?.toString()?.trim()?.lowercase() in sharedTitles
    private var namedControl = false
    private var namedNotifications = false
    private var controlBody = false
    private var expandedMainPanel = false
    private var controlCenterHeader = false
    private var adjustableSlider = false
    private var switches = 0
    private var qsBody = false
    private var notificationBody = false
    private var notificationChrome = false
    private var lowerCards = 0
    private var emptyMessage = false
    private var drawerHeader = false
    private var banner = false
    private var header = false
    private var brightness = false
    private var volume = false
    private var tiles = 0
    private var lowerTile = false
    private var namedTiles = 0
    private var lowerNamedTile = false

    init { pane(SystemPanelLayout.title(windowTitle)) }

    fun pane(action: SystemAction?) {
        if (action == SystemAction.CONTROLS) namedControl = true
        if (action == SystemAction.NOTIFICATIONS) namedNotifications = true
    }

    fun headsUp() { banner = true }

    fun notificationCard(top: Double, bottom: Double) {
        if (top >= .18 && (top + bottom) / 2 >= .38) lowerCards++
    }

    fun emptyLabel(text: CharSequence?, center: Double) {
        if (center >= .30 && text?.toString()?.trim()?.lowercase() in emptyLabels) emptyMessage = true
    }

    fun control(label: CharSequence?, slider: Boolean, centerY: Double) {
        val name = label?.take(56)?.toString()?.substringBefore('，')?.substringBefore(',')?.trim()?.lowercase() ?: return
        if (slider && (name.startsWith("亮度") || name.startsWith("brightness"))) brightness = true
        if (slider && (name.startsWith("音量") || name.startsWith("volume"))) volume = true
        val tile = when (name) {
            "wlan", "wi-fi", "wifi", "无线网络", "互联网", "internet" -> 1
            "蓝牙", "bluetooth" -> 2
            "飞行模式", "airplane mode" -> 4
            "移动数据", "移动网络", "mobile data" -> 8
            "手电筒", "flashlight", "torch" -> 16
            else -> return
        }
        namedTiles = namedTiles or tile
        if (centerY >= .35) lowerNamedTile = true
    }

    fun node(id: String, cls: String, top: Double, bottom: Double, adjustable: Boolean = cls.endsWith("SeekBar")) {
        val tall = bottom - top >= .28 && bottom >= .50
        if (tall && (id == "main_panel_container" || id == "main_panel")) expandedMainPanel = true
        if (id == "normal_control_center_status_bar" || id == "control_center_status_bar") controlCenterHeader = true
        if (adjustable) adjustableSlider = true
        if (cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("ToggleButton")) switches++
        if (tall && (id == "control_center" || id.startsWith("control_center_panel") ||
                id == "control_center_container" || id == "control_center_content" ||
                id == "control_center_window" || cls.endsWith("ControlCenterPanelView") ||
                cls.endsWith("ControlCenterWindowView"))) controlBody = true
        if (tall && (id in qsPanels || cls.endsWith("QSPanel") || cls.endsWith("PagedTileLayout"))) qsBody = true
        if (tall && (id in notificationPanels || cls.endsWith("NotificationStackScrollLayout"))) notificationBody = true
        if (id == "notification_panel_header" || id == "notification_shade_header" ||
            id == "notification_panel_clock" || id == "notification_panel_header_container") drawerHeader = true
        if (id in shadeHeaders || cls.endsWith("QuickStatusBarHeader")) header = true
        if (bottom >= .30 && (id in notificationChromeIds || cls.endsWith("EmptyShadeView") || cls.endsWith("NotificationShelf")))
            notificationChrome = true
        if ("brightness" in id || cls.endsWith("BrightnessSliderView")) brightness = true
        if (id == "volume_slider" || id == "volume_bar" || id == "volume_seekbar") volume = true
        if (id in tileIds || cls.endsWith("QSTileView") || cls.endsWith("QSTileViewImpl")) {
            tiles++
            if ((top + bottom) / 2 >= .35) lowerTile = true
        }
    }

    fun action(focused: Boolean): SystemAction? {
        val tileGrid = tiles >= 2 && lowerTile || Integer.bitCount(namedTiles) >= 2 && lowerNamedTile
        val controls = controlBody && (brightness || tileGrid || (qsBody && volume)) ||
            namedControl && (tileGrid || brightness && (!notificationBody || volume)) ||
            qsBody && tileGrid && (brightness || !notificationBody)
        if (controls) return SystemAction.CONTROLS
        if (banner) return null
        if (notificationBody && (notificationChrome || namedNotifications || drawerHeader || header && focused ||
                lowerCards >= 2 || emptyMessage))
            return SystemAction.NOTIFICATIONS
        if ((sharedShade || namedNotifications) && (lowerCards >= 2 || emptyMessage)) return SystemAction.NOTIFICATIONS
        // Some vendor layouts expose only the named pane and its visible controls, without container IDs.
        if (namedNotifications && notificationChrome) return SystemAction.NOTIFICATIONS
        if (brightness && tileGrid && !notificationBody) return SystemAction.CONTROLS
        // HyperOS exposes both levels as anonymous sliders. Its switches can also report clickable=false.
        // Require an expanded controls surface as well: volume mixers and notification cards have sliders too.
        if ((controlBody || expandedMainPanel && controlCenterHeader) && adjustableSlider && switches >= 2)
            return SystemAction.CONTROLS
        return null
    }

    companion object {
        private val sharedTitles = setOf("notificationshade", "notification shade")
        private val emptyLabels = setOf("没有通知", "暂无通知", "没有新通知", "暂无新通知", "no notifications", "no new notifications")
        private val qsPanels = setOf("qs_panel", "qs_pager", "qs_tile_layout", "tile_layout", "quick_settings_panel")
        private val notificationPanels = setOf("notification_stack_scroller", "notification_stack_scroll_layout",
            "notification_scroller", "notification_panel", "notification_panel_view", "notification_shade_content",
            "notification_stack_scroll", "notification_main_content")
        private val shadeHeaders = setOf("quick_status_bar_header", "qs_header", "notification_panel_header",
            "notification_shade_header", "shade_header", "notification_header_view")
        private val notificationChromeIds = setOf("empty_text", "no_notification", "notification_empty", "no_notifications", "no_notifications_text",
            "empty_shade_view", "notification_shelf", "dismiss_text", "dismiss_view", "clear_all",
            "clear_all_button", "clear_all_notifications", "notification_clear_all", "clear_all_notifications_button",
            "manage_text", "notification_footer", "notification_dismiss_view")
        private val tileIds = setOf("qs_tile", "tile_view", "qs_tile_view", "tile_label", "control_center_tile")
    }
}

/** Each visible transition has one owner: the native recorder, the dispatched voice action, or the relayed stroke. */
internal class PanelTransitions {
    var visible: PanelScene.Open? = null
        private set
    private var seeded = false
    private var claimed = false
    private var expected: SystemAction? = null
    private var expires = 0L
    private var openedAt = -1000L
    private var candidate: SystemAction? = null
    private var candidateSince = 0L
    private var closingSince: Long? = null
    val confirming get() = candidate != null || closingSince != null

    fun start(scene: PanelScene) {
        visible = scene as? PanelScene.Open
        seeded = scene !== PanelScene.Unknown
        claimed = false
        candidate = null
        closingSince = null
        openedAt = -1000L
    }

    fun alreadyRecorded(action: SystemAction?, now: Long) {
        claimed = true
        expected = action    // A precise pull can open either side on different phones.
        expires = now + 2000
    }

    fun observe(scene: PanelScene, now: Long, immediate: Boolean = false): SystemAction? {
        if (scene === PanelScene.Unknown) { candidate = null; closingSince = null; return null }
        val before = visible
        val open = scene as? PanelScene.Open
        val initialized = seeded
        seeded = true
        if (now > expires && (expected == null || open?.action != expected)) claimed = false
        if (open == null) {
            candidate = null
            if (before != null && !immediate) {
                val since = closingSince ?: now.also { closingSince = it }
                if (now - since < 90) return null
            }
            visible = null
            closingSince = null
            return null
        }
        closingSince = null
        if (initialized && !claimed && before?.action != open.action && !immediate) {
            if (candidate != open.action) { candidate = open.action; candidateSince = now }
            if (now - candidateSince < 90) return null
        }
        visible = open
        candidate = null
        if (open.action != before?.action) openedAt = now
        if (claimed) {
            if (expected == null || open.action == expected) claimed = false
            return null
        }
        return open.action.takeIf { initialized && it != before?.action }
    }

    fun openingScroll(windowId: Int, now: Long): Boolean =
        visible?.windowId != windowId || now < openedAt + 250
}
