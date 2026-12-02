package com.cardesk.launcher.core

import kotlin.math.abs

/**
 * 画中画画面采样的**alpha 闸门** —— 纯逻辑，不碰 View（第224轮）。
 *
 * ## 为什么要有这个文件
 *
 * 用户报「导入视频壁纸后，画中画的高德跑首页来了」。实车日志里根因之一：
 *
 * ```
 * 画中画画面采样：状态变化 black=true maxLuma=0 avgLuma=0 brightPct=0 streak=1
 * 画中画黑屏自愈：重建承载面 pkg=com.autonavi.amapautp.yh reason=连续黑帧 3 帧
 * ```
 *
 * 而同一时刻**屏幕截图**上高德明明在画地图。
 *
 * 机制：
 *
 * 1. `ActivityView` 内部是 `SurfaceView`，画面画在**独立的 SurfaceFlinger 图层**上；
 * 2. cardesk **窗口缓冲**在那个位置是一个**透明的洞**（alpha = 0、RGB = 0）；
 * 3. `PixelCopy.request(window, rect, …)` 拷的是窗口缓冲 → 拷出来一片透明；
 * 4. 旧的判黑只看 RGB 亮度、**完全忽略 alpha** →
 *    「我们根本看不见应用画面」和「应用画面是黑的」在数据上完全一样 → 被判成黑屏。
 *
 * 视频壁纸会把 cardesk 窗口切成 `PixelFormat.TRANSLUCENT`（见
 * `LauncherView.applyVideoWindowFormat()`），半透明窗口下这个「洞」更容易是真的透明
 * → 采样恒为 0 → 连续 3 帧 → 触发「重建承载面」→ **重启高德**。
 *
 * ## 闸门规则
 *
 * - 不透明像素（alpha ≥ [OPAQUE_ALPHA_MIN]）占比低于 [OPAQUE_RATIO_MIN]
 *   ⇒ 这一帧判为 **[Frame.BLIND]（采样不可用）**：**不算黑**。
 * - 采样可用时：像素判黑成立 → [Frame.BLACK]，否则 → [Frame.CONTENT]。
 *
 * ## 长黑轮：盲帧**不清零**连续黑帧
 *
 * 旧规则是「盲帧既不算黑、也清零连续黑帧（连续黑必须是连续的）」。
 * 真车实测（导航应用画中画，承载面长时间没有画面）：
 *
 * ```
 * 重新看得见承载面 opaquePct=100 blind=14
 * 状态变化 black=true opaquePct=100 maxLuma=238 avgLuma=32 brightPct=1 streak=1
 * ```
 *
 * 即一段时间里**连续 14 帧（约 42 秒）全是 BLIND**，只在末尾夹了 1 帧 BLACK ——
 * 每来一帧盲帧就把黑帧计数清零 ⇒ 连续黑帧永远凑不满阈值 ⇒ 自愈永不触发 ⇒ 永久黑屏。
 *
 * 「看不见」不是「有画面」的反证：透明洞和真黑在用户眼里都是「没有画面」。
 * 所以盲帧改为**保持**连续黑帧计数（见 [nextBlackStreak]），
 * 而「长时间看不见」本身交给 `PipBlackHeal` 的盲帧超时判据兜底 ——
 * 那里才把它当成黑屏证据，并且只在「窗口不透明 / 镜像路线」这种
 * 盲帧确实代表「没有画面」的配置下才认。
 *
 * 只有真正看得见画面（[Frame.CONTENT]）才把连续黑帧清零。
 *
 * ## BUG-20261202-02：日间白屏 / 夜间黑屏（**空帧**）
 *
 * 用户报：倒车激活 360、向前行驶 360 自动退出之后，导航画中画**日间变白屏、夜间变黑屏**；
 * 偏航重新规划路线时也会出现同样的现象；点左侧全屏按钮把地图全屏再返回才恢复。
 *
 * 两个现象背后是**同一种采样结果**：画中画那块**只剩容器自己的底色**
 * （日间白、夜间黑），承载应用一帧都没画上去。可它既不是 [Frame.BLIND]
 * （窗口缓冲里**是**不透明的实心像素，采样完全可用），也不是 [Frame.BLACK]
 * （日间白帧的亮度接近 255），于是老的 `classify` 把它判成 [Frame.CONTENT] ——
 * 「有画面」，黑屏自愈永远不会触发。**这就是白屏永远不自愈的原因。**
 *
 * 新增 [Frame.BLANK]：**采样可用，但整片只有一个颜色、没有任何结构**
 * （相邻像素亮度差 ≥ [EDGE_LUMA_STEP] 的「边」占比低于 [FLAT_EDGE_RATIO_MAX]，
 * 且整幅亮度跨度不超过 [FLAT_LUMA_SPAN_MAX]）。
 *
 * 为什么「没有结构」是可靠的判据：
 *
 * - 真的承载着应用时，采样区里一定有东西可画（地图路网 / 文字 / 按钮），
 *   64×36 的缩略图里到处都是高对比边界；夜里深色地图的亮路网同样如此，
 *   所以不会被判成空帧（单测里用「深底 + 亮路网」的合成缩略图钉死）；
 * - 没有画面时，窗口缓冲在该位置就是**容器底**（`Skin.flat` 的玻璃面 +
 *   模糊壁纸底图 + 柔光），全是大面积平滑过渡，**没有边**。
 *
 * 白屏（日间）与黑屏（夜间）因此走同一套判据 —— 不再依赖「亮度黑不黑」这个颜色口径。
 *
 * ### 但「黑」不等于「空」：结构才是唯一依据（验收阻断项 2）
 *
 * `isBlackFrame` 有一条「亮像素占比 < 2%」的判据，它会顺手把两种**完全正常**的画面判成 [Frame.BLACK]：
 *
 * - 夜间深色地图：底色 luma≈18、路网 luma≈38 → 亮像素 0%，但**有路网结构**；
 * - `LAYER` 路线下不透明窗口里的黑洞 `0xFF000000`：结构判据可能说「没有结构」，
 *   但那是**采样拿不到应用图层**，不是应用没画（第 130 轮踩过）。
 *
 * 所以空帧计数（[nextBlankStreak]）**只认 [isFeatureless] 的结果**，不认「黑不黑」：
 * 有结构的暗帧一律清零；而「发黑的空帧」在 `PipBlackHeal` 里还要额外过
 * `sawContent` / 渲染路线那道闸（见 [nextBrightBlankStreak] 与
 * `PipBlackHeal.darkBlankCanMeanLost`）。
 *
 * ## 为什么抽成纯逻辑
 *
 * 阈值与「盲帧不计黑、不清零」这条规则是**行为契约**，必须能在 JVM 单测里逐条钉死，
 * 而不是埋在 `PipFrameProbe` 的像素循环里靠人眼读。
 */
object PipSampleGate {

    /**
     * 「不透明像素」的 alpha 下限（0..255，128 ≈ 50%）。
     *
     * 半透明窗口里那个「洞」的 alpha = 0；我们自己的玻璃控件通常在 0.3～0.6，
     * 取 128 能把它们和真正的应用画面区分开。
     */
    const val OPAQUE_ALPHA_MIN = 128

    /**
     * 不透明像素**占比**低于这个值就判「采样不可用」（0.02 = 2%）。
     *
     * 与 `PipFrameProbe` 的亮像素阈值同口径：采样图 64×36 = 2304 像素
     * → 约 46 个不透明像素。窗口缓冲里的透明洞整片都是 alpha=0，
     * 远低于这条线；而真承载面（应用画面）几乎全不透明，远高于它。
     */
    const val OPAQUE_RATIO_MIN = 0.02

    /**
     * 「有结构」的亮度台阶：相邻两个采样像素的亮度差 ≥ 这个值，就算一条「边」。
     *
     * 取 12（0..255）：地图上的路网、文字、POI 图标的对比度远大于它；
     * 而玻璃面 + 模糊壁纸底图那种平滑过渡，相邻像素差通常只有 0～2。
     */
    const val EDGE_LUMA_STEP = 12

    /**
     * 边（见 [EDGE_LUMA_STEP]）的**占比**低于这个值就认为「整片没有结构」（0.02 = 2%）。
     *
     * 采样图 64×36 = 2304 像素，横向 + 纵向共 4482 对比；2% ≈ 90 对。
     *
     * 用仓库里的 226 张 1920×1080 验收截图（`emu-verify/`）按同一算法校准过：
     *
     * | 采样区内容 | 边占比 | 亮度跨度 |
     * |---|---|---|
     * | 真正承载着应用（地图 / 应用界面） | **6.8% ～ 19.3%** | 140 ～ 214 |
     * | 承载面空着（只剩卡面底色 / 纯黑） | **0.0%** | 0 ～ 43 |
     *
     * ⇒ 2% 正好落在这两条带子中间，两侧都有 3 倍以上余量。
     */
    const val FLAT_EDGE_RATIO_MAX = 0.02

    /**
     * 空帧允许的**亮度跨度**上限（`maxLuma - minLuma`，0..255）。
     *
     * 玻璃面自带柔光（上下渐变几十级），模糊壁纸底图也会有缓变；
     * 跨度上限放宽到 72 是为了「只排掉高对比画面，不误伤容器底」。
     * 真正把关的是 [EDGE_LUMA_STEP] 那条「有没有边」；这里只是兜底：
     * 整页都是大渐变（跨度 > 72）时宁可**不判空帧**（保守方向）。
     */
    const val FLAT_LUMA_SPAN_MAX = 72

    /**
     * 一帧的采样判定。
     *
     * @property BLIND 采样不可用（看不见承载面 —— **不是黑**）
     * @property BLANK 采样可用，但**整片没有结构**（= 只剩容器底色，承载应用没有画）
     */
    enum class Frame {
        /** 采样可用，画面有内容（非黑）。 */
        CONTENT,

        /** 采样可用，画面是黑的（像素判黑成立）。 */
        BLACK,

        /** 采样不可用：窗口缓冲在该位置是透明的洞 / 整片半透明。 */
        BLIND,

        /**
         * 采样可用，但**整片只有一个颜色、没有任何结构** —— 画中画只剩容器自己的底色。
         *
         * 日间是白屏、夜间是黑屏，两者是**同一件事的两个配色**（BUG-20261202-02）。
         * 判定见 [isFeatureless]。
         */
        BLANK,
    }

    /** 这个像素算不算「不透明」。 */
    fun isOpaque(alpha: Int): Boolean = alpha >= OPAQUE_ALPHA_MIN

    /**
     * 不透明像素占比（0..1）。
     *
     * @param pixels `ARGB_8888` 像素数组（`Bitmap.getPixels` 的输出）
     */
    fun opaqueRatio(pixels: IntArray): Double {
        if (pixels.isEmpty()) return 0.0
        var opaque = 0
        for (p in pixels) {
            if (isOpaque((p ushr 24) and 0xFF)) opaque++
        }
        return opaque.toDouble() / pixels.size
    }

    /**
     * 把「不透明占比 + 像素判黑」合成一帧判定。
     *
     * **alpha 闸门优先于像素判黑** —— 这一条就是第224轮的核心修复：
     * 看不见时一律 [Frame.BLIND]，绝不落到 [Frame.BLACK]。
     *
     * BUG-20261202-02 起多一道 [Frame.BLANK]：判黑成立优先（夜里容器底本来也是黑的，
     * 那条老判据先命中），否则再看「整片有没有结构」。
     * 顺序不能反 —— 反了会让真黑帧落到 BLANK，丢掉「必须见过画面才认」那道防误判闸。
     *
     * @param opaqueRatio 不透明像素占比（0..1）
     * @param blackByPixels RGB 亮度判黑是否成立（`PipFrameProbe.isBlackFrame`）
     * @param featurelessByPixels 整片没有结构（[isFeatureless]）；默认 false = 不启用这条判据
     */
    fun classify(
        opaqueRatio: Double,
        blackByPixels: Boolean,
        featurelessByPixels: Boolean = false,
    ): Frame = when {
        opaqueRatio < OPAQUE_RATIO_MIN -> Frame.BLIND
        blackByPixels -> Frame.BLACK
        featurelessByPixels -> Frame.BLANK
        else -> Frame.CONTENT
    }

    /**
     * 这一帧的亮度（0..255，BT.601 口径，与 `PipFrameProbe` 的判黑同一套权重）。
     */
    fun luma(pixel: Int): Int {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /**
     * 整片**没有结构**吗？（= 只剩容器底色，承载应用没有画）
     *
     * ## 判法
     *
     * 1. 逐像素与右、下邻居比亮度，差 ≥ [EDGE_LUMA_STEP] 记为一条「边」；
     * 2. 边的占比 ≤ [FLAT_EDGE_RATIO_MAX] 且整幅亮度跨度 ≤ [FLAT_LUMA_SPAN_MAX]
     *    ⇒ 这一帧「没有结构」。
     *
     * ## 为什么用「结构」而不是「颜色」
     *
     * 用户看到的白屏（日间）和黑屏（夜间）**颜色相反**，但本质一样：
     * 那块区域只剩卡面底色，没有应用画面。按颜色判要维护两套阈值，
     * 还要跟日夜换肤联动；按结构判只有一条：**真画面一定有东西**。
     *
     * @param pixels `ARGB_8888` 像素数组（`Bitmap.getPixels` 的输出，行优先）
     * @param width 采样宽（≥ 2）
     * @param height 采样高（≥ 2）
     * @return true = 整片没有结构（空帧）；数组尺寸对不上 / 太小 / 参数非法时返回 false（保守）
     */
    fun isFeatureless(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width < 2 || height < 2) return false
        // 用 Long 比较：width/height 由调用方给，理论上可能很大，`width * height` 会 Int 溢出
        //（生产固定 64×36 不会触发，但这是纯工具函数，边界要稳）。
        if (width.toLong() * height.toLong() > pixels.size.toLong()) return false
        var edges = 0
        var pairs = 0
        var minLuma = 255
        var maxLuma = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val l = luma(pixels[i])
                if (l < minLuma) minLuma = l
                if (l > maxLuma) maxLuma = l
                if (x + 1 < width) {
                    pairs++
                    if (abs(l - luma(pixels[i + 1])) >= EDGE_LUMA_STEP) edges++
                }
                if (y + 1 < height) {
                    pairs++
                    if (abs(l - luma(pixels[i + width])) >= EDGE_LUMA_STEP) edges++
                }
            }
        }
        if (pairs == 0) return false
        val edgeRatio = edges.toDouble() / pairs
        return edgeRatio <= FLAT_EDGE_RATIO_MAX && (maxLuma - minLuma) <= FLAT_LUMA_SPAN_MAX
    }

    /**
     * 连续黑帧的下一步计数。
     *
     * - [Frame.BLACK] → +1；
     * - [Frame.BLIND] → **保持不变**（既不加、也不清零）；
     * - [Frame.CONTENT] → **清零**。
     *
     * ## 为什么盲帧不清零（长黑轮）
     *
     * 真车实测：承载面没有画面时，窗口缓冲在承载面位置是**透明的洞**，
     * 采样恒为 BLIND；而地图加载中的暗帧会零星判成 BLACK。
     * 两者交替时，旧规则（盲帧清零）让连续黑帧恒为 0 → 自愈永不触发。
     *
     * 「看不见」只说明这一帧没有证据，不是「有画面」的证据；
     * 清零只能由真正看得见画面（[Frame.CONTENT]）来做。
     * 「长时间一直看不见」由 `PipBlackHeal` 的盲帧超时判据单独兜底。
     */
    fun nextBlackStreak(previous: Int, frame: Frame): Int = when (frame) {
        Frame.BLACK -> previous + 1
        // 空帧（日间白屏）既不是黑、也不是「有画面」：跟盲帧一样只是「不打断」。
        // 它自己有一条独立计数（见 [nextBlankStreak]），不能混进黑帧计数 ——
        // 否则「先白屏 3 帧、再正常」也会被算成黑屏。
        Frame.BLANK, Frame.BLIND -> previous
        Frame.CONTENT -> 0
    }

    /**
     * 连续**空帧**（整片没有结构）的下一步计数（BUG-20261202-02；验收阻断项 2 修正）。
     *
     * - **看得见 + [featureless] = true** → +1（[Frame.BLANK] 与「很暗的空帧」[Frame.BLACK] 都算）；
     * - **看得见 + [featureless] = false** → **清零**：暗色但**有结构**的地图说明应用在画，
     *   绝不能算空帧（验收实测：底色 luma=18 + 路网 luma=38，`isBlackFrame` 会因为
     *   「亮像素 < 2%」判成 [Frame.BLACK]，但它**有结构** ⇒ 不是空帧）；
     * - [Frame.BLIND]（看不见）→ 保持，理由同 [nextBlackStreak]：那只是「没证据」；
     * - [Frame.CONTENT]（真看见画面）→ 清零。
     *
     * ## 为什么必须把 `featureless` 传进来（不能让 BLACK 无条件 +1）
     *
     * 旧实现「[Frame.BLACK] 一律 +1」有两个洞：
     *
     * 1. **架空 `sawContent` 防误判闸**：`PipBlackHeal` 的空帧判据不要求见过画面，
     *    于是「不透明窗口黑洞 `0xFF000000`」也会在 12 秒后重启正常应用；
     * 2. **误杀暗色有结构地图**：夜间隧道里路网亮度只有 38、亮像素占比 0%，
     *    `isBlackFrame` 会判黑，但它明明有路网 —— 照样被算成空帧。
     *
     * 结构判据（[isFeatureless]）本来是区分「有没有应用画面」的唯一可靠证据，
     * 所以计数只认它，与「黑不黑」无关。
     *
     * 「先空几帧再正常」由阈值兜底（`PipBlackHeal.BLANK_STREAK_LIMIT` 比黑帧多一档），
     * 冷却与分级自愈再兜第二道。
     *
     * @param previous 上一帧的计数
     * @param frame 这一帧的判定
     * @param featureless 这一帧是不是「整片没有结构」（[isFeatureless] 的结果）
     */
    fun nextBlankStreak(previous: Int, frame: Frame, featureless: Boolean): Int = when (frame) {
        // 看不见：没证据，保持（与 nextBlackStreak 同口径）
        Frame.BLIND -> previous
        // 真看见画面：清零
        Frame.CONTENT -> 0
        // 看得见：只有「没有结构」才算空帧；有结构（哪怕整体很暗）说明应用在画 ⇒ 清零
        Frame.BLANK, Frame.BLACK -> if (featureless) previous + 1 else 0
    }

    /**
     * 连续**非黑空帧**（看得见、不黑、但整片没有结构）的下一步计数。
     *
     * 与 [nextBlankStreak] 的区别只有一条：**只认 [Frame.BLANK]**，不算 [Frame.BLACK]。
     *
     * ## 为什么还要单独一条（验收阻断项 2）
     *
     * [Frame.BLACK] 在 `LAYER` 路线（`ActivityView` 独立图层 + 不透明窗口）下可能是
     * **采样拿到的黑洞**，不是「应用没画」—— 第 130 轮就踩过（把正常高德判黑重启）。
     * 所以「发黑的空帧」必须继续遵守 `sawContent` 防误判闸；
     * 而**非黑**的空帧（日间白底）不可能是黑洞，可以免检。
     * 这条计数就是给「免检」那一档用的。
     *
     * - [Frame.BLANK] + featureless → +1；
     * - [Frame.BLIND] → 保持（没证据）；
     * - 其它（含 [Frame.BLACK]、[Frame.CONTENT]）→ 清零。
     */
    fun nextBrightBlankStreak(previous: Int, frame: Frame, featureless: Boolean): Int =
        when (frame) {
            Frame.BLIND -> previous
            Frame.BLANK -> if (featureless) previous + 1 else 0
            else -> 0
        }

    /**
     * 「见过应用画面」的下一步状态（粘性，见 `PipFrameProbe.sawContent`）。
     *
     * 只有 [Frame.CONTENT] 会把标志点亮；[Frame.BLIND] 既不算见过、也不算没见过 ——
     * 保持原值。像素判黑成立的前提仍然是「曾经真的看见过画面」。
     */
    fun nextSawContent(previous: Boolean, frame: Frame): Boolean =
        previous || frame == Frame.CONTENT
}
