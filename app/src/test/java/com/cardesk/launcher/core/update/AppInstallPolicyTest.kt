package com.cardesk.launcher.core.update

import android.app.Application
import android.content.pm.PackageInfo
import com.cardesk.launcher.core.apkstore.ApkStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPackageManager
import java.io.File

/**
 * 安装前的包名判断（[AppUpdate.archiveRejection] 与两条安装入口）。
 *
 * ## 为什么专门测这个
 *
 * 「云端应用」下载 100%、长度和 SHA-256 都对，却在安装这一步报
 * 「安装包签名或包名校验失败」—— 现场看着像下载坏了，实际是**安装入口拿错了**：
 * 云端应用复用了「在线更新」的安装函数，把那道「包名必须是 CarDesk 自己」的
 * 判断一起带了过来。云端应用装的是**别人家的包**，自然 100% 被拦。
 *
 * 所以这里盯死三件事：
 *
 * 1. 自更新：包名不是自己的必须拦（清单是外部数据，不能被它带着覆盖本应用）；
 * 2. 云端应用：**不许**用「是不是本机包名」来拦，否则又会退回去；
 * 3. 两条路都对「根本不是 APK 的文件」给出清楚的失败原因。
 *
 * 单测里造不出合法 APK，但 Robolectric 的 [ShadowPackageManager] 可以让
 * 「从这份文件里读出包名」这一步返回指定值 —— 正好是我们要验证的那一步。
 */
@RunWith(RobolectricTestRunner::class)
class AppInstallPolicyTest {

    private val own = "com.ecarx.cardesk"
    private val foreign = "com.example.navigation"

    // ---------------------------------------------------------------- 纯逻辑

    @Test
    fun `自更新只接受本机包名`() {
        assertNull(AppUpdate.archiveRejection(own, own, requireOwnPackage = true))
        assertEquals(
            "安装包签名或包名校验失败",
            AppUpdate.archiveRejection(foreign, own, requireOwnPackage = true),
        )
    }

    @Test
    fun `云端应用不要求是本机包名`() {
        // 这就是那个 bug：装别人家的包必须放行
        assertNull(AppUpdate.archiveRejection(foreign, own, requireOwnPackage = false))
        // 装自己也不算错（清单里可能就有本项目的测试包）
        assertNull(AppUpdate.archiveRejection(own, own, requireOwnPackage = false))
    }

    @Test
    fun `解不出包名的一律拦下`() {
        listOf(null, "", " ").forEach { bad ->
            val reason = AppUpdate.archiveRejection(bad, own, requireOwnPackage = false)
            assertTrue(reason != null && reason.contains("无法解析"))
            // 不是「校验失败」：这类文件压根没进校验，别让用户以为是网络或摘要的问题
            assertFalse(reason!!.contains("签名或包名"))
        }
    }

    // ---------------------------------------------------------------- 两条安装链路

    /**
     * 同一份「别人家的包」：自更新入口要拦，云端应用入口要放。
     *
     * 走的是**公开入口**（[AppUpdate.install] / [ApkStore.install]），
     * 不是内部小函数 —— 这样谁把云端应用改回自更新那条路，用例立刻红。
     */
    @Test
    fun `云端应用入口不按本机包名拦截`() {
        val ctx: Application = RuntimeEnvironment.getApplication()
        val apk = File(ctx.cacheDir, "foreign.apk").apply { writeText("not really an apk") }
        // 「从这份文件里读出来的包名」= 别人家的包
        shadowOf(ctx.packageManager).setPackageArchiveInfo(
            apk.absolutePath,
            PackageInfo().apply { packageName = foreign },
        )
        try {
            // 自更新入口：必须是本机包名，别人的包一律拦下
            val self = AppUpdate.install(ctx, apk)
            assertEquals(
                "安装包签名或包名校验失败",
                (self as AppUpdate.InstallResult.Fail).reason,
            )

            // 云端应用入口：包名不是本机的也要继续往下走
            // （装不装得成是系统的事，但**不能**在这里被判「校验失败」）
            val external = ApkStore.install(ctx, apk)
            val reason = (external as? AppUpdate.InstallResult.Fail)?.reason
            assertTrue(
                "云端应用不该被「本机包名」拦下，实际：$reason",
                reason == null || !reason.contains("签名或包名"),
            )
        } finally {
            apk.delete()
        }
    }

    /**
     * 云端应用的安装入口对「根本不是 APK」的文件要说清楚原因。
     *
     * 这种情况现实中真的会出现：无线网络抖动时下回来一个 HTML 错误页，
     * 或是只落了半截的包。此时给「无法解析」，比给一句「校验失败」有用得多。
     */
    @Test
    fun `云端应用安装入口对无效文件给出清楚原因`() {
        val ctx: Application = RuntimeEnvironment.getApplication()
        val apk = File(ctx.cacheDir, "not-an-apk.apk").apply { writeText("this is not an apk") }
        try {
            val result = ApkStore.install(ctx, apk)
            assertTrue("应当是失败结果：$result", result is AppUpdate.InstallResult.Fail)
            val reason = (result as AppUpdate.InstallResult.Fail).reason
            assertTrue("失败原因应当指向文件本身：$reason", reason.contains("无法解析"))
        } finally {
            apk.delete()
        }
    }
}
