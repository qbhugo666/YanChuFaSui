package com.voicecontrol.app

/** 一层的布局和区域一起保留。绘制、缩放和手势都从同一份格子边界计算。 */
data class VoiceGrid(
    val columns: Int = 3,
    val rows: Int = 4,
) {
    val count = columns * rows
    init {
        require(columns in 2..10 && rows in 2..10 && count <= MAX_CELLS)
    }

    data class Region(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
        val width get() = right - left
        val height get() = bottom - top
        val x get() = (left + right) * .5f
        val y get() = (top + bottom) * .5f
    }

    data class Page(
        val shape: VoiceGrid = DEFAULT,
        val area: Region = Region(),
        val previous: Page? = null,
    ) {
        private val depth: Int = (previous?.depth ?: 0) + 1

        fun cell(number: Int): Region {
            require(number in 1..shape.count)
            val col = (number - 1) % shape.columns
            val row = (number - 1) / shape.columns
            val w = area.width / shape.columns
            val h = area.height / shape.rows
            return Region(area.left + col*w, area.top + row*h,
                area.left + (col+1)*w, area.top + (row+1)*h)
        }

        fun target(number: Int?): Region? = when {
            number == null -> area
            number in 1..shape.count -> cell(number)
            else -> null
        }

        // 2026-12-16：细分才增加一层。调密度只换本层行列，退回时保留上层原来的位置和排布。
        val atLastLevel get() = depth >= MAX_LEVELS
        fun canZoom(number: Int) = !atLastLevel && number in 1..shape.count

        fun zoom(number: Int): Page? = if (canZoom(number)) Page(DEFAULT, cell(number), this) else null

        fun relayout(request: Request, landscape: Boolean): Page? =
            request.resolve(shape, landscape)?.let { copy(shape = it) }
    }

    enum class Mode { DENSE, MORE, LESS, RESET, CUSTOM }

    data class Request(val mode: Mode, val columns: Int? = null, val rows: Int? = null) {
        fun resolve(current: VoiceGrid, landscape: Boolean): VoiceGrid? {
            fun oriented(c: Int, r: Int) = if (landscape) VoiceGrid(r, c) else VoiceGrid(c, r)
            val dense = oriented(5, 8)
            return when (mode) {
                Mode.DENSE -> dense
                Mode.RESET -> DEFAULT
                Mode.MORE -> when {
                    current.count < dense.count -> dense
                    current.count < 60 -> oriented(6, 10)
                    else -> current
                }
                Mode.LESS -> when {
                    current.count > dense.count -> dense
                    current.count > DEFAULT.count -> DEFAULT
                    else -> current
                }
                Mode.CUSTOM -> {
                    val c = columns ?: DEFAULT.columns
                    val r = rows ?: DEFAULT.rows
                    if (c in 2..10 && r in 2..10 && c*r <= MAX_CELLS) VoiceGrid(c, r) else null
                }
            }
        }
    }

    companion object {
        const val MAX_CELLS = 90
        const val MAX_LEVELS = 6 // 全屏算一层，最多连续细分五次。
        val DEFAULT = VoiceGrid()
        private val size = Regex("""([0-9零一二两三四五六七八九十]{1,3})(列|行)""")
        private val shape = Regex("""(?:显示|持续显示|打开|示|是)?(?:网格)?((?:[0-9零一二两三四五六七八九十]{1,3}[列行]){1,2})(?:的?网格)?""")
        private val dimensions = Regex("""^(?:显示|持续显示|打开|示|是)?网格[0-9零一二两三四五六七八九十]{1,3}[^格个号0-9零一二两三四五六七八九十]""")
        private val wording = mapOf(
            Mode.DENSE to listOf("显示密集网格", "密集网格", "显示密网格"),
            Mode.MORE to listOf("加密网格", "网格加密", "网格密一点", "网格更密"),
            Mode.LESS to listOf("网格稀一点", "网格疏一点", "网格变稀", "稀疏网格"),
            Mode.RESET to listOf("恢复网格", "标准网格", "恢复默认网格")
        ).flatMap { (mode, words) -> words.map { it to Request(mode) } }.toMap()
        private val bySound by lazy { wording.mapKeys { pinyinOf(it.key) } }
        private val invalid = Request(Mode.CUSTOM, 0, 0)

        fun parse(text: String, showing: Boolean): Request? {
            if (text.length !in 3..22) return null
            wording[text]?.let { return it }
            when (text) {
                "密一点", "再密一点" -> if (showing) return Request(Mode.MORE)
                "稀一点", "疏一点" -> if (showing) return Request(Mode.LESS)
            }
            // 只对布局短语核对整句同音。保留完整的“网格……一点”时容忍一个鼻音尾。
            // 带编号的目标、行列数和滑块均不参与。
            if (text.length in 4..6 && (text.endsWith('格') || text.startsWith("网格") ||
                    text.startsWith('网') && text.endsWith("一点"))) {
                val sound = pinyinOf(text)
                bySound[sound]?.let { return it }
                if (sound.startsWith("wang ge ") && sound.endsWith(" yi dian")) {
                    val middle = sound.removePrefix("wang ge ").removeSuffix(" yi dian")
                    val stem = middle.removeSuffix("ng").removeSuffix("n")
                    bySound["wang ge $stem yi dian"]?.let { return it }
                }
                if (text.endsWith("密集网格") && sound.endsWith("shi mi ji wang ge")) return Request(Mode.DENSE)
            }
            if (dimensions.containsMatchIn(text) && '列' !in text && '行' !in text) return invalid
            if ("网格" !in text || ('列' !in text && '行' !in text)) return null
            val spec = shape.matchEntire(text)?.groupValues?.get(1) ?: return invalid
            var cols: Int? = null
            var rows: Int? = null
            for (match in size.findAll(spec)) {
                val raw = match.groupValues[1]
                val n = when (raw) {
                    "十" -> 10
                    "两" -> 2
                    else -> raw.toIntOrNull() ?: ("一二三四五六七八九".indexOf(raw.singleOrNull() ?: return invalid) + 1)
                }
                if (match.groupValues[2] == "列") {
                    if (cols != null) return invalid
                    cols = n
                } else {
                    if (rows != null) return invalid
                    rows = n
                }
            }
            return Request(Mode.CUSTOM, cols, rows)
        }
    }
}
