package com.cardesk.launcher.core.dock

/**
 * 全局 Dock 窗口几何（第三百二十五轮，纯函数）。
 *
 * ## 为什么单独抽出来
 *
 * 窗口几何只有两种态：
 *
 * | 态 | 尺寸 / 位置 |
 * | --- | --- |
 * | **正常态** | 整条 `[0, h-条高][屏宽, h]`（1920×1080 上 = `[0,968][1920,1080]`） |
 * | **收起态** | 屏幕最底部 [COLLAPSED_STRIP_PX] 高的一条窄透明条（只接上滑） |
 *
 * 第三百二十五轮之前，`GlobalDockService.applyDockVisible()` 用 **`collapsed` 布尔**
 * 判断「要不要还原几何」。可这个布尔会被隐藏路径提前清掉：
 *
 * ```
 * 沉浸 App 前台 → 收起（24px，collapsed=true）
 *   → 按 Home 回桌面：这一帧 homeForeground 已 true、沉浸标记还没刷新
 *     → want=false、collapseNow=false、blankNow=false
 *     → applyDockVisible(false)：collapsed 被清零，几何没还原
 *   → 下一 tick 沉浸标记刷新 → want=true → applyDockVisible(true)
 *     → wasCollapsed=false ⇒ 不调 applyGeometry ⇒ 窗口永久停在 24px
 * ```
 *
 * 于是底部 112px 里只有 24px 是 CarDesk 的 Dock，其余 88px 露出原车
 * `CarNavigationBar`（用户实车反馈「dock 栏异常」，诊断包里 `dumpsys window`
 * 实测 `CarDesk 全局 Dock: mFrame=[0,1056][1920,1080]`）。
 *
 * 结论：**判据要用几何本身，不能用那个布尔** —— 窗口几何不会说谎。
 * 这里把「什么算正常态」写成纯函数，JVM 单测锁死（[DockGeometryTest]）。
 */
object DockGeometry {

    /**
     * 收起态只占屏幕最底部这么高的一条（px）：其余高度还回给 App。
     *
     * 第205轮第一版把整条 112px 都留成透明窗口，结果 App 底部那 112px
     * 看得见、摸不着（触摸全被我们吃掉）—— 用户实测反馈。现在只留这一条。
     */
    const val COLLAPSED_STRIP_PX = 24

    /** 正常态条高（px）：与 [DockBottomProbe.dockBarHeightPx] 同一套公式。 */
    fun barHeightPx(screenWidth: Int): Int = DockBottomProbe.dockBarHeightPx(screenWidth)

    /** 正常态顶边 y（px）：贴屏幕底，高度 = [barHeightPx]。 */
    fun fullTopY(screenWidth: Int, screenHeight: Int): Int =
        DockBottomProbe.dockTopY(screenHeight, screenWidth)

    /** 收起态顶边 y（px）：贴屏幕最底，只剩 [COLLAPSED_STRIP_PX] 高。 */
    fun collapsedTopY(screenHeight: Int): Int = screenHeight - COLLAPSED_STRIP_PX

    /**
     * 窗口几何是否**已经是正常态**。
     *
     * 只要不是（收起态窄条、或任何被别的路径改坏的尺寸 / 位置），
     * 重新显示前都必须调 `applyGeometry()` 还原。
     */
    fun isFullGeometry(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean {
        if (width != screenWidth) return false
        if (height != barHeightPx(screenWidth)) return false
        if (x != 0) return false
        return y == fullTopY(screenWidth, screenHeight)
    }
}
