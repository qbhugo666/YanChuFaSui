package com.voicecontrol.app

/**
 * 只在主线程运行。先提交一帧透明内容，再发系统截屏请求。
 * 发出后系统还要异步取图，短暂留空的时间不算在按下快门前。
 */
internal class CapsuleCapture(
    private val visible: (Boolean) -> Unit,
    private val afterDraw: (Runnable) -> (() -> Unit),
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit
) {
    private var waiting: Shot? = null
    private var reveal: Runnable? = null

    /** 返回是否接收了这次请求。异步失败只通知发起者，绝不自动重截。 */
    fun request(send: () -> Boolean, rejected: () -> Unit): Boolean {
        if (waiting != null) return false
        if (reveal != null) {
            // 上一张已派发，空白帧仍在。再次明确要求截屏时无需再等一帧。
            return send().also { if (it) revealLater() }
        }
        val shot = Shot(send, rejected)
        waiting = shot
        visible(false)
        // 个别窗口可能不再绘制。正常由绘制回调抢先派发，此处仅作兜底。
        schedule(shot, 64L)
        shot.detach = afterDraw(shot)
        return true
    }

    private inner class Shot(val send: () -> Boolean, val rejected: () -> Unit) : Runnable {
        var detach: (() -> Unit)? = null

        override fun run() {
            if (waiting !== this) return
            clear()
            if (send()) revealLater() else {
                visible(true)
                rejected()
            }
        }

        fun clear() {
            waiting = null
            remove(this)
            detach?.invoke()
            detach = null
        }
    }

    private fun revealLater() {
        reveal?.let(remove)
        reveal = object : Runnable {
            override fun run() {
                if (reveal !== this) return
                reveal = null
                visible(true)
            }
        }.also { schedule(it, 350L) }
    }

    /** 退出时不重新显示，下一次显示只由新会话决定。 */
    fun stop() {
        reveal?.let(remove)
        reveal = null
        waiting?.let {
            it.clear()
            it.rejected()
        }
    }
}
