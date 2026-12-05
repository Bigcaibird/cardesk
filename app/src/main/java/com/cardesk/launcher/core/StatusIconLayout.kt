package com.cardesk.launcher.core

/**
 * 状态栏连接图标的**绘制几何**（Phase 1，纯逻辑，可 JVM 单测）。
 *
 * 绘制层（`ShellStatusBar`）按 **26×26** 的内部坐标系硬编码路径，
 * 再用 `size / [ICON_BASE]` 统一缩放到 [ICON]。这里只放不依赖 `android.graphics`
 * 的常量与计算，把下面几件容易「画着画着就溢出」的事钉死在单测里：
 *
 * 1. WiFi 弧段数（0..4 格，读不到不画弧）；
 * 2. 热点角标文案（0 台 / 读不到都不画，>99 截成 `99+`）；
 * 3. 角标外框（右对齐到图标右边缘，宽度不超过一个图标格，不压相邻图标）。
 */
object StatusIconLayout {

    /**
     * 连接图标实际绘制边长（px）。
     *
     * 第三百三十七轮：25 → 30（用户要求「状态栏图标再放大一些」）。
     */
    const val ICON: Float = 30f

    /** 图标内部坐标系的基准边长。 */
    const val ICON_BASE: Float = 26f

    /**
     * 相邻连接图标之间的距离（px）。
     *
     * 第三百三十七轮：16 → 19（跟图标一起放大，避免大图标挤在一起）。
     */
    const val ICON_GAP: Float = 19f

    /** WiFi 最多 4 段弧（0..4 格）。 */
    const val WIFI_ARC_MAX: Int = 4

    /**
     * WiFi 弧段数。
     *
     * - 读不到（[SystemStatusPolicy.LEVEL_UNKNOWN] 及一切负数）→ 0（只画弱色圆点）；
     * - 0..4 → 原值；
     * - >4 → 截到 4（不画第五段）。
     */
    fun wifiArcCount(level: Int): Int =
        if (level < 0) 0 else level.coerceAtMost(WIFI_ARC_MAX)

    /**
     * 热点角标字号（内部坐标）。
     *
     * 第三百三十七轮：10.5 → 11.5 —— 图标放大到 30px 后，
     * 乘 `ICON / ICON_BASE`（30/26≈1.15）落地约 13.3px（原来 10.1px）。
     *
     * ⚠️ **不能再大了**：角标压在图标右上角，「99+」三个字符很宽，
     * 再大就会蹭到左上那个圆角方环（内部坐标 x2.2..13.6）。
     */
    const val BADGE_TEXT_SIZE: Float = 11.5f

    /**
     * 角标外框下沿（内部坐标）。
     *
     * 文字基线 = [BADGE_BOTTOM] - `Paint.descent()`，所以数字整体落在这条线以上；
     * 该值刻意小于热点图标的机身上沿（11.4），避免压住图标本体。
     *
     * 第三百三十七轮：10.8 → 10.2（角标字号变大后往上收一点，
     * 让「99+」不蹭到左上角的圆角方环）。
     */
    const val BADGE_BOTTOM: Float = 10.2f

    /**
     * 热点角标文案。
     *
     * - [SystemStatusPolicy.CLIENT_UNKNOWN]（读不到）或 0 台 → `null`：**不画角标**，
     *   不编造「0」；
     * - 1..99 → 数字本身；
     * - >99 → `99+`：最多 3 个字符，保证 25px 图标区内不溢出。
     */
    fun hotspotBadgeText(clients: Int): String? = when {
        clients <= 0 -> null
        clients <= 99 -> clients.toString()
        else -> "99+"
    }

    /**
     * 角标外框（内部坐标，**右对齐**到图标右边缘）。
     *
     * 右边缘固定在 [ICON_BASE]，文字往左长；最多 3 个字符（`99+`）时
     * 实际宽度约 19px，仍在 26px 的图标格内，因此不会压到左边的相邻图标。
     * 万一量出更宽的文本（异常字体/超大字号），宽度也截到 [ICON_BASE]、
     * 左沿贴到 0，保证不越出图标格。
     *
     * @param textWidth 绘制层 `Paint.measureText` 量出来的文字宽度
     */
    fun hotspotBadgeBox(textWidth: Float): BadgeBox {
        val width = textWidth.coerceIn(0f, ICON_BASE)
        return BadgeBox(
            left = ICON_BASE - width,
            top = 0f,
            right = ICON_BASE,
            bottom = BADGE_BOTTOM,
        )
    }

    /** 角标外框（内部坐标）。 */
    data class BadgeBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }
}
