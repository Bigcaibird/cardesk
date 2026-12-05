package com.cardesk.launcher.core

/**
 * 状态栏连接类图标的**显示规则**（第138轮，**纯逻辑**，可 JVM 单测）。
 *
 * ## 之前是什么状态
 *
 * 状态栏右侧的四个连接图标（蜂窝 / WiFi / 热点 / 蓝牙）是**画上去就一直在那**的 ——
 * 不管车机连没连 WiFi、热点开没开、蓝牙开没开、4G 有没有信号，
 * 四个图标**永远同时亮着**。用户说「图标显示不太准确」指的就是这个。
 *
 * ## 规则从哪来
 *
 * 对齐参考工程 UNI 的状态栏右端图标槽（`system_status_row.dart` +
 * 原生 `SystemStatusAdapter`）。它的规则是这几条：
 *
 * 1. **蜂窝信号**：**常显** —— 车机自己始终有一条 4G 链路，
 *    连了 WiFi 也不该让蜂窝图标消失（Phase 1 改；见 [SignalState]）；
 * 2. **热点**：开启才显示；**与 WiFi 互斥**（UNI 是 `if (hotspot) … else if (wifi)`）；
 *    只有**有设备连入**才用强调色，并显示设备数角标（读不到就不显示角标，不编造）；
 * 3. **WiFi**：**已连接**才显示，图标按信号等级分档；
 * 4. **蓝牙**：`已知` **且** `已开启` 才显示，**已连接**用强调色。
 *
 * ## 与 UNI 的一处刻意不同
 *
 * UNI 的 WiFi 等级读不到时（`-1`）会**按满格画**（`?? 4`）。
 * 我们的口径一直是「**读不到就不猜**」——
 * 所以这里把「等级未知」原样传出去（[LEVEL_UNKNOWN]），
 * 由绘制层画成**弱色的空图标**，而不是假装满格。
 *
 * ## 显示顺序
 *
 * [slots] 返回的顺序是**从右往左**（第 0 个最靠右），
 * 与状态栏那一行的排版方向一致：时间 → 燃油 → 连接图标 → 位置/天气。
 */
object SystemStatusPolicy {

    /** 等级未知（读不到）。 */
    const val LEVEL_UNKNOWN: Int = -1

    /** 满格（4 格）。 */
    const val LEVEL_MAX: Int = 4

    /** 热点已连接设备数**读不到**（不显示角标，也不猜 0）。 */
    const val CLIENT_UNKNOWN: Int = -1

    /**
     * 蜂窝图标的**信号状态**（Phase 1）。
     *
     * 只有 `level` 不够：`0` 与「读不到」在旧实现里都画成「四根空条」，
     * 用户分不出「没信号」和「没读到」。现在两者各画各的标记：
     *
     * - [NORMAL]：四根条按 [Slot.level] 亮（1..4 格）；
     * - [NO_SIGNAL]：移动数据关闭 / 0 格 → 弱色条 + 斜线（禁用/无信号）；
     * - [UNKNOWN]：读不到 → **空心**条（未知），不假装没信号、也不假装有信号。
     *
     * 注意：[NO_SIGNAL] 与 [UNKNOWN] 的标记必须**肉眼可区分**，
     * 不能都退化成「四根空条」（见 `StatusIconLayoutTest` / `ShellStatusBar.drawCellular`）。
     *
     * ## 第三百三十五轮：UNKNOWN 的颜色改了
     *
     * 用户反馈「有网络但显示没网络，颜色不好，灰色显得像是没有信号」。
     *
     * 根因是**「读不到」被画成了「弱色」**：旧实现在 [UNKNOWN] 下用
     * `Skin.overlayTop.faint` 画空心条，而 `faint` 正是「弱 / 关闭」语义用的颜色 ——
     * 于是「读不到」和「真没信号」在屏幕上**长得一样**，用户自然读成「没网络」。
     *
     * 现在 [UNKNOWN] 用**正常墨色**画空心条：
     * 空心 = 「知道有链路但读不到强度」，实心 = 「有信号」，
     * 斜线 = 「明确没信号」。三态一眼可分，**灰色不再承担「未知」语义**。
     */
    enum class SignalState {
        /** 正常：按等级亮条。 */
        NORMAL,

        /** 移动数据关闭或无信号：弱色条 + 斜线。 */
        NO_SIGNAL,

        /** 读不到：空心条（**正常墨色**，不再是灰色）。 */
        UNKNOWN,
    }

    /** 状态栏连接类图标的种类。 */
    enum class Kind {
        /** 蜂窝信号（车机自己的 4G）。 */
        CELLULAR,

        /** WiFi。 */
        WIFI,

        /** 热点（车机自己开的热点）。 */
        HOTSPOT,

        /** 蓝牙。 */
        BLUETOOTH,
    }

    /**
     * 一个要画出来的图标槽。
     *
     * @param kind 图标种类
     * @param level 强弱等级（0..4）；[LEVEL_UNKNOWN] = 读不到
     * @param emphasized 是否用**强调色**（已连接的蓝牙 / 有设备连入的热点）
     * @param clients 热点已连接设备数；[CLIENT_UNKNOWN] = 读不到（其它种类恒为未知）
     * @param signal 蜂窝信号状态（其它种类恒为 [SignalState.NORMAL]）
     */
    data class Slot(
        val kind: Kind,
        val level: Int = LEVEL_UNKNOWN,
        val emphasized: Boolean = false,
        val clients: Int = CLIENT_UNKNOWN,
        val signal: SignalState = SignalState.NORMAL,
    )

    /**
     * 系统连接状态的一次采样。
     *
     * 每个字段都带「读不到」的表达：
     * - 布尔量用 [known] 字段区分「false」与「不知道」；
     * - 等级用 [LEVEL_UNKNOWN] 表示读不到。
     */
    data class Snapshot(
        /** WiFi 状态是否读到了（`ConnectivityManager` 可用）。 */
        val wifiKnown: Boolean = false,
        /** WiFi **已连接**。 */
        val wifiConnected: Boolean = false,
        /** WiFi 信号等级（0..4）。 */
        val wifiLevel: Int = LEVEL_UNKNOWN,
        /** 车机热点**已开启**。 */
        val hotspotOn: Boolean = false,
        /** 热点已连接设备数；[CLIENT_UNKNOWN] = 读不到（不显示角标）。 */
        val hotspotClients: Int = CLIENT_UNKNOWN,
        /** 移动网络（车机 4G）状态是否读到了。 */
        val mobileKnown: Boolean = false,
        /** 移动数据**已开启**。 */
        val mobileEnabled: Boolean = true,
        /** 蜂窝信号等级（0..4）。 */
        val mobileLevel: Int = LEVEL_UNKNOWN,
        /** 移动网络类型文案（如 `4G`）；空 = 没有。 */
        val mobileLabel: String = "",
        /** 蓝牙状态是否读到了。 */
        val bluetoothKnown: Boolean = false,
        /** 蓝牙**已开启**。 */
        val bluetoothEnabled: Boolean = false,
        /** 蓝牙**已连接**（A2DP / 通话任一连上）。 */
        val bluetoothConnected: Boolean = false,
    ) {

        /**
         * 快照指纹（用于「变了才刷新、变了才记日志」）。
         *
         * 把所有会影响画面的字段拼成一条字符串。
         */
        fun signature(): String = listOf(
            wifiKnown, wifiConnected, wifiLevel, hotspotOn, hotspotClients,
            mobileKnown, mobileEnabled, mobileLevel, mobileLabel,
            bluetoothKnown, bluetoothEnabled, bluetoothConnected,
        ).joinToString(",")
    }

    /**
     * 按规则算出**要画哪些图标**。
     *
     * @return 从右往左排的图标槽列表（**永不为空**：蜂窝常显）
     */
    fun slots(s: Snapshot): List<Slot> {
        val out = ArrayList<Slot>(3)

        // ① 蜂窝：**常显**（Phase 1）。连了 WiFi 也照样显示 ——
        //    车机自己的 4G 链路始终在，消失会让用户以为车机断网。
        val cellSignal = cellularSignal(s)
        val cellLevel = when (cellSignal) {
            SignalState.NORMAL -> s.mobileLevel.coerceIn(1, LEVEL_MAX)
            SignalState.NO_SIGNAL -> 0
            SignalState.UNKNOWN -> LEVEL_UNKNOWN
        }
        out.add(Slot(Kind.CELLULAR, level = cellLevel, signal = cellSignal))

        // ② 热点 / WiFi：**互斥**，热点优先（UNI 是 `if (hotspot) … else if (wifi)`）。
        if (s.hotspotOn) {
            // 有设备连入才强调；读不到设备数（-1）时**不猜**，用普通色、不画角标。
            out.add(
                Slot(
                    Kind.HOTSPOT,
                    emphasized = s.hotspotClients > 0,
                    clients = s.hotspotClients,
                ),
            )
        } else if (s.wifiConnected) {
            val level =
                if (s.wifiLevel >= 0) s.wifiLevel.coerceAtMost(LEVEL_MAX) else LEVEL_UNKNOWN
            out.add(
                Slot(
                    Kind.WIFI,
                    level = level,
                    signal = if (level >= 0) SignalState.NORMAL else SignalState.UNKNOWN,
                ),
            )
        }

        // ③ 蓝牙：已知 **且** 已开启才显示；已连接用强调色。
        if (s.bluetoothKnown && s.bluetoothEnabled) {
            out.add(Slot(Kind.BLUETOOTH, emphasized = s.bluetoothConnected))
        }

        return out
    }

    /**
     * 蜂窝信号状态（给绘制层用，纯逻辑）。
     *
     * - 蜂窝状态完全读不到 → [SignalState.UNKNOWN]；
     * - 等级 -1（强度读不到）→ [SignalState.UNKNOWN]（**不是**没信号）；
     * - 等级 0（实测无信号）→ [SignalState.NO_SIGNAL]；
     * - 其余（等级 1..4）→ [SignalState.NORMAL]。
     *
     * ## 第三百三十六轮：「读不到」不再等于「没信号」
     *
     * 上一轮的顺序是：
     * ```
     * !mobileKnown → UNKNOWN
     * !mobileEnabled → NO_SIGNAL   ← 问题在这
     * mobileLevel == 0 → NO_SIGNAL
     * mobileLevel < 0 → UNKNOWN
     * ```
     * `mobileEnabled`（链路在不在）排在**强度读不到**前面 ⇒
     * **车机 TBox 一时没吭声**（冷启动、休眠唤醒、4G 重注册）
     * 时 `enabled=false`、`level=-1`，直接被判成 [NO_SIGNAL] ⇒
     * 画成「弱色实条 + 斜线」= **「没网络」** ——
     * 这正是用户报的「有网络但是显示没网络」，在 5572 上被完整复现：
     * 该 AVD **确实有一张连着的 LTE 网络**（`MOBILE[LTE]` network{101}），
     * 状态栏却画着无信号斜线。
     *
     * 现在把**强度读不到**提到最前面：
     * - `mobileLevel < 0` ⇒ [UNKNOWN]（画**正常墨色空心条** = 有链路、强度未知）；
     * - `mobileLevel == 0` ⇒ [NO_SIGNAL]（**实测**无信号，斜线是对的）；
     * - `mobileLevel >= 1` ⇒ [NORMAL]（格数是硬证据，链路标志冲突时以格数为准）。
     *
     * ⇒ 「明确没信号」只由**实测等级 0** 表达；「读不到」永远不冒充它。
     *
     * ## [Snapshot.mobileEnabled] 的定位
     *
     * 它现在表示**「车机当前在蜂窝网络上」（正证据）**，
     * 不再参与三态判定（等级已经是硬证据），保留在快照与签名里：
     * 链路状态一变，签名就变 ⇒ 状态栏会跟着重画。
     */
    fun cellularSignal(s: Snapshot): SignalState = when {
        // ① 蜂窝状态完全读不到（两条路都没给出结论）⇒ 未知。
        !s.mobileKnown -> SignalState.UNKNOWN
        // ② 强度读不到 ⇒ 只知道「链路在不在」，不知道多强 ⇒ 未知。
        //    **必须排在「没信号」前面**：TBox 沉默 ≠ 车机没网。
        s.mobileLevel < 0 -> SignalState.UNKNOWN
        // ③ 实测 0 格 ⇒ 明确没信号（斜线画得没错）。
        s.mobileLevel == 0 -> SignalState.NO_SIGNAL
        // ④ 有格数 ⇒ 有信号（格数是硬证据）。
        else -> SignalState.NORMAL
    }

    /**
     * 蜂窝等级（给绘制层用）。
     *
     * 读不到移动网络 / 强度读不到时返回 [LEVEL_UNKNOWN]；禁用/无信号返回 0。
     */
    fun cellularLevel(s: Snapshot): Int = when (cellularSignal(s)) {
        SignalState.NORMAL -> s.mobileLevel.coerceIn(1, LEVEL_MAX)
        SignalState.NO_SIGNAL -> 0
        SignalState.UNKNOWN -> LEVEL_UNKNOWN
    }

    /**
     * 由 **RSRP（dBm）** 换算成 0..4 格（纯逻辑，可 JVM 单测）。
     *
     * ## 为什么自己算而不用 `SignalStrength.getLevel()`
     *
     * API 28 的 `SignalStrength.getLevel()` 内部走 `getLteLevel()`，
     * 依赖 `mLteRsrp` 等**私有字段**；车机 TBox 反序列化出来的
     * `SignalStrength` 若没填这些字段，`getLevel()` 会返回 0
     * ⇒ 被上层判成「0 格 = 无信号」—— 这正是用户报的
     * 「有网络但是显示没网络」。
     *
     * 但 API 28 的 `SignalStrength` **有公开的 LTE getter**
     * （`getLteRsrp()` / `getLteRsrq()` / `getLteRssnr()`），
     * 我们直接读这些字段自己换算，不依赖任何私有状态。
     *
     * 阈值取 3GPP TS 36.142 的 RSRP 定义（与 AOSP `getLteLevel()` 一致）：
     *
     * | 档位 | RSRP (dBm) |
     * |---|---|
     * | 4（极好） | ≥ -95 |
     * | 3（好）   | ≥ -105 |
     * | 2（一般） | ≥ -115 |
     * | 1（弱）   | ≥ -125 |
     * | 0（无）   | < -125 |
     *
     * @param rsrp RSRP dBm；[LEVEL_UNKNOWN] / 非法值 = 读不到
     */
    fun levelFromRsrp(rsrp: Int): Int = when {
        rsrp == LEVEL_UNKNOWN -> LEVEL_UNKNOWN
        rsrp >= -95 -> 4
        rsrp >= -105 -> 3
        rsrp >= -115 -> 2
        rsrp >= -125 -> 1
        else -> 0
    }

    /**
     * 由 **GSM ASU（0..31，99=未知）** 换算成 0..4 格。
     *
     * 兼容非 LTE 的 2G/3G 链路（车机 TBox 走 GSM 时用得上）。
     */
    fun levelFromAsu(asu: Int): Int = when {
        asu == LEVEL_UNKNOWN || asu > 31 || asu < 0 -> LEVEL_UNKNOWN
        asu >= 26 -> 4
        asu >= 21 -> 3
        asu >= 15 -> 2
        asu >= 8 -> 1
        else -> 0
    }

    /**
     * WiFi 等级（给绘制层用）。
     *
     * 没连 WiFi 返回 [LEVEL_UNKNOWN]（不画）。
     */
    fun wifiLevel(s: Snapshot): Int =
        if (s.wifiConnected && !s.hotspotOn) s.wifiLevel else LEVEL_UNKNOWN
}
