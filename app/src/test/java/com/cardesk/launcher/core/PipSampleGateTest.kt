package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画中画采样 alpha 闸门（[PipSampleGate]）单测（第224轮，纯逻辑）。
 *
 * 背景（用户第224轮报的现象）：**导入视频壁纸后，画中画的高德跑回首页**。
 *
 * 根因之一是「看不见」被当成了「黑」：
 * `ActivityView` 内部是 `SurfaceView`（独立 SurfaceFlinger 图层），
 * 窗口缓冲在承载面位置是**透明的洞**（alpha=0、RGB=0）。
 * 视频壁纸把窗口切成 `TRANSLUCENT` 后，采样恒为 0 → 连续 3 帧判黑
 * → 重建承载面 → 重启高德。
 *
 * 这一组用例把「**看不见 ≠ 黑**」这条契约逐条钉死：
 * 1. 全透明 ⇒ BLIND，**不累加**连续黑帧；长黑轮起也**不清零**（见下）；
 * 2. 不透明且很暗 ⇒ BLACK，连续 3 帧累积到阈值；
 * 3. 不透明且有内容 ⇒ CONTENT，清零；
 * 4. 「黑 → 看不见 → 黑」的连续黑帧**照常累积**（长黑轮修复：
 *    旧规则「盲帧清零」导致承载面长期没有画面时永远凑不满 3 帧、自愈永不触发）。
 *
 * ## 长黑轮（真车：画中画长时间黑屏不自愈）
 *
 * 承载面没有画面时，窗口缓冲在承载面位置是**透明的洞** ⇒ 采样的第一表现
 * 是 BLIND 而不是黑帧（真车 42 秒里连续 14 帧全盲，只在末尾夹 1 帧黑）。
 * 「看不见」不是「有画面」的反证：洞和黑在用户眼里都是没画面。
 * 所以清零只由**真正看见画面**（CONTENT）做，盲帧保持原计数不动。
 * 盲帧单独还有一条超时兜底，在 [com.cardesk.launcher.ui.pip.PipBlackHeal] 里。
 */
class PipSampleGateTest {

    // ---------------------------------------------------------------- 常量口径

    @Test
    fun `不透明 alpha 阈值是 128`() {
        assertEquals(
            "阈值变了就会改变「半透明控件算不算画面」的判定，必须显式确认",
            128,
            PipSampleGate.OPAQUE_ALPHA_MIN,
        )
        assertTrue("127 半透明，不算不透明", !PipSampleGate.isOpaque(127))
        assertTrue("128 正好一半，算不透明", PipSampleGate.isOpaque(128))
        assertTrue("255 完全不透明", PipSampleGate.isOpaque(255))
        assertFalse("0 完全透明", PipSampleGate.isOpaque(0))
    }

    @Test
    fun `不透明占比阈值是百分之二`() {
        assertEquals(
            "64×36 = 2304 像素 → 约 46 个；透明洞整片 alpha=0，远低于这条线",
            0.02,
            PipSampleGate.OPAQUE_RATIO_MIN,
            1e-9,
        )
    }

    // ---------------------------------------------------------------- 占比计算

    @Test
    fun `全透明像素数组的占比是 0`() {
        val pixels = IntArray(64 * 36) { 0x00000000 }
        assertEquals(0.0, PipSampleGate.opaqueRatio(pixels), 1e-9)
    }

    @Test
    fun `全不透明像素数组的占比是 1`() {
        val pixels = IntArray(64 * 36) { 0xFF000000.toInt() }
        assertEquals(1.0, PipSampleGate.opaqueRatio(pixels), 1e-9)
    }

    @Test
    fun `空数组不会崩且占比为 0`() {
        assertEquals(0.0, PipSampleGate.opaqueRatio(IntArray(0)), 1e-9)
    }

    @Test
    fun `刚好一百个不透明像素的占比是一半`() {
        val pixels = IntArray(200) { i ->
            if (i < 100) 0xFF123456.toInt() else 0x00123456
        }
        assertEquals(0.5, PipSampleGate.opaqueRatio(pixels), 1e-9)
    }

    // ---------------------------------------------------------------- 帧判定

    @Test
    fun `全透明一律判采样不可用 即使像素判黑成立`() {
        // 第224轮的核心：判黑只看 RGB 时这里是 black=true（RGB 全 0）；
        // 闸门必须把它拦成 BLIND，否则就会重建承载面、重启高德。
        assertEquals(
            "透明洞与纯黑在 RGB 上同数据 —— 但看不见不等于黑",
            PipSampleGate.Frame.BLIND,
            PipSampleGate.classify(opaqueRatio = 0.0, blackByPixels = true),
        )
    }

    @Test
    fun `不透明且很暗判黑`() {
        assertEquals(
            "真正能看见画面、且画面确实黑 → 才允许判黑",
            PipSampleGate.Frame.BLACK,
            PipSampleGate.classify(opaqueRatio = 1.0, blackByPixels = true),
        )
    }

    @Test
    fun `不透明且有内容判有画面`() {
        assertEquals(
            PipSampleGate.Frame.CONTENT,
            PipSampleGate.classify(opaqueRatio = 1.0, blackByPixels = false),
        )
    }

    @Test
    fun `占比刚好压在阈值上按可见处理`() {
        // classify 用的是 `< OPAQUE_RATIO_MIN`，等于阈值算可见（保守：别轻易判盲）。
        assertEquals(
            PipSampleGate.Frame.BLACK,
            PipSampleGate.classify(
                opaqueRatio = PipSampleGate.OPAQUE_RATIO_MIN,
                blackByPixels = true,
            ),
        )
    }

    @Test
    fun `占比略低于阈值算不可用`() {
        assertEquals(
            PipSampleGate.Frame.BLIND,
            PipSampleGate.classify(
                opaqueRatio = PipSampleGate.OPAQUE_RATIO_MIN - 1e-6,
                blackByPixels = true,
            ),
        )
    }

    // ---------------------------------------------------------------- 连续黑帧

    @Test
    fun `连续黑帧只在判黑时累加`() {
        assertEquals(1, PipSampleGate.nextBlackStreak(0, PipSampleGate.Frame.BLACK))
        assertEquals(2, PipSampleGate.nextBlackStreak(1, PipSampleGate.Frame.BLACK))
        assertEquals(3, PipSampleGate.nextBlackStreak(2, PipSampleGate.Frame.BLACK))
    }

    @Test
    fun `采样不可用不清零连续黑帧`() {
        assertEquals(
            "长黑轮：承载面没有画面时窗口缓冲是透明的洞 ⇒ 盲帧与黑帧是同一件事的两种采样结果，" +
                "清零只该由「真看见画面」做；否则中途夹一帧盲帧就永远凑不满 3 帧",
            2,
            PipSampleGate.nextBlackStreak(2, PipSampleGate.Frame.BLIND),
        )
        assertEquals(
            "盲帧也不会把计数往上加（它只是「不打断」）",
            0,
            PipSampleGate.nextBlackStreak(0, PipSampleGate.Frame.BLIND),
        )
    }

    @Test
    fun `有画面会清零连续黑帧`() {
        assertEquals(0, PipSampleGate.nextBlackStreak(2, PipSampleGate.Frame.CONTENT))
    }

    @Test
    fun `黑 盲 交替也能累积到触发阈值`() {
        // 长黑轮的真车序列：黑帧与「看不见」交替出现
        //（42 秒里 14 帧全盲，末尾只夹了 1 帧黑，亮像素占比 1% 卡在 2% 阈值边）。
        var streak = 0
        repeat(10) {
            streak = PipSampleGate.nextBlackStreak(streak, PipSampleGate.Frame.BLACK)
            streak = PipSampleGate.nextBlackStreak(streak, PipSampleGate.Frame.BLIND)
        }
        assertEquals("盲帧不清零 ⇒ 交替出现时照样每帧黑都算，累积到 10", 10, streak)
        assertTrue("必须能到触发阈值 3 帧以上", streak >= 3)
    }

    // ---------------------------------------------------------------- 见过画面

    @Test
    fun `只有有内容才算见过画面`() {
        assertTrue(PipSampleGate.nextSawContent(false, PipSampleGate.Frame.CONTENT))
        assertFalse(
            "黑帧不算见过画面",
            PipSampleGate.nextSawContent(false, PipSampleGate.Frame.BLACK),
        )
        assertFalse(
            "看不见也不算见过画面（不能把它当证据）",
            PipSampleGate.nextSawContent(false, PipSampleGate.Frame.BLIND),
        )
    }

    @Test
    fun `见过画面之后是粘性的`() {
        assertTrue(PipSampleGate.nextSawContent(true, PipSampleGate.Frame.BLACK))
        assertTrue(PipSampleGate.nextSawContent(true, PipSampleGate.Frame.BLIND))
    }

    // ---------------------------------------------------------------- 空帧判据（BUG-20261202-02）
    //
    // 用户报：倒车 360 退出 / 偏航重算之后，导航画中画**日间白屏、夜间黑屏**，
    // 点全屏再返回才恢复。白屏这块只剩卡面底色：不透明、亮、整片没有结构 ——
    // 老判据（黑 / 盲）全都够不着，被当成「有画面」⇒ 自愈永不触发。
    // 这一组把「没有结构 = 没有画面」这条契约钉死。

    /** 造一张 `w×h` 的采样图（`gray` 或 `gray(x,y)`）。 */
    private fun frame(w: Int = 64, h: Int = 36, gray: (Int, Int) -> Int): IntArray =
        IntArray(w * h) { i ->
            val v = gray(i % w, i / w).coerceIn(0, 255)
            0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
        }

    @Test
    fun `整片纯白的采样图判为空帧`() {
        val pixels = frame { _, _ -> 255 }
        assertTrue(
            "日间白屏就是这个形态：不透明、亮、一点结构都没有",
            PipSampleGate.isFeatureless(pixels, 64, 36),
        )
        assertEquals(
            "空帧不能被当成「有画面」—— 它正是用户看到的白屏",
            PipSampleGate.Frame.BLANK,
            PipSampleGate.classify(
                opaqueRatio = 1.0,
                blackByPixels = false,
                featurelessByPixels = true,
            ),
        )
    }

    @Test
    fun `整片纯黑仍优先判黑 不走空帧`() {
        // 夜间容器底是黑的：老的黑帧判据先命中（它带着「必须见过画面」的防误判闸），
        // 不能因为「也符合空帧」就改走空帧分支。
        assertEquals(
            PipSampleGate.Frame.BLACK,
            PipSampleGate.classify(
                opaqueRatio = 1.0,
                blackByPixels = true,
                featurelessByPixels = true,
            ),
        )
    }

    @Test
    fun `卡面底色那种平滑渐变也算空帧`() {
        // 玻璃面 + 模糊壁纸底图：整片是缓变（相邻差 1~2），没有任何边界。
        val pixels = frame { x, _ -> 232 + x / 16 }
        assertTrue(PipSampleGate.isFeatureless(pixels, 64, 36))
    }

    @Test
    fun `地图那种有路网文字的采样图不算空帧`() {
        // 模拟缩略图里的地图：深底 + 亮路网 / 文字块（大量高对比边界）。
        val pixels = frame { x, y ->
            if ((x + y) % 3 == 0 || x % 7 == 0) 235 else 32
        }
        assertFalse(
            "真承载画面一定有结构（路网/文字/图标），绝不能判成空帧",
            PipSampleGate.isFeatureless(pixels, 64, 36),
        )
        assertEquals(
            PipSampleGate.Frame.CONTENT,
            PipSampleGate.classify(
                opaqueRatio = 1.0,
                blackByPixels = false,
                featurelessByPixels = false,
            ),
        )
    }

    @Test
    fun `只有一两个像素的微小噪点仍算空帧`() {
        val pixels = frame { x, y -> if (x == 10 && y == 10) 255 else 240 }
        assertTrue(
            "模拟器/压缩带来的零星噪点不该把「没有画面」洗成「有画面」",
            PipSampleGate.isFeatureless(pixels, 64, 36),
        )
    }

    @Test
    fun `亮度跨度太大的平滑过渡不算空帧`() {
        // 跨度超过 FLAT_LUMA_SPAN_MAX 的缓变：可能是应用自己画的整页渐变，
        // 判空帧会误伤 —— 保守方向是「不判」。
        val pixels = frame { x, _ -> x * 255 / 63 }
        assertFalse(PipSampleGate.isFeatureless(pixels, 64, 36))
    }

    @Test
    fun `采样图太小或尺寸对不上时保守返回 false`() {
        assertFalse(
            "1 像素没有邻居，谈不上结构 —— 不判空",
            PipSampleGate.isFeatureless(IntArray(1), 1, 1),
        )
        assertFalse(
            "数组比 w×h 小：参数不对，宁可不动",
            PipSampleGate.isFeatureless(IntArray(10) { 0xFFFFFFFF.toInt() }, 64, 36),
        )
    }

    @Test
    fun `空帧计入连续空帧 但不计入连续黑帧`() {
        assertEquals(1, PipSampleGate.nextBlankStreak(0, PipSampleGate.Frame.BLANK, true))
        assertEquals(2, PipSampleGate.nextBlankStreak(1, PipSampleGate.Frame.BLANK, true))
        assertEquals(
            "空帧不是黑帧：白屏不能把「连续黑帧」顶上去（那是另一条判据）",
            2,
            PipSampleGate.nextBlackStreak(2, PipSampleGate.Frame.BLANK),
        )
        assertEquals(
            "真看见画面才清零",
            0,
            PipSampleGate.nextBlankStreak(3, PipSampleGate.Frame.CONTENT, false),
        )
        assertEquals(
            "看不见（盲帧）只是没证据，不清零",
            3,
            PipSampleGate.nextBlankStreak(3, PipSampleGate.Frame.BLIND, false),
        )
        assertEquals(
            "夜间黑屏也属于「整片没有结构」，空帧计数照常累加",
            3,
            PipSampleGate.nextBlankStreak(2, PipSampleGate.Frame.BLACK, true),
        )
    }

    // ------------------------------------------------- 验收阻断项 2：黑 != 空，结构才算数

    /**
     * 验收实测的形状：夜间隧道里底色 luma≈18、路网 luma≈38。
     *
     * `isBlackFrame` 有一条「亮像素（luma ≥ 48）占比 < 2%」——这种图会判成 [Frame.BLACK]，
     * 但它**明明有路网结构**。空帧计数只能认结构，不能认「黑」。
     */
    @Test
    fun `暗色有结构的地图帧不累加空帧`() {
        assertEquals(
            "有结构 ⇒ 应用在画 ⇒ 空帧计数必须清零（否则会误杀正常夜间地图）",
            0,
            PipSampleGate.nextBlankStreak(3, PipSampleGate.Frame.BLACK, featureless = false),
        )
        assertEquals(
            "非黑空帧计数同理：黑帧一律不算（它是另一档，要过 sawContent/路线闸）",
            0,
            PipSampleGate.nextBrightBlankStreak(3, PipSampleGate.Frame.BLACK, featureless = false),
        )
    }

    @Test
    fun `整片真的没有结构的黑帧仍算空帧`() {
        // 夜间容器底（0xA8161B22 之类）：会命中 isBlackFrame 的「亮像素 < 2%」，
        // 但整片没有结构 ⇒ 这就是「应用没画」，计数要照常累加。
        assertEquals(
            3,
            PipSampleGate.nextBlankStreak(2, PipSampleGate.Frame.BLACK, featureless = true),
        )
    }

    @Test
    fun `连续非黑空帧单独计数`() {
        assertEquals(1, PipSampleGate.nextBrightBlankStreak(0, PipSampleGate.Frame.BLANK, true))
        assertEquals(2, PipSampleGate.nextBrightBlankStreak(1, PipSampleGate.Frame.BLANK, true))
        assertEquals(
            "发黑的空帧不算「非黑空帧」—— 那一档必须过 sawContent/路线闸，不能靠它免检",
            0,
            PipSampleGate.nextBrightBlankStreak(2, PipSampleGate.Frame.BLACK, featureless = true),
        )
        assertEquals(
            "真看见画面 → 清零",
            0,
            PipSampleGate.nextBrightBlankStreak(2, PipSampleGate.Frame.CONTENT, false),
        )
        assertEquals(
            "看不见（盲帧）只是没证据，不清零",
            2,
            PipSampleGate.nextBrightBlankStreak(2, PipSampleGate.Frame.BLIND, false),
        )
    }

    @Test
    fun `空帧不算见过画面`() {
        assertFalse(
            "空帧里没有应用画面，不能给像素判黑发通行证",
            PipSampleGate.nextSawContent(false, PipSampleGate.Frame.BLANK),
        )
    }
}
