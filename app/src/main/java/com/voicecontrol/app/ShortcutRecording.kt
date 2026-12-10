package com.voicecontrol.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

internal enum class RecorderPhase { IDLE, READY, NATIVE, PAUSED, ARMED, CAPTURING, RELAYING }

internal fun precisionAfterStroke(enabled: Boolean, queued: RecorderControl?, count: Int): RecorderControl =
    queued ?: if (enabled && count < VoiceShortcut.LIMIT) RecorderControl.PRECISION else RecorderControl.CANCEL

/** A callback from an earlier request cannot replay or save a new demonstration. */
internal class PrecisionGate {
    var ticket = 0L
        private set
    private var relaying = false
    fun reset() { ticket++; relaying = false }
    fun accepting(id: Long) = ticket == id && !relaying
    fun startRelay(id: Long): Boolean {
        if (!accepting(id)) return false
        relaying = true
        return true
    }
    fun relaying(id: Long) = ticket == id && relaying
}
internal enum class RecorderControl { START, PAUSE, RESUME, PRECISION, CANCEL, FINISH;
    companion object {
        fun consume(text: String, active: Boolean, handle: (RecorderControl) -> Unit): Boolean {
            if (!active) return false
            val control = parse(text) ?: return false
            handle(control)
            return true
        }

        fun parse(text: String): RecorderControl? = when (text.trim()) {
            "开始录制" -> START
            "暂停", "暂停录制" -> PAUSE
            "继续录制", "恢复录制" -> RESUME
            "单步精准手势", "精准手势", "定点手势", "改用触屏" -> PRECISION
            "退出精准手势", "常规录制", "取消取点", "取消精准手势", "改用语音" -> CANCEL
            "完成", "完成录制", "完成示范" -> FINISH
            else -> null
        }
    }
}

internal data class StepPage(val owner: String, val windowType: Int, val rootClass: String, val rootId: String,
                             val activity: String = "") {
    fun matches(other: StepPage) = owner == other.owner && windowType == other.windowType &&
        rootClass == other.rootClass && (rootId.isEmpty() || rootId == other.rootId) &&
        (activity.isEmpty() || activity == other.activity)
    fun json() = JSONArray().put(owner).put(windowType).put(rootClass).put(rootId).put(activity)
    companion object {
        fun read(a: JSONArray) = StepPage(a.getString(0), a.getInt(1), a.getString(2), a.getString(3),
            a.optString(4)).also { require(it.owner.isNotBlank()) }
    }
}

internal data class FractionBox(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init { require(left in 0.0..1.0 && right in left..1.0 && top in 0.0..1.0 && bottom in top..1.0) }
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2
    fun json() = JSONArray().put(left).put(top).put(right).put(bottom)
    companion object { fun read(a: JSONArray) = FractionBox(a.getDouble(0), a.getDouble(1), a.getDouble(2), a.getDouble(3)) }
}

internal data class StepTarget(val page: StepPage, val id: String, val text: String, val desc: String,
                               val kind: String, val box: FractionBox, val windowBox: FractionBox,
                               val landscape: Boolean, val parentId: String = "", val range: Boolean = false) {
    fun json() = JSONObject().put("page", page.json()).put("viewId", id).put("text", text)
        .put("contentDescription", desc).put("class", kind).put("bounds", box.json())
        .put("window", windowBox.json()).put("landscape", landscape).put("parentId", parentId).put("range", range)
    fun sameControl(o: StepTarget) = page == o.page && id == o.id && kind == o.kind && box == o.box
    fun matchesLabel(expected: String, actual: String): Boolean {
        if (expected == actual) return true
        return range && rangeValue.containsMatchIn(expected) &&
            rangeValue.replace(expected, "#") == rangeValue.replace(actual, "#")
    }
    fun labelsAgree(other: StepTarget) =
        (text.isEmpty() || matchesLabel(text, other.text)) && (desc.isEmpty() || matchesLabel(desc, other.desc))
    companion object {
        private val rangeValue = Regex("""\d+(?:[.,]\d+)?""")
        fun read(o: JSONObject) = StepTarget(StepPage.read(o.getJSONArray("page")), o.getString("viewId"),
            o.getString("text"), o.getString("contentDescription"), o.getString("class"), FractionBox.read(o.getJSONArray("bounds")),
            FractionBox.read(o.getJSONArray("window")), o.getBoolean("landscape"), o.optString("parentId"), o.optBoolean("range"))
    }
}

internal data class TracePoint(val x: Double, val y: Double, val ms: Long) {
    init { require(x in 0.0..1.0 && y in 0.0..1.0 && ms in 0..60_000L) }
    fun json() = JSONArray().put(x).put(y).put(ms)
    companion object {
        fun read(a: JSONArray) = TracePoint(a.getDouble(0), a.getDouble(1), a.getLong(2))
        fun fromScreen(x: Float, y: Float, w: Int, h: Int, ms: Long) = TracePoint(
            (x / (w - 1).toDouble()).coerceIn(0.0, 1.0), (y / (h - 1).toDouble()).coerceIn(0.0, 1.0),
            ms.coerceIn(0, 60_000))
        fun historyRaw(local: Float, currentRaw: Float, currentLocal: Float) = local + (currentRaw - currentLocal)
    }
}

/** Samples with measured dwell only. Low sampling rate on a moving line is not a pause. */
internal object GestureTiming {
    const val HOLD_MS = 240L
    const val MAX_POINTS = 4096

    // Android travels a single stroke at constant speed. A slider drag that ended slowly
    // should not be released at the speed of its fastest movement.
    fun duration(span: List<TracePoint>, width: Int, height: Int, density: Float, range: Boolean): Long {
        val measured = (span.last().ms - span.first().ms).coerceAtLeast(1)
        if (span.size < 2) return measured
        val tail = span.indexOfLast { span.last().ms - it.ms >= 64 }.coerceAtLeast(0)
        var travel = 0.0
        var tailTravel = 0.0
        for (i in 1 until span.size) {
            val part = distance(span[i - 1], span[i], width, height)
            travel += part
            if (i > tail) tailTravel += part
        }
        if (travel < density * 2) return measured
        val tailMs = (span.last().ms - span[tail].ms).coerceAtLeast(1)
        val releaseSpeed = tailTravel / tailMs
        // Custom controls may expose no range. Respect an observed slow release there too.
        if (!range && (tail == 0 || releaseSpeed >= travel / measured * 0.45)) return measured
        val pxPerMs = releaseSpeed.coerceIn(density * 0.4, density * 1.6)
        return maxOf(measured, (travel / pxPerMs).toLong().coerceAtMost(measured + 120)).coerceAtMost(60_000)
    }
    fun strokes(points: List<TracePoint>, width: Int, height: Int, jitter: Float): List<List<TracePoint>> {
        require(points.isNotEmpty())
        val first = points.first()
        if (points.all { distance(first, it, width, height) <= jitter }) {
            return listOf(listOf(first, first.copy(ms = points.last().ms)))
        }

        // Only repeated positions are evidence of a hold. A slow or sparsely sampled move
        // can stay inside touch slop for hundreds of milliseconds and still be one stroke.
        val spans = mutableListOf<List<TracePoint>>()
        var travelStart = 0
        var anchor = 0
        for (i in 1..points.size) {
            if (i < points.size && points[i].x == points[anchor].x && points[i].y == points[anchor].y) continue
            val end = i - 1
            if (points[end].ms - points[anchor].ms >= HOLD_MS) {
                if (anchor > travelStart) spans += points.subList(travelStart, anchor + 1)
                spans += listOf(points[anchor], points[end])
                travelStart = end
            }
            anchor = i
        }
        if (travelStart < points.lastIndex) spans += points.subList(travelStart, points.size)
        return spans
    }

    private fun distance(a: TracePoint, b: TracePoint, width: Int, height: Int) =
        hypot((a.x - b.x) * width, (a.y - b.y) * height)

    fun observedHold(last: TracePoint, next: TracePoint, quietAtMs: Long?, width: Int, height: Int, slop: Int): TracePoint? {
        if (quietAtMs == null || quietAtMs !in (last.ms + HOLD_MS)..next.ms) return null
        val travel = distance(last, next, width, height)
        if (travel == 0.0 || travel > slop) return null
        return last.copy(ms = next.ms - 1)
    }
}

internal data class RecordedInput(val offset: Int, val removed: String, val inserted: String, val beforeHash: String = "") {
    fun applyTo(value: String): String? {
        if (beforeHash.isNotEmpty() && fingerprint(value) != beforeHash) return null
        if (offset !in 0..value.length || !value.startsWith(removed, offset)) return null
        return value.replaceRange(offset, offset + removed.length, inserted)
    }
    companion object {
        private fun fingerprint(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        fun between(before: String, after: String): RecordedInput {
            val first = before.commonPrefixWith(after).length
            val suffix = before.substring(first).commonSuffixWith(after.substring(first)).length
            return RecordedInput(first, before.substring(first, before.length - suffix),
                after.substring(first, after.length - suffix), fingerprint(before))
        }
    }
}

/** Drops callbacks for the gesture just injected, scoped to its page, location and direction. */
internal class GestureEcho(val action: RecordedAction, private val started: Long, private val ended: Long) {
    private var latestScroll = ended
    private var clickSeen = false

    private fun containsStart(target: StepTarget): Boolean {
        val first = action.path.first()
        return action.target.page.matches(target.page) && first.x in target.box.left..target.box.right &&
            first.y in target.box.top..target.box.bottom
    }

    fun click(target: StepTarget, time: Long): Boolean {
        if (clickSeen || time !in started..(ended + 45) || !containsStart(target)) return false
        clickSeen = true
        return true
    }

    fun scroll(target: StepTarget, time: Long, dx: Double, dy: Double): Boolean {
        if (time !in started..(ended + 700) || time > latestScroll + 140 || !containsStart(target)) return false
        val first = action.path.first()
        val last = action.path.last()
        val x = first.x - last.x
        val y = first.y - last.y
        if (kotlin.math.abs(x) > kotlin.math.abs(y)) {
            if (kotlin.math.abs(dx) <= kotlin.math.abs(dy) || x * dx <= 0) return false
        } else if (kotlin.math.abs(dy) < kotlin.math.abs(dx) || y * dy <= 0) return false
        latestScroll = maxOf(latestScroll, time)
        return true
    }
}

internal enum class RecordedKind { TAP, LONG_PRESS, INPUT, SCROLL, GESTURE }
internal data class RecordedAction(val kind: RecordedKind, val target: StepTarget, val path: List<TracePoint> = emptyList(),
                                  val edit: RecordedInput? = null, val dx: Double = 0.0, val dy: Double = 0.0,
                                  val endpoint: StepTarget? = null) {
    init {
        require(dx.isFinite() && dy.isFinite() && (kind == RecordedKind.INPUT) == (edit != null))
        if (edit != null) require(edit.offset >= 0)
        require(path.size <= GestureTiming.MAX_POINTS)
        if (kind == RecordedKind.GESTURE) require(path.size >= 2 && path.first().ms == 0L &&
            path.zipWithNext().all { (a,b) -> b.ms >= a.ms })
    }
    /** Translate a recorded path to the controls' live bounds, preserving pauses and interior offsets. */
    fun retargetPath(startBounds: FractionBox, endBounds: FractionBox?): List<TracePoint>? {
        if (kind != RecordedKind.GESTURE) return null
        fun offset(p: TracePoint, old: FractionBox, now: FractionBox): Pair<Double, Double> {
            val xFraction = if (old.right > old.left) (p.x - old.left) / (old.right - old.left) else .5
            val yFraction = if (old.bottom > old.top) (p.y - old.top) / (old.bottom - old.top) else .5
            return (now.left + xFraction * (now.right - now.left) - p.x) to
                (now.top + yFraction * (now.bottom - now.top) - p.y)
        }
        val start = offset(path.first(), target.box, startBounds)
        val end = if (!target.range && endpoint != null && !target.sameControl(endpoint) && endBounds != null)
            offset(path.last(), endpoint.box, endBounds) else start
        val distances = DoubleArray(path.size)
        for (i in 1 until path.size) {
            distances[i] = distances[i - 1] + hypot(path[i].x - path[i - 1].x, path[i].y - path[i - 1].y)
        }
        val length = distances.last()
        return path.mapIndexed { i, p ->
            val f = if (length == 0.0) 0.0 else distances[i] / length
            val x = p.x + start.first + (end.first - start.first) * f
            val y = p.y + start.second + (end.second - start.second) * f
            if (x !in -0.001..1.001 || y !in -0.001..1.001) return null
            p.copy(x = x.coerceIn(0.0, 1.0), y = y.coerceIn(0.0, 1.0))
        }
    }

    fun scrollStrokes(): Int {
        val travel = maxOf(abs(dx), abs(dy))
        if (kind != RecordedKind.SCROLL || travel == 0.0 || travel > 20.0) return 0
        return kotlin.math.ceil(travel / .84).toInt()
    }

    fun title(): String {
        val name = target.text.ifBlank { target.desc }.take(24)
        return when (kind) {
            RecordedKind.TAP -> if (name.isBlank()) "点击按钮" else "点击「$name」"
            RecordedKind.LONG_PRESS -> if (name.isBlank()) "长按按钮" else "长按「$name」"
            RecordedKind.INPUT -> if (edit!!.inserted.isEmpty()) "删除输入框文字" else "输入「${edit.inserted.take(24)}」"
            RecordedKind.SCROLL -> if (abs(dx) > abs(dy)) (if (dx > 0) "向左滑动" else "向右滑动")
                else (if (dy > 0) "向上滑动" else "向下滑动")
            RecordedKind.GESTURE -> "精准手势"
        }
    }
    fun json() = JSONObject().put("kind", kind.name).put("target", target.json())
        .put("geometry", JSONArray().also { a -> path.forEach { a.put(it.json()) } })
        .put("endTarget", endpoint?.json()).put("dx", dx).put("dy", dy)
        .put("edit", edit?.let { JSONArray().put(it.offset).put(it.removed).put(it.inserted).put(it.beforeHash) })
    companion object {
        fun scrollCommand(dx: Double, dy: Double): String =
            if (abs(dx) > abs(dy)) (if (dx > 0) "swipe_left" else "swipe_right")
            else (if (dy > 0) "swipe_up" else "swipe_down")
        fun read(o: JSONObject): RecordedAction {
            val coords = o.getJSONArray("geometry")
            require(coords.length() <= GestureTiming.MAX_POINTS)
            val edit = o.optJSONArray("edit")?.let { RecordedInput(it.getInt(0), it.getString(1), it.getString(2), it.optString(3)) }
            return RecordedAction(RecordedKind.valueOf(o.getString("kind")), StepTarget.read(o.getJSONObject("target")),
                List(coords.length()) { TracePoint.read(coords.getJSONArray(it)) }, edit, o.optDouble("dx",0.0),
                o.optDouble("dy",0.0), o.optJSONObject("endTarget")?.let(StepTarget::read))
        }
    }
}
