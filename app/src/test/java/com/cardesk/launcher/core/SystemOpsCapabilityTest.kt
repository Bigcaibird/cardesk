package com.cardesk.launcher.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 普通版（osn09）能力收口：
 * 平台签名可能让 `checkPermission` 意外返回 granted，但不能把普通应用判成
 * `uid 1000` 的特权能力；诊断页必须显示「静默安装: 不可用」。
 */
class SystemOpsCapabilityTest {

    @Test
    fun `09 构建即使 system uid 与平台签名也不是特权身份`() {
        assertFalse(
            SystemOps.isPrivilegedSystemBuildForTest(
                osn09Edition = true,
                systemUid = true,
            ),
        )
    }

    @Test
    fun `system 包仍按 system uid 判定`() {
        assertTrue(
            SystemOps.isPrivilegedSystemBuildForTest(
                osn09Edition = false,
                systemUid = true,
            ),
        )
        assertFalse(
            SystemOps.isPrivilegedSystemBuildForTest(
                osn09Edition = false,
                systemUid = false,
            ),
        )
    }

    @Test
    fun `09 静默安装能力必须不可用`() {
        assertFalse(
            SystemOps.isAvailableForTest(
                capability = SystemOps.Capability.SILENT_INSTALL,
                osn09Edition = true,
                systemUid = true,
                permissionGranted = true,
                platformSigned = true,
            ),
        )
    }

    @Test
    fun `09 其余特权能力也一律不可用`() {
        for (capability in listOf(
            SystemOps.Capability.SECURE_SETTINGS,
            SystemOps.Capability.REBOOT,
            SystemOps.Capability.INJECT_EVENTS,
            SystemOps.Capability.SYSTEM_UID,
        )) {
            assertFalse(
                "osn09 不应把 $capability 判成可用",
                SystemOps.isAvailableForTest(
                    capability = capability,
                    osn09Edition = true,
                    systemUid = true,
                    permissionGranted = true,
                    platformSigned = true,
                ),
            )
        }
    }

    @Test
    fun `system 包的静默安装能力保持原有判定`() {
        assertTrue(
            SystemOps.isAvailableForTest(
                capability = SystemOps.Capability.SILENT_INSTALL,
                osn09Edition = false,
                systemUid = true,
                permissionGranted = true,
                platformSigned = true,
            ),
        )
        // 平台签名但权限没批（820A 某些构建）仍按原有口径可用。
        assertTrue(
            SystemOps.isAvailableForTest(
                capability = SystemOps.Capability.SILENT_INSTALL,
                osn09Edition = false,
                systemUid = true,
                permissionGranted = false,
                platformSigned = true,
            ),
        )
        assertFalse(
            SystemOps.isAvailableForTest(
                capability = SystemOps.Capability.SILENT_INSTALL,
                osn09Edition = false,
                systemUid = false,
                permissionGranted = true,
                platformSigned = true,
            ),
        )
    }
}
