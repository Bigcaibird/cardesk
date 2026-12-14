package com.cardesk.launcher.core.media

import java.util.Locale

/**
 * 一行歌词的**锚点**（设计 px）。
 *
 * ## 为什么要有锚点
 *
 * 居中块布局（三行）里，每行的位置是「算出来」的：
 * 先按字号推基线，再把整块平移到中心。
 *
 * 但 KTV 式两行要的是**错落阶梯** —— 当前句贴左边距，
 * 下一句往右下错开。每行的位置是**定死的**，算不出来。
 *
 * 所以给布局加一份「每行的锚点」：
 * [leftX] = 文字**左边缘** x（这一版是左对齐，不是居中），
 * [baselineY] = 文字基线 y。
 *
 * @param leftX 文字左边缘 x（设计 px）
 * @param baselineY 文字基线 y（设计 px）
 */
data class LyricAnchor(val leftX: Float, val baselineY: Float)

// —— KTV 两行的锚点（设计坐标 1920×1080）——
//
// 用户画的示意图：当前句在**左上**、下一句在**右下**，两行一样大、都从左边缘起。
// 下面的具体数值是按实机效果定的（示意图只表示「错落成阶梯」这个关系）。
//
// （用户：「整体左移一点，下面一句的区域尾部对齐胎压卡片的右缘」）：
//   - 两句**一起**左移 34px（当前句 44→10、下一句 776→742），行距不变；
//   - 区域尾部从 1488（行程卡左缘）收到 **1453**（胎压卡右缘）。
//
// （用户看完 4218：「太靠左了，移到右边去」）：
//   - 当前句 10 → **200**（用户最终指定的值：100 又嫌偏左，再往右）；
// 下一句 742 → **776**（错落距离回到的值）；
//   - 区域尾部**保持 1453**（用户没提要动它）——
//     「下面一句的区域尾部对齐胎压卡片的右缘」这条要求继续生效。
//
// 当前句的 x=200：比内容左边距（44）往右不少 ——
// 一度贴到 x=10（用户说「太靠左了」），一路挪到 200（用户指定）。
//
// 注意：所有坐标都是**设计坐标系**（1920×1080）里的值，
// 实际车机屏不是 1920×1080 时，整层内容会等比缩放（`Design.scaleFor`），
// 这里存的还是缩放前的设计值。
const val KTV_CURRENT_LEFT_X = 200f
const val KTV_CURRENT_BASELINE_Y = 552f
const val KTV_NEXT_LEFT_X = 776f
const val KTV_NEXT_BASELINE_Y = 656f

/**
 * 歌词的**字号档**。
 *
 * ## 为什么单独一个对象
 *
 * `LyricLayout` 的枚举项在构造时要用到这些档位，
 * 而 Kotlin 的**伴生对象在枚举项之后才初始化** ——
 * 所以档位不能放在 `LyricLayout` 的伴生对象里（编译期就报
 * "Companion object of enum class is uninitialized here"）。
 * 放在文件级的独立对象里就没这个问题（`const` 是编译期常量，直接内联）。
 */
object LyricSizeTier {
    /** 远档（最外围那行）。 */
    const val FAR = 0

    /** 近档（贴着当前句的那行）。 */
    const val NEAR = 1

    /** 当前句（视觉焦点）。 */
    const val MAIN = 2
}

/**
 * 首页中央大字歌词的**布局**。
 *
 * ## 为什么把它单独拎出来
 *
 * 用户要两种排法：
 *
 * 1. **三行**（默认）：上 1 句 / 当前句 / 下 1 句；
 * 2. **KTV 式两行**：当前句在上、下一句在下 —— 像卡拉OK那样，
 *    唱过的那句往上走掉，屏幕上永远是「正在唱的 + 马上要唱的」这一对。
 *    **两行一样大**（用户要求：不靠字号区分前后句）。
 *
 * 这两种的差别不只是「有几行」：
 * **行序、当前行在哪、每行用哪档字号**全都不一样。
 * 如果这些散落在 `ScenePage` 的绘制代码里，加第三种布局就得把
 * `drawCenterLyric` 再改一遍 —— 而且很容易漏掉某处。
 *
 * 所以这里把「一个布局长什么样」收成一份**纯 Kotlin**的清单：
 * 界面只管按清单画，判定逻辑可以 JVM 单测直接覆盖。
 *
 * ## 行序（slots）
 *
 * [slots] 是**行序**，从最上一行到最下一行，
 * 每项是「这一行相对当前句的偏移」：
 * `-1` = 上一句、`0` = 当前句、`1` = 下一句。
 *
 * 三行布局 = `[-1, 0, 1]`（当前句在中间），KTV 两行布局 = `[0, 1]`（当前句在最上）。
 * 当前行下标由布局自己给，绘制代码不写死。
 *
 * 字号档同理：**当前行不一定是最大档**
 * （三行是「近 / 当前 / 近」，KTV 两行是「近 / 近」—— 两句一样大）。
 */
enum class LyricLayout(
    /** 行数。 */
    val rows: Int,
    /** 当前行在行序里的下标（行序 = 最上 → 最下）。 */
    val currentIndex: Int,
    /** 行序：每行相对当前句的偏移（负 = 上一句，正 = 下一句）。 */
    val slots: IntArray,
    /** 每行的**字号档**（[LyricSizeTier.FAR] / [LyricSizeTier.NEAR] / [LyricSizeTier.MAIN]）。 */
    val sizeTiers: IntArray,
    /**
     * 行距倍数（相对桌面那个基础行距）。
     *
     * 只对**居中块布局**有意义（三行：当前句上下都贴着衬句，用基础行距就够）。
     *
     * **锚定布局**（KTV 两行）不用它 —— 那里的行距由两个锚点之间的距离
     * 定死了，算出来的行距反而会跟锚点打架。
     */
    val gapScale: Float = 1f,
    /**
     * 当前行要不要**加粗**。
     *
     * ## 为什么这个也要由布局决定
     *
     * 粗体在 40px 的中文字上**看起来比常规字大一号**
     * （笔画更粗 → 视觉上更"大"）。
     * 用户要求 KTV 两行「前后句保持大小一样」——
     * 光把字号调成一样还不够，粗体带来的视觉差也要去掉。
     *
     * 所以 KTV 两行：**同字号 + 同字重**，
     * 当前句只靠**颜色**（青色逐字擦除 + 亮色）和**位置**（在上面）认出来。
     *
     * 三行布局的当前句本来就是唯一的大字号（56px），
     * 加粗跟它的大字号是一致的，就保持粗体。
     */
    val boldCurrent: Boolean = true,
    /**
     * 每一行的**锚点**（按行序，与 [slots] 顺序一致）。
     *
     * - `null` = 走「整块居中」算法（三行布局：基线算出来，再把整块平移到中心）；
     * - 非 `null` = 每行**独立定位**（KTV 两行的错落阶梯：位置定死，不算）。
     *
     * 锚定布局下 [gapScale] 不参与计算（行距已经由锚点之间的距离定死了）。
     */
    val anchors: Array<LyricAnchor>? = null,
    /**
     * 两行**成对**推进：屏幕上这一对两句都唱完，才换成下一对。
     *
     * 每一句都**留在自己的行位上**唱完（第二句也在原位逐字擦除），
     * 而不是「唱完一句就把下一句顶到第一行」——
     * 那样第二句永远轮不到逐字效果。
     *
     * 成对时 [slots] / [currentIndex] 不再决定取哪几句：
     * 这一对是「句子下标 偶数 / 奇数」两行，正在唱的那句落在它自己的行位上。
     */
    val pairwise: Boolean = false,
) {

    /**
     * **三行**（默认）：上 1 句 / 当前句 / 下 1 句。
     *
     * 字号沿用原来五行里的「近 / 当前 / 近」三档（40 / 56 / 40）——
     * 用户说「大小保持不变」，所以这里只减行数、不动字号。
     */
    THREE(
        rows = 3,
        currentIndex = 1,
        slots = intArrayOf(-1, 0, 1),
        sizeTiers = intArrayOf(LyricSizeTier.NEAR, LyricSizeTier.MAIN, LyricSizeTier.NEAR),
        boldCurrent = true,
    ),

    /**
     * **KTV 式两行**：**成对推进**（[pairwise]）—— 这一对两句都唱完，才换成下一对。
     *
     * 第一句在左上、第二句在右下，两句都**留在自己的行位上**唱完：
     * 唱完第一句后它留在原位变淡，第二句就在右下那一行开始逐字擦除，
     * 两句都唱完才整体换成后面两句。
     *
     * （原来是「当前句 + 下一句」的滑动窗口：唱完第一句就把第二句顶到第一行，
     * 第二句永远轮不到逐字效果 —— 用户要求改成成对。）
     *
     * **两行字号一样大**（都是「近档」40px）——
     * 这是用户明确要求的：「前后句保持大小一样，不需要区分前后句大小」。
     *
     * ## 为什么当前行不再用最大字号
     *
     * 原来这版是「当前句 56px + 下一句 40px」，看上去一粗一细。
     * 用户要的是**两句一样大**，所以两行都降到衬句那一档 ——
     * **靠颜色和逐字擦除区分当前句，不靠字号**。
     *
     * 当前句靠**颜色 + 位置**认出来：青色逐字擦除（已唱到的部分是青色）
     * + 逐字发光。字重不加粗 ——
     * 40px 的粗体中文字视觉上比常规字大一号，
     * 那样就又变成「上下不一样大」了。
     *
     * ## 位置：错落阶梯（不是居中）
     *
     * 用户画的示意图是「第一句在左上、第二句在右下」，
     * 两行从各自的**左边缘**起排（不是居中）。
     * 所以这一版不用「整块居中」那套算法，
     * 改用 [anchors] 给每行一个固定锚点。
     *
     * 具体坐标见文件顶部的 [KTV_CURRENT_LEFT_X] 等常量。
     */
    KTV(
        rows = 2,
        currentIndex = 0,
        slots = intArrayOf(0, 1),
        sizeTiers = intArrayOf(LyricSizeTier.NEAR, LyricSizeTier.NEAR),
        boldCurrent = false,
        anchors = arrayOf(
            // 行 0 = 这一对的第一句（贴左边距，在上面）
            LyricAnchor(KTV_CURRENT_LEFT_X, KTV_CURRENT_BASELINE_Y),
            // 行 1 = 这一对的第二句（往右下错开）
            LyricAnchor(KTV_NEXT_LEFT_X, KTV_NEXT_BASELINE_Y),
        ),
        pairwise = true,
    ),

    /**
     * **词板**（folia 的 machi boardLayout）：一句歌词自动排成 1–3 行、字尽量大，
     * 逐字从左往右扫亮 —— 像屋顶的广告塔。
     *
     * 行数、字号、每个字的落点全由 [FoliaBoardLayout] 现算，
     * 这里只给「单句、居中」这一层壳。
     */
    BOARD(
        rows = 1,
        currentIndex = 0,
        slots = intArrayOf(0),
        sizeTiers = intArrayOf(LyricSizeTier.MAIN),
        boldCurrent = true,
    ),

    /**
     * **环形**（folia 的 claddagh）：当前句铺在扁椭圆环的前沿、下一句在对面，
     * 唱到哪个字环就转到哪个字；离焦点越远越小、越淡、越糊。
     */
    RING(
        rows = 1,
        currentIndex = 0,
        slots = intArrayOf(0),
        sizeTiers = intArrayOf(LyricSizeTier.MAIN),
        boldCurrent = true,
    ),

    /**
     * **云阶**（folia 的 partita）：一句歌词切成故意不等长的几段竖着堆起来，
     * 每段左右交错、缩放与倾角各不相同。
     */
    STAGGER(
        rows = 1,
        currentIndex = 0,
        slots = intArrayOf(0),
        sizeTiers = intArrayOf(LyricSizeTier.MAIN),
        boldCurrent = true,
    ),

    /**
     * **落点**（folia 的 cadenza）：一句歌词按词拆成片段，主角词放大居中，
     * 其余词被推开并螺旋避让；唱到的词发光放大，唱完的词带着倾角向外漂走。
     */
    CADENZA(
        rows = 1,
        currentIndex = 0,
        slots = intArrayOf(0),
        sizeTiers = intArrayOf(LyricSizeTier.MAIN),
        boldCurrent = true,
    ),

    /**
     * **花火**（folia 的 hanabi 文字层）：每句按种子在弧形 / 错落 / 斜带三种排法间轮换，
     * 入场、强调、退场各有一套姿态（弹入、扫光、上升消散等）。
     */
    HANABI(
        rows = 1,
        currentIndex = 0,
        slots = intArrayOf(0),
        sizeTiers = intArrayOf(LyricSizeTier.MAIN),
        boldCurrent = true,
    ),
    ;

    /** 持久化用的键（`scene_lyric_layout`）。 */
    val key: String get() = name.lowercase(Locale.US)

    /** 设置页里给用户看的名字。 */
    val label: String get() = when (this) {
        THREE -> "三行"
        KTV -> "KTV 两行"
        BOARD -> "词板"
        RING -> "环形"
        STAGGER -> "云阶"
        CADENZA -> "落点"
        HANABI -> "花火"
    }

    /** 一句话说明这个布局长什么样（设置页的提示文案）。 */
    val hint: String get() = when (this) {
        THREE -> "上一句 / 当前句 / 下一句"
        KTV -> "两句成对出现：第一句在左上、第二句在右下，两句都唱完才换下一对"
        BOARD -> "一句歌词自动排成 1–3 行、字尽量大，逐字从左往右扫亮"
        RING -> "当前句在椭圆环前沿、下一句在对面，唱到哪个字环就转到哪个字"
        STAGGER -> "一句歌词切成不等长的几段竖着堆起来，每段左右交错"
        CADENZA -> "主角词放大居中，其余词被推开并螺旋避让；唱完的词带着倾角向外漂走"
        HANABI -> "每句在弧形 / 错落 / 斜带三种排法间轮换，入场、强调、退场各有姿态"
    }

    /**
     * 设置页里关于**位置**的那句说明。
     *
     * 三行是「整块居中」—— 调字号整块跟着缩放但中心不动；
     * KTV 两行是「错落阶梯」—— 位置本来就是定死的，调字号不动。
     * 两种布局的这句话不一样，所以由布局自己给。
     */
    val positionHint: String get() = when (this) {
        // 加了位置调整滑杆，所以「居中 / 定死」都要说清楚
        // 「调字号时不变，但可以用滑杆整块挪」。
        THREE -> "歌词块居中，调大调小都不会往一边偏；整块位置可以用下面的滑杆挪。"
        KTV -> "两行错落成阶梯：第一句贴左边在左上，第二句往右下错开；整块位置可以用下面的滑杆挪。"
        BOARD -> "词板居中排布，行数与字号自动算；整块位置可以用下面的滑杆挪。"
        RING -> "环心居中；整块位置可以用下面的滑杆挪。"
        STAGGER -> "云阶居中排布，每段左右交错；整块位置可以用下面的滑杆挪。"
        CADENZA -> "整句围绕主角词散开；整块位置可以用下面的滑杆挪。"
        HANABI -> "文字层居中排布，排法按句轮换；整块位置可以用下面的滑杆挪。"
    }

    companion object {
        /**
         * 按持久化的键取布局。
         *
         * 认不出来（老设备、键被手改过、以后加了新布局但 App 是老的）
         * 一律回**三行** —— 那是默认形态，不该因为一个脏键就让歌词整块不显示。
         */
        fun fromKey(key: String?): LyricLayout {
            if (key.isNullOrBlank()) return THREE
            val k = key.trim().lowercase(Locale.US)
            return values().firstOrNull { it.key == k } ?: THREE
        }
    }
}
