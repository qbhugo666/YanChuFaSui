package com.voicecontrol.app

internal object NumberPopupWindows {
    data class Window(
        val id: Int,
        val parentId: Int?,
        val layer: Int,
        val bounds: NumberBadgeLayout.Bounds,
    )

    fun above(activeId: Int, applicationWindows: List<Window>): List<Window> {
        val byId = applicationWindows.associateBy { it.id }
        val active = byId[activeId] ?: return emptyList()
        return applicationWindows.filter { window ->
            window.layer > active.layer &&
                window.bounds.left < window.bounds.right &&
                window.bounds.top < window.bounds.bottom &&
                isDescendantOf(window, active, byId)
        }.sortedByDescending { it.layer }
    }

    private fun isDescendantOf(window: Window, active: Window, byId: Map<Int, Window>): Boolean {
        var child = window
        while (child.layer > active.layer) {
            val parent = child.parentId?.let(byId::get) ?: return false
            if (parent.layer >= child.layer) return false
            if (parent.id == active.id) return true
            child = parent
        }
        return false
    }

    /** A popup number belongs to that specific window and position. */
    fun acceptsPoint(popups: List<Window>, originalPopup: Window?, x: Float, y: Float): Boolean {
        val owner = if (originalPopup == null) null else
            popups.firstOrNull { it.id == originalPopup.id && it.bounds == originalPopup.bounds } ?: return false
        if (owner != null && !owner.bounds.containsPoint(x, y)) return false
        return popups.none { popup ->
            (owner == null || popup.layer > owner.layer) && popup.bounds.containsPoint(x, y)
        }
    }

    /** Android may report a button's touch bounds beyond the window that draws it. */
    fun textButtonPoint(
        popups: List<Window>,
        popup: Window,
        label: NumberBadgeLayout.Bounds,
        button: NumberBadgeLayout.Bounds,
    ): Pair<Float, Float>? {
        if (label.left >= label.right || label.top >= label.bottom) return null
        val labelX = (label.left + label.right) / 2f
        val labelY = (label.top + label.bottom) / 2f
        if (!button.containsPoint(labelX, labelY) || !acceptsPoint(popups, popup, labelX, labelY)) return null

        val visible = popup.bounds
        val x = (maxOf(button.left, visible.left) + minOf(button.right, visible.right)) / 2f
        val y = (maxOf(button.top, visible.top) + minOf(button.bottom, visible.bottom)) / 2f
        return if (acceptsPoint(popups, popup, x, y)) x to y else null
    }

    private fun NumberBadgeLayout.Bounds.containsPoint(x: Float, y: Float): Boolean =
        x >= left && x < right && y >= top && y < bottom
}
