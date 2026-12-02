package com.cardesk.launcher.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 领克 09 普通版的更新清单必须与 system 包**物理隔离**：
 * 否则 09 会拉到带 sharedUserId 的 system 包（装不上），
 * 或者 820A/E03 拉到普通包（失去 uid 1000）。
 */
class AppUpdateOsn09ChannelTest {

    @Test
    fun `09 正式通道用独立清单`() {
        assertEquals(
            AppUpdate.MANIFEST_PATH_OSN09,
            AppUpdate.manifestPath(AppUpdate.CHANNEL_STABLE, osn09Edition = true),
        )
        assertEquals("osn09/latest.json", AppUpdate.MANIFEST_PATH_OSN09)
        assertNotEquals(
            AppUpdate.MANIFEST_PATH_OSN09,
            AppUpdate.manifestPath(AppUpdate.CHANNEL_STABLE, osn09Edition = false),
        )
    }

    @Test
    fun `09 开发通道也用独立清单`() {
        assertEquals(
            AppUpdate.MANIFEST_PATH_OSN09_PREVIEW,
            AppUpdate.manifestPath(AppUpdate.CHANNEL_PREVIEW, osn09Edition = true),
        )
        assertEquals("osn09/preview/latest.json", AppUpdate.MANIFEST_PATH_OSN09_PREVIEW)
    }

    @Test
    fun `system 包清单路径与改动前完全一致`() {
        assertEquals("cardesk/latest.json", AppUpdate.manifestPath(AppUpdate.CHANNEL_STABLE, osn09Edition = false))
        assertEquals("cardesk/preview/latest.json", AppUpdate.manifestPath(AppUpdate.CHANNEL_PREVIEW, osn09Edition = false))
        assertEquals(
            "https://file.chuxi.bid/cardesk/latest.json",
            AppUpdate.manifestUrl(AppUpdate.CHANNEL_STABLE, osn09Edition = false),
        )
    }

    @Test
    fun `09 普通版跳过静默安装改走系统安装器`() {
        assertEquals(
            AppUpdate.InstallPath.INSTALLER,
            AppUpdate.chooseInstallPath(
                osn09Edition = true,
                systemUid = true,
                silentInstallAvailable = true,
            ),
        )
        // 明确断言：即使三项能力看起来都满足，osn09 也绝不走静默安装。
        assertFalse(
            AppUpdate.shouldTrySilentInstall(
                osn09Edition = true,
                systemUid = true,
                silentInstallAvailable = true,
            ),
        )
    }

    @Test
    fun `system 包仍然优先静默安装`() {
        assertEquals(
            AppUpdate.InstallPath.SILENT,
            AppUpdate.chooseInstallPath(
                osn09Edition = false,
                systemUid = true,
                silentInstallAvailable = true,
            ),
        )
        assertTrue(
            AppUpdate.shouldTrySilentInstall(
                osn09Edition = false,
                systemUid = true,
                silentInstallAvailable = true,
            ),
        )
    }

    @Test
    fun `非 system_uid 一律走系统安装器`() {
        assertEquals(
            AppUpdate.InstallPath.INSTALLER,
            AppUpdate.chooseInstallPath(
                osn09Edition = false,
                systemUid = false,
                silentInstallAvailable = true,
            ),
        )
        assertEquals(
            AppUpdate.InstallPath.INSTALLER,
            AppUpdate.chooseInstallPath(
                osn09Edition = false,
                systemUid = true,
                silentInstallAvailable = false,
            ),
        )
    }

    @Test
    fun `09 清单地址指向 osn09 前缀`() {
        val url = AppUpdate.manifestUrl(AppUpdate.CHANNEL_STABLE, osn09Edition = true)
        assertEquals(AppUpdate.MANIFEST_URL_OSN09, url)
        assertTrue(url.startsWith("https://"))
        assertTrue(url.endsWith("/osn09/latest.json"))
    }
}
