package com.voicecontrol.app

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo as Window
import java.io.OutputStream
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt

/** 一帧只属于一个窗口。只发送裁切后的 JPEG，缩略像素只在本机用于核对。 */
internal class LabViewFrame(
    val area: Area,
    val jpeg: String,
    private val pixels: IntArray,
) {
    val owner get() = area.owner
    val windowId get() = area.id

    internal enum class Profile(val edge: Int, val quality: Int, val maxBytes: Int, val interval: Long) {
        STILL(1024,86,900_000,370),
        LIVE(800,76,360_000,410);

        fun size(area: Area): Pair<Int,Int> {
            val scale = minOf(1f,edge.toFloat() / maxOf(area.w,area.h))
            return (area.w * scale).roundToInt() to (area.h * scale).roundToInt()
        }
    }

    /** 以屏幕的物理像素记下窗口和裁切区。模型看到的左上角并非屏幕原点。 */
    internal data class Area(
        val owner: String, val id: Int, val rotation: Int, val transition: Long,
        val x: Int, val y: Int, val width: Int, val height: Int,
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val readOnly: Boolean = false,
    ) {
        val w get() = right - left
        val h get() = bottom - top
        val cols get() = 192 * w / maxOf(w,h)
        val rows get() = 192 * h / maxOf(w,h)
        fun valid() = x >= 0 && y >= 0 && width in 240..6000 && height in 240..6000 &&
            width * height <= 12_000_000 && left >= x && top >= y &&
            right <= x + width && bottom <= y + height && minOf(w,h) >= 200 &&
            maxOf(w,h) <= 4 * minOf(w,h)
    }

    init { require(area.valid() && pixels.size == area.rows * area.cols) }

    fun current(service: VoiceControlService) = Build.VERSION.SDK_INT >= 34 && WindowCapture.area(service,area.readOnly) == area

    fun point(x: Int, y: Int): Pair<Float,Float>? {
        if (area.readOnly) return null
        if (x !in 1..999 || y !in 1..999) return null
        return (area.left + x * area.w / 1000f) to (area.top + y * area.h / 1000f)
    }

    // 相同画面不重复派发。允许压缩前的少量像素噪声和角落计时器变化。
    fun sameScene(other: LabViewFrame): Boolean = area == other.area && similar(other,0,0,area.cols,area.rows,2)

    /** 操作后只看落点周围。计时器、邻格动画或单个噪点不能证明这次操作有反馈。 */
    fun changedAt(other: LabViewFrame, x: Int, y: Int): Boolean {
        if (area != other.area || point(x,y) == null) return false
        val cx = x * area.cols / 1000
        val cy = y * area.rows / 1000
        return !similar(other,cx-2,cy-2,cx+3,cy+3,120)
    }

    /** 等模型回答期间，另一处动画可以继续动，但操作目标附近不能换图。 */
    fun matches(other: LabViewFrame, x: Int, y: Int): Boolean {
        if (area != other.area || point(x,y) == null) return false
        val cx = x * area.cols / 1000
        val cy = y * area.rows / 1000
        return similar(other,cx-1,cy-1,cx+2,cy+2,0) &&
            similar(other,cx-4,cy-4,cx+5,cy+5,40) &&
            similar(other,0,0,area.cols,area.rows,40)
    }

    private fun similar(other: LabViewFrame, left: Int, top: Int, right: Int, bottom: Int, perMille: Int): Boolean {
        val l = maxOf(0,left)
        val t = maxOf(0,top)
        val r = minOf(area.cols,right)
        val b = minOf(area.rows,bottom)
        var budget = (r-l) * (b-t) * perMille / 1000
        for (row in t until b) for (col in l until r) {
            val i = row * area.cols + col
            val a = pixels[i]
            val z = other.pixels[i]
            if ((abs((a and 255) - (z and 255)) > 20 ||
                    abs((a shr 8 and 255) - (z shr 8 and 255)) > 20 ||
                    abs((a shr 16 and 255) - (z shr 16 and 255)) > 20) && --budget < 0) return false
        }
        return true
    }

    companion object {
        fun activeWindow(service: VoiceControlService, readOnly: Boolean = false): Pair<String,Int>? =
            if (Build.VERSION.SDK_INT < 34) null else WindowCapture.area(service,readOnly)?.let { it.owner to it.id }

        internal fun sideBadge(readOnly: Boolean, sameApp: Boolean, active: Boolean,
                               width: Int, height: Int, left: Int, right: Int, h: Int): Boolean =
            readOnly && sameApp && !active && right > left && right - left <= width / 4 &&
                h in 1..(height / 4) && (right <= width / 3 || left >= width * 2 / 3)

        fun capture(service: VoiceControlService, worker: Executor, live: () -> Boolean,
                    lowLatency: Boolean = false, readOnly: Boolean = false, failed: (String) -> Unit,
                    done: (LabViewFrame?) -> Unit) {
            if (Build.VERSION.SDK_INT < 34 || !live()) return done(null)
            val area = WindowCapture.area(service,readOnly) ?: return failed("当前窗口已变化，未取图")
            WindowCapture.request(service,area,worker,live,if (lowLatency) Profile.LIVE else Profile.STILL,failed,done)
        }

        // 只凭当前窗口及实际输入状态判断。不以 App、商品价格或页面文字推断用户意图。
        internal fun captureError(error: Int): String = when (error) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "这个页面禁止截屏"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "系统截屏间隔过短，请稍后再说"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "请检查无障碍服务"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "窗口已切换，未取图"
            else -> "系统截屏失败（$error）"
        }

        internal fun passiveBar(owner: String?, self: String, active: Boolean, interactive: Boolean) =
            owner == self && !active && !interactive

        // 只检查问题或回答本身。屏幕上的价格、产品型号、按钮文案均不参与判断。
        internal fun privateValue(value: CharSequence?): Boolean =
            !value.isNullOrEmpty() && !LabDialogue.safeText(value.toString())
    }
}

/** 2026-12-20 单窗口取图。没有安全的窗口就结束，绝不降级为截取整块显示屏。 */
@TargetApi(34)
private object WindowCapture {
    private val main = Handler(Looper.getMainLooper())
    private var nextShot = 0L

    fun area(service: VoiceControlService, readOnly: Boolean): LabViewFrame.Area? = runCatching {
        if (!service.getSystemService(PowerManager::class.java).isInteractive ||
            service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val windows = service.readInteractiveWindows()
        val w = windows.singleOrNull { it.type == Window.TYPE_APPLICATION && it.isActive && it.isFocused } ?: return null
        if (w.displayId != Display.DEFAULT_DISPLAY || w.id < 0 || w.isInPictureInPictureMode) return null
        // 只取窗口几何，不预取子树。截图前后分别核对当前输入框。
        val root = service.getRootInActiveWindow(0) ?: w.getRoot(0) ?: return null
        val owner = root.packageName?.toString() ?: return null
        if (root.windowId != w.id || !root.isVisibleToUser || root.privateEditor() || owner.isBlank()) return null
        val display = service.getSystemService(DisplayManager::class.java).getDisplay(w.displayId) ?: return null
        val metrics = service.getSystemService(WindowManager::class.java).maximumWindowMetrics
        val screen = metrics.bounds
        val bounds = Rect().also(root::getBoundsInScreen)
        val inside = Rect().also(root::getBoundsInWindow)
        // 不猜测分屏、自由小窗、放大镜或应用兼容缩放下的坐标变换。
        if (inside.left != 0 || inside.top != 0 || inside.width() != bounds.width() ||
            inside.height() != bounds.height() || !screen.contains(bounds) ||
            bounds.width() < screen.width() * .85f || bounds.height() < screen.height() * .80f) return null
        // 横屏沉浸式游戏可能已经隐藏了系统栏，别把右上角按钮一起裁掉。
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val edge = (service.resources.displayMetrics.density * 12).roundToInt().coerceIn(12,72)
        val content = Rect(maxOf(insets.left,edge),maxOf(insets.top,edge),
            screen.width() - maxOf(insets.right,edge),screen.height() - maxOf(insets.bottom,edge))
        if (!content.intersect(bounds)) return null
        // 键盘展开时只取其上方实际可点区域；窗口底部被挡住的部分不交给模型。
        for (ime in windows.filter { it.type == Window.TYPE_INPUT_METHOD && it.layer > w.layer }) {
            val keyboard = Region().also(ime::getRegionInScreen).bounds
            if (Rect.intersects(keyboard,content)) content.bottom = minOf(content.bottom,keyboard.top)
        }
        if (content.isEmpty) return null
        val touchable = Region().also(w::getRegionInScreen)
        for (cover in windows) {
            if (cover.type == Window.TYPE_SPLIT_SCREEN_DIVIDER ||
                cover.type == Window.TYPE_MAGNIFICATION_OVERLAY) return null
            if (cover.layer <= w.layer) continue
            val region = Region().also(cover::getRegionInScreen)
            if (!region.op(content,Region.Op.INTERSECT)) continue
            // 仅看图时允许同应用侧边的小挂件。仍只截主窗口，生成的帧不允许用来点击。
            if (readOnly && cover.type == Window.TYPE_APPLICATION) {
                val b = region.bounds
                if (LabViewFrame.sideBadge(true,cover.getRoot(0)?.packageName?.toString() == owner,
                        cover.isActive || cover.isFocused,content.width(),content.height(),
                        b.left-content.left,b.right-content.left,b.height())) {
                    touchable.op(region,Region.Op.UNION)
                    continue
                }
            }
            // 部分系统仍向服务报告本应用的非触摸胶囊、编号和流光。只放过能核实属于自己的被动层。
            if (cover.type != Window.TYPE_ACCESSIBILITY_OVERLAY) return null
            val overlay = cover.getRoot(0) ?: return null
            if (!LabViewFrame.passiveBar(overlay.packageName?.toString(),service.packageName,
                    cover.isActive || cover.isFocused,overlay.isClickable || overlay.isLongClickable ||
                        overlay.isFocusable || overlay.isEditable)) return null
        }
        if (Region(content).op(touchable,Region.Op.DIFFERENCE)) return null
        LabViewFrame.Area(owner,w.id,display.rotation,w.transitionTimeMillis,bounds.left,bounds.top,
            bounds.width(),bounds.height(),content.left,content.top,content.right,content.bottom,readOnly).takeIf { it.valid() }
    }.getOrNull()

    /** 只截原来那个窗口。开始前和拿到结果后各核对一次输入状态，不扫描无关文案。 */
    fun request(service: VoiceControlService, a: LabViewFrame.Area, worker: Executor,
                live: () -> Boolean, profile: LabViewFrame.Profile, failed: (String) -> Unit,
                done: (LabViewFrame?) -> Unit) {
        fun stillHere() = live() && area(service,a.readOnly) == a
        fun fail(reason: String) {
            main.post { if (live()) failed(reason) else done(null) }
        }
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) = fail(LabViewFrame.captureError(errorCode))
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                val frame = runCatching {
                    screenshot.hardwareBuffer.use { buffer ->
                        if (!stillHere()) return@use null
                        service.labChatInput().message?.let { return fail(it) }
                        if (buffer.width != a.width || buffer.height != a.height)
                            return fail("窗口尺寸变了，未发图")
                        val raw = Bitmap.wrapHardwareBuffer(buffer,screenshot.colorSpace) ?: return@use null
                        try { encode(a,raw,profile) } finally { raw.recycle() }
                    }
                }.getOrNull()
                main.post {
                    if (!stillHere()) done(null)
                    else if (frame == null) failed("未能生成画面，未发图")
                    else done(frame)
                }
            }
        }
        main.postDelayed({
            if (!stillHere()) { done(null); return@postDelayed }
            worker.execute {
                if (!live()) return@execute fail("任务已变化，未取图")
                service.labChatInput().message?.let { return@execute fail(it) }
                main.post {
                    if (!stillHere()) { done(null); return@post }
                    nextShot = SystemClock.uptimeMillis() + profile.interval
                    try { service.takeScreenshotOfWindow(a.id,worker,callback) }
                    catch (_: SecurityException) { failed("系统不允许读取这个窗口") }
                    catch (_: Exception) { failed("系统截屏失败，未发图") }
                }
            }
        },(nextShot - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    /** 在 GPU 上按裁切区直接画到目标尺寸，再读回缩小后的像素，避免每帧复制手机原图到堆上。 */
    private fun encode(a: LabViewFrame.Area, raw: Bitmap, profile: LabViewFrame.Profile): LabViewFrame? {
        val (w,h) = profile.size(a)
        val picture = Picture()
        val canvas = picture.beginRecording(w,h)
        val src = Rect(a.left-a.x,a.top-a.y,a.right-a.x,a.bottom-a.y)
        try { canvas.drawBitmap(raw,src,Rect(0,0,w,h),Paint(Paint.FILTER_BITMAP_FLAG)) }
        finally { picture.endRecording() }
        val crop = try { Bitmap.createBitmap(picture) } finally {
            // Picture 会引用绘制素材，立即释放本次的录制内容。
            picture.beginRecording(1,1)
            picture.endRecording()
        }
        val image = try { crop.copy(Bitmap.Config.ARGB_8888,false) } finally { crop.recycle() }
        if (image == null) return null
        try {
            val samples = IntArray(a.cols*a.rows)
            val small = Bitmap.createScaledBitmap(image,a.cols,a.rows,true)
            try { small.getPixels(samples,0,a.cols,0,0,a.cols,a.rows) }
            finally { if (small !== image) small.recycle() }
            if (samples.all { it == samples[0] }) return null
            val bytes = JpegBuffer(profile.maxBytes)
            if (!image.compress(Bitmap.CompressFormat.JPEG,profile.quality,bytes)) return null
            return LabViewFrame(a,bytes.encoded() ?: return null,samples)
        } finally { image.recycle() }
    }

    // 编码中就限制分配量，溢出整帧丢弃。只编码有效区，不再复制一份 JPEG。
    private class JpegBuffer(capacity: Int) : OutputStream() {
        private val bytes = ByteArray(capacity)
        private var used = 0
        override fun write(value: Int) {
            if (used < bytes.size) bytes[used++] = value.toByte() else used = bytes.size+1
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > bytes.size-used) { used = bytes.size+1; return }
            b.copyInto(bytes,used,off,off+len)
            used += len
        }
        fun encoded(): String? = if (used in 1..bytes.size)
            Base64.encodeToString(bytes,0,used,Base64.NO_WRAP) else null
    }
}
