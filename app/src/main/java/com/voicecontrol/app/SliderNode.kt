package com.voicecontrol.app

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction as Action
import android.view.accessibility.AccessibilityNodeInfo.RangeInfo
import com.voicecontrol.app.SliderControl.Result
import com.voicecontrol.app.SliderControl.Step

/** 只操作无障碍树里的目标，无手势、坐标点击或全局音量兜底。 */
internal object SliderNode {
    fun isControl(node: Node): Boolean {
        val isSeek = node.className?.toString()?.endsWith("SeekBar") == true
        if (!isSeek && node.rangeInfo == null) return false
        return node.isVisibleToUser && node.isEnabled && !node.isPassword && !node.isEditable &&
            (isSeek || node.actionList.any { it.id == Action.ACTION_SET_PROGRESS.id ||
                it.id == Action.ACTION_SCROLL_FORWARD.id || it.id == Action.ACTION_SCROLL_BACKWARD.id })
    }

    fun adjust(node: Node, increase: Boolean, owner: String, mediaLevels: () -> Int, permit: (Boolean) -> Boolean): Result {
        if (!isControl(node)) return Result.NOT_SLIDER
        val actions = node.actionList
        val stepAction = if (increase) Action.ACTION_SCROLL_FORWARD else Action.ACTION_SCROLL_BACKWARD
        val info = node.rangeInfo
        val range = info?.let {
            if (it.type != RangeInfo.RANGE_TYPE_INT && it.type != RangeInfo.RANGE_TYPE_FLOAT &&
                it.type != RangeInfo.RANGE_TYPE_PERCENT) return Result.UNSUPPORTED
            SliderControl.Range(it.min, it.max, it.current, it.type == RangeInfo.RANGE_TYPE_INT)
        }
        val description = listOf(node.viewIdResourceName?.substringAfterLast('/'), node.contentDescription,
            node.text, node.labeledBy?.text).filterNotNull().joinToString(" ")
        val system = SystemPanelLayout.systemOwner(owner) || SystemPanelLayout.systemOwner(node.packageName?.toString())
        val volume = SliderControl.mayControlVolume(system, description)
        val levels = if (volume && system) mediaLevels() else 0
        val step = SliderControl.step(range, increase, actions.any { it.id == Action.ACTION_SET_PROGRESS.id },
            actions.any { it.id == stepAction.id }, volume, levels, SliderControl.namedVolume(description))
        val sent = when (step) {
            Step.Limit -> return Result.LIMIT
            Step.VolumeLimit -> return Result.VOLUME_LIMIT
            Step.Unsupported -> return Result.UNSUPPORTED
            Step.Native -> {
                if (!permit(volume)) return Result.COOLDOWN
                node.performAction(stepAction.id)
            }
            is Step.Set -> {
                val args = Bundle().apply { putFloat(Node.ACTION_ARGUMENT_PROGRESS_VALUE, step.target) }
                if (!permit(volume)) return Result.COOLDOWN
                node.performAction(Action.ACTION_SET_PROGRESS.id, args)
            }
        }
        return if (sent) Result.SENT else Result.FAILED
    }
}
