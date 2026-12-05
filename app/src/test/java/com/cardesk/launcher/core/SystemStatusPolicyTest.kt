package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态栏连接图标显示规则（[SystemStatusPolicy]）单测（第138轮，纯逻辑）。
 *
 * 口径（Phase 1，owner 2026-12-03）：
 *
 * 1. **蜂窝：常显** —— 连了 WiFi 也照样显示；无信号/读不到各有标记；
 * 2. 热点：开启才显示，**与 WiFi 互斥**；有设备连入才强调 + 带设备数；
 * 3. WiFi：已连接才显示，等级 0..4 分档；
 * 4. 蓝牙：`已知` **且** `已开启` 才显示，已连接用强调色。
 *
 * 两处「读不到就不猜」：
 * - WiFi 等级读不到时不当成满格；
 * - 热点设备数读不到时不画角标（不编造 0 台）。
 */
class SystemStatusPolicyTest {

    private fun slotOf(s: SystemStatusPolicy.Snapshot, kind: SystemStatusPolicy.Kind) =
        SystemStatusPolicy.slots(s).firstOrNull { it.kind == kind }

    private fun kinds(s: SystemStatusPolicy.Snapshot) = SystemStatusPolicy.slots(s).map { it.kind }

    // ------------------------------------------------------------------ 蜂窝

    @Test
    fun `什么都没读到时仍然显示蜂窝（未知状态）`() {
        val cell = slotOf(SystemStatusPolicy.Snapshot(), SystemStatusPolicy.Kind.CELLULAR)
        assertTrue("蜂窝常显，读不到也要占位", cell != null)
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, cell!!.level)
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, cell.signal)
    }

    @Test
    fun `移动网络已知且没连 WiFi 时显示蜂窝`() {
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = true,
            mobileLevel = 3,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)
        assertTrue("蜂窝该显示", cell != null)
        assertEquals(3, cell!!.level)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, cell.signal)
    }

    @Test
    fun `连了 WiFi 也照样显示蜂窝（Phase 1 改：不再互斥）`() {
        val s = SystemStatusPolicy.Snapshot(
            wifiKnown = true,
            wifiConnected = true,
            wifiLevel = 4,
            mobileKnown = true,
            mobileEnabled = true,
            mobileLevel = 4,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)
        assertTrue("蜂窝常显：连了 WiFi 也不能消失", cell != null)
        assertEquals(4, cell!!.level)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, cell.signal)
        // WiFi 也还在，两者同时出现。
        assertTrue(slotOf(s, SystemStatusPolicy.Kind.WIFI) != null)
    }

    @Test
    fun `明确没信号（实测零格）是斜线而不是未知`() {
        // 第三百三十六轮：「明确没信号」只由**实测等级 0** 表达。
        // 链路标志（mobileEnabled）不再能单独把图标判成斜线 ——
        // 否则 TBox 一时没吭声就会被画成「没网络」。
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = false,
            mobileLevel = 0,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(0, cell.level)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, cell.signal)
    }

    @Test
    fun `TBox 沉默时是未知而不是无信号（真车复现：接着 4G 却画斜线）`() {
        // 真车实测场景：TBox 通道在，但 getSignalStrength() 返回 null、
        // getNetworkType() 返回空串 ⇒ enabled=false / level=-1。
        // 旧实现把它判成 NO_SIGNAL（画斜线），
        // 而车机其实**接着 4G**（LTE CONNECTED）—— 用户说的「有网络却显示没网络」。
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = false,
            mobileLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, cell.signal)
        assertNotEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, cell.signal)
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, cell.level)
    }

    @Test
    fun `实测有格数时以格数为准`() {
        // 格数是硬证据：链路标志与实测冲突时（enabled=false 但读到了 3 格），
        // 不能把图标判成「没信号」。
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = false,
            mobileLevel = 3,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(3, cell.level)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, cell.signal)
    }

    @Test
    fun `蜂窝等级读不到时不猜（未知，而不是禁用）`() {
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = true,
            mobileLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, cell.level)
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, cell.signal)
    }

    @Test
    fun `蜂窝等级为零（有卡没信号）时是禁用标志而不是未知`() {
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = true,
            mobileLevel = 0,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(0, cell.level)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, cell.signal)
    }

    @Test
    fun `蜂窝等级超过四格按四格算`() {
        val s = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileLevel = 9)
        assertEquals(4, slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!.level)
    }

    // ------------------------------------------------------------------ 蜂窝状态判定（给绘制层）

    @Test
    fun `cellularSignal 三种状态互不混淆`() {
        val unknownNotKnown = SystemStatusPolicy.Snapshot(mobileKnown = false, mobileLevel = 4)
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, SystemStatusPolicy.cellularSignal(unknownNotKnown))

        val unknownLevel = SystemStatusPolicy.Snapshot(
            mobileKnown = true, mobileEnabled = true, mobileLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
        )
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, SystemStatusPolicy.cellularSignal(unknownLevel))

        val zero = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileEnabled = true, mobileLevel = 0)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, SystemStatusPolicy.cellularSignal(zero))

        // 第三百三十六轮：链路标志说「不在」但**实测有格数** ⇒ 以格数为准。
        val enabledConflict = SystemStatusPolicy.Snapshot(
            mobileKnown = true, mobileEnabled = false, mobileLevel = 4,
        )
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, SystemStatusPolicy.cellularSignal(enabledConflict))

        // 第三百三十六轮：链路标志说「不在」且**强度读不到** ⇒ 未知，不判没信号。
        val silent = SystemStatusPolicy.Snapshot(
            mobileKnown = true, mobileEnabled = false, mobileLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
        )
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, SystemStatusPolicy.cellularSignal(silent))

        val normal = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileEnabled = true, mobileLevel = 2)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, SystemStatusPolicy.cellularSignal(normal))
    }

    // ------------------------------------------------------------------ 蜂窝等级换算（第三百三十五轮）

    @Test
    fun `RSRP 换算成四档（3GPP 阈值）`() {
        // 阈值：≥-95 四格 / ≥-105 三格 / ≥-115 两格 / ≥-125 一格 / 更弱零格。
        assertEquals(4, SystemStatusPolicy.levelFromRsrp(-95))
        assertEquals(4, SystemStatusPolicy.levelFromRsrp(-80))
        assertEquals(3, SystemStatusPolicy.levelFromRsrp(-100))
        assertEquals(3, SystemStatusPolicy.levelFromRsrp(-105))
        assertEquals(2, SystemStatusPolicy.levelFromRsrp(-110))
        assertEquals(2, SystemStatusPolicy.levelFromRsrp(-115))
        assertEquals(1, SystemStatusPolicy.levelFromRsrp(-120))
        assertEquals(1, SystemStatusPolicy.levelFromRsrp(-125))
        assertEquals(0, SystemStatusPolicy.levelFromRsrp(-130))
        assertEquals(0, SystemStatusPolicy.levelFromRsrp(-140))
    }

    @Test
    fun `RSRP 读不到时返回未知而不是零格`() {
        // 关键回归：API 28 的 getLevel() 在车机 TBox 的 SignalStrength 上返回 0，
        // 0 会被判成「无信号」—— 这正是「有网络却显示没网络」的根因。
        assertEquals(
            SystemStatusPolicy.LEVEL_UNKNOWN,
            SystemStatusPolicy.levelFromRsrp(SystemStatusPolicy.LEVEL_UNKNOWN),
        )
    }

    @Test
    fun `RSRP 边界值不越档`() {
        // 阈值是「≥ 某值即进上一档」，所以**刚好低于**阈值时要落到下一档：
        // -96 < -95 ⇒ 三格；-106 < -105 ⇒ 两格；-116 < -115 ⇒ 一格；-126 < -125 ⇒ 零格。
        assertEquals(3, SystemStatusPolicy.levelFromRsrp(-96))
        assertEquals(2, SystemStatusPolicy.levelFromRsrp(-106))
        assertEquals(1, SystemStatusPolicy.levelFromRsrp(-116))
        assertEquals(0, SystemStatusPolicy.levelFromRsrp(-126))
    }

    @Test
    fun `GSM ASU 换算成四档`() {
        assertEquals(4, SystemStatusPolicy.levelFromAsu(31))
        assertEquals(4, SystemStatusPolicy.levelFromAsu(26))
        assertEquals(3, SystemStatusPolicy.levelFromAsu(21))
        assertEquals(2, SystemStatusPolicy.levelFromAsu(15))
        assertEquals(1, SystemStatusPolicy.levelFromAsu(8))
        assertEquals(0, SystemStatusPolicy.levelFromAsu(0))
    }

    @Test
    fun `GSM ASU 的 99（未知）不算零格`() {
        // AOSP 用 99 表示「未知」，不能当成「0 格 = 没信号」。
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, SystemStatusPolicy.levelFromAsu(99))
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, SystemStatusPolicy.levelFromAsu(-1))
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, SystemStatusPolicy.levelFromAsu(32))
    }

    @Test
    fun `蜂窝等级读不到时是未知而不是无信号（用户反馈：有网络却显示没网络）`() {
        // 场景：TBox 能读到网络类型（4G），但 SignalStrength 的字段没填 ⇒ 强度读不到。
        // 期望：判「未知」（有链路、强度未知），**不是**「无信号」。
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = true,
            mobileLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
            mobileLabel = "4G",
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, cell.signal)
        assertNotEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, cell.signal)
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, cell.level)
    }

    @Test
    fun `蜂窝三态在 slots 上互不混淆`() {
        fun stateOf(known: Boolean, enabled: Boolean, level: Int) =
            slotOf(
                SystemStatusPolicy.Snapshot(
                    mobileKnown = known, mobileEnabled = enabled, mobileLevel = level,
                ),
                SystemStatusPolicy.Kind.CELLULAR,
            )!!.signal

        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, stateOf(false, false, -1))
        // 第三百三十六轮：链路标志说「不在」但读到了 4 格 ⇒ 有信号（格数是硬证据）。
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, stateOf(true, false, 4))
        // 第三百三十六轮：链路标志说「不在」且强度读不到 ⇒ 未知（**不是**没信号）。
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, stateOf(true, false, -1))
        // 实测零格才是明确没信号。
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, stateOf(true, false, 0))
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, stateOf(true, true, 0))
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, stateOf(true, true, -1))
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, stateOf(true, true, 3))
    }

    // ------------------------------------------------------------------ 热点 / WiFi

    @Test
    fun `热点开启但设备数读不到时用普通色、不画角标`() {
        val s = SystemStatusPolicy.Snapshot(hotspotOn = true)
        val hot = slotOf(s, SystemStatusPolicy.Kind.HOTSPOT)
        assertTrue("热点该显示", hot != null)
        assertFalse("读不到设备数时不能假装有设备", hot!!.emphasized)
        assertEquals(SystemStatusPolicy.CLIENT_UNKNOWN, hot.clients)
    }

    @Test
    fun `热点有设备连入时用强调色并带设备数`() {
        val s = SystemStatusPolicy.Snapshot(hotspotOn = true, hotspotClients = 3)
        val hot = slotOf(s, SystemStatusPolicy.Kind.HOTSPOT)!!
        assertTrue("有设备连入才强调", hot.emphasized)
        assertEquals(3, hot.clients)
    }

    @Test
    fun `热点开启时 0 台设备不强调`() {
        val s = SystemStatusPolicy.Snapshot(hotspotOn = true, hotspotClients = 0)
        assertFalse(slotOf(s, SystemStatusPolicy.Kind.HOTSPOT)!!.emphasized)
    }

    @Test
    fun `热点开启时即使连着 WiFi 也不画 WiFi（互斥）`() {
        val s = SystemStatusPolicy.Snapshot(
            hotspotOn = true,
            wifiKnown = true,
            wifiConnected = true,
            wifiLevel = 4,
        )
        assertEquals(null, slotOf(s, SystemStatusPolicy.Kind.WIFI))
        assertTrue(slotOf(s, SystemStatusPolicy.Kind.HOTSPOT) != null)
    }

    @Test
    fun `热点关掉且连着 WiFi 时显示 WiFi 并带等级`() {
        val s = SystemStatusPolicy.Snapshot(
            hotspotOn = false,
            wifiKnown = true,
            wifiConnected = true,
            wifiLevel = 2,
        )
        val wifi = slotOf(s, SystemStatusPolicy.Kind.WIFI)!!
        assertEquals(2, wifi.level)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, wifi.signal)
    }

    @Test
    fun `WiFi 四格原样保留（不再压到三格）`() {
        val s = SystemStatusPolicy.Snapshot(wifiKnown = true, wifiConnected = true, wifiLevel = 4)
        assertEquals(4, slotOf(s, SystemStatusPolicy.Kind.WIFI)!!.level)
    }

    @Test
    fun `没连 WiFi 就不显示 WiFi`() {
        val s = SystemStatusPolicy.Snapshot(wifiKnown = true, wifiConnected = false)
        assertEquals(null, slotOf(s, SystemStatusPolicy.Kind.WIFI))
    }

    @Test
    fun `WiFi 等级读不到时保持未知（不当满格）`() {
        val s = SystemStatusPolicy.Snapshot(
            wifiKnown = true,
            wifiConnected = true,
            wifiLevel = SystemStatusPolicy.LEVEL_UNKNOWN,
        )
        val wifi = slotOf(s, SystemStatusPolicy.Kind.WIFI)!!
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, wifi.level)
        assertEquals(SystemStatusPolicy.SignalState.UNKNOWN, wifi.signal)
    }

    // ------------------------------------------------------------------ 蓝牙

    @Test
    fun `蓝牙已知且已开启才显示`() {
        val s = SystemStatusPolicy.Snapshot(bluetoothKnown = true, bluetoothEnabled = true)
        assertTrue(slotOf(s, SystemStatusPolicy.Kind.BLUETOOTH) != null)
    }

    @Test
    fun `蓝牙已知但没开就不显示`() {
        val s = SystemStatusPolicy.Snapshot(bluetoothKnown = true, bluetoothEnabled = false)
        assertEquals(null, slotOf(s, SystemStatusPolicy.Kind.BLUETOOTH))
    }

    @Test
    fun `蓝牙状态读不到就不显示`() {
        val s = SystemStatusPolicy.Snapshot(bluetoothKnown = false, bluetoothEnabled = true)
        assertEquals(null, slotOf(s, SystemStatusPolicy.Kind.BLUETOOTH))
    }

    @Test
    fun `蓝牙已连接用强调色 只开启不用`() {
        val connected = SystemStatusPolicy.Snapshot(
            bluetoothKnown = true, bluetoothEnabled = true, bluetoothConnected = true,
        )
        val idle = SystemStatusPolicy.Snapshot(
            bluetoothKnown = true, bluetoothEnabled = true, bluetoothConnected = false,
        )
        assertTrue(slotOf(connected, SystemStatusPolicy.Kind.BLUETOOTH)!!.emphasized)
        assertFalse(slotOf(idle, SystemStatusPolicy.Kind.BLUETOOTH)!!.emphasized)
    }

    // ------------------------------------------------------------------ 顺序 / 辅助

    @Test
    fun `图标顺序是从右往左`() {
        // 没连 WiFi：蜂窝 → 蓝牙
        val cellular = SystemStatusPolicy.Snapshot(
            mobileKnown = true, mobileLevel = 2,
            bluetoothKnown = true, bluetoothEnabled = true,
        )
        assertEquals(
            listOf(
                SystemStatusPolicy.Kind.CELLULAR,
                SystemStatusPolicy.Kind.BLUETOOTH,
            ),
            kinds(cellular),
        )
        // 连了 WiFi：蜂窝 → WiFi → 蓝牙（蜂窝常显后仍在最右）
        val wifi = SystemStatusPolicy.Snapshot(
            wifiKnown = true, wifiConnected = true, wifiLevel = 3,
            bluetoothKnown = true, bluetoothEnabled = true,
        )
        assertEquals(
            listOf(
                SystemStatusPolicy.Kind.CELLULAR,
                SystemStatusPolicy.Kind.WIFI,
                SystemStatusPolicy.Kind.BLUETOOTH,
            ),
            kinds(wifi),
        )
    }

    @Test
    fun `蜂窝与 WiFi 同时出现时蜂窝在最右`() {
        // Phase 1 之前这条是「永远不同时出现」；现在反过来钉死「必须同时出现」，
        // 有人把蜂窝条件改回互斥时这条会先红。
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true, mobileLevel = 4,
            wifiKnown = true, wifiConnected = true, wifiLevel = 4,
        )
        val k = kinds(s)
        assertTrue(k.contains(SystemStatusPolicy.Kind.CELLULAR))
        assertTrue(k.contains(SystemStatusPolicy.Kind.WIFI))
        assertEquals(SystemStatusPolicy.Kind.CELLULAR, k.first())
    }

    @Test
    fun `蜂窝与热点同时出现时热点在中间`() {
        val s = SystemStatusPolicy.Snapshot(
            hotspotOn = true,
            hotspotClients = 2,
            mobileKnown = true, mobileLevel = 3,
            bluetoothKnown = true, bluetoothEnabled = true, bluetoothConnected = true,
        )
        assertEquals(
            listOf(
                SystemStatusPolicy.Kind.CELLULAR,
                SystemStatusPolicy.Kind.HOTSPOT,
                SystemStatusPolicy.Kind.BLUETOOTH,
            ),
            kinds(s),
        )
    }

    @Test
    fun `cellularLevel 与 slots 里的蜂窝等级一致`() {
        val s = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileLevel = 2)
        assertEquals(2, SystemStatusPolicy.cellularLevel(s))
        assertEquals(
            SystemStatusPolicy.LEVEL_UNKNOWN,
            SystemStatusPolicy.cellularLevel(SystemStatusPolicy.Snapshot()),
        )
    }

    @Test
    fun `wifiLevel 在热点开启时不算（互斥）`() {
        val s = SystemStatusPolicy.Snapshot(
            hotspotOn = true, wifiKnown = true, wifiConnected = true, wifiLevel = 4,
        )
        assertEquals(SystemStatusPolicy.LEVEL_UNKNOWN, SystemStatusPolicy.wifiLevel(s))
    }

    @Test
    fun `快照指纹能区分不同状态`() {
        val a = SystemStatusPolicy.Snapshot(wifiConnected = true, wifiLevel = 3)
        val b = SystemStatusPolicy.Snapshot(wifiConnected = true, wifiLevel = 3)
        val c = SystemStatusPolicy.Snapshot(wifiConnected = true, wifiLevel = 2)
        assertEquals(a.signature(), b.signature())
        assertNotEquals(a.signature(), c.signature())
    }

    @Test
    fun `快照指纹含热点设备数（变了才会回调）`() {
        val one = SystemStatusPolicy.Snapshot(hotspotOn = true, hotspotClients = 1)
        val two = SystemStatusPolicy.Snapshot(hotspotOn = true, hotspotClients = 2)
        assertNotEquals(one.signature(), two.signature())
    }
}
