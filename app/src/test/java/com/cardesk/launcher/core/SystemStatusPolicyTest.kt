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
    fun `移动数据关掉时蜂窝是零格并带禁用标志`() {
        val s = SystemStatusPolicy.Snapshot(
            mobileKnown = true,
            mobileEnabled = false,
            mobileLevel = 4,
        )
        val cell = slotOf(s, SystemStatusPolicy.Kind.CELLULAR)!!
        assertEquals(0, cell.level)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, cell.signal)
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

        val disabled = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileEnabled = false, mobileLevel = 4)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, SystemStatusPolicy.cellularSignal(disabled))

        val zero = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileEnabled = true, mobileLevel = 0)
        assertEquals(SystemStatusPolicy.SignalState.NO_SIGNAL, SystemStatusPolicy.cellularSignal(zero))

        val normal = SystemStatusPolicy.Snapshot(mobileKnown = true, mobileEnabled = true, mobileLevel = 2)
        assertEquals(SystemStatusPolicy.SignalState.NORMAL, SystemStatusPolicy.cellularSignal(normal))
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
