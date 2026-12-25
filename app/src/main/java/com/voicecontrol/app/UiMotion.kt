package com.voicecontrol.app

import android.animation.ValueAnimator
import android.app.Dialog
import android.os.Build
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ScrollView

/** 只在内容滑到顶栏下方时显出细线。随实际滚动距离变化，不启动动画。 */
internal fun ScrollView.bindHeaderEdge(edge: View) {
    val fadeDistance = 12 * resources.displayMetrics.density
    setOnScrollChangeListener { _, _, y, _, _ ->
        edge.alpha = (y / fadeDistance).coerceIn(0f, 1f)
    }
}

internal fun motionEnabled(): Boolean =
    Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

/** 只在当前页面的内容真正切换时播一次，不阻塞点击、不更改布局坐标。 */
internal fun View.revealContent(changed: Boolean, direction: Int = 0) {
    animate().cancel()
    val play = changed && isLaidOut && isShown && motionEnabled()
    val distance = if (play) 9f * resources.displayMetrics.density else 0f
    alpha = if (play) 0.55f else 1f
    translationX = direction * distance
    translationY = if (direction == 0) distance else 0f
    if (!play) return
    animate().alpha(1f).translationX(0f).translationY(0f)
        .setDuration(205L).setInterpolator(DecelerateInterpolator(1.8f)).start()
}

internal fun Dialog.showPanel() {
    window?.setWindowAnimations(R.style.VoiceDialogMotion)
    show()
}
