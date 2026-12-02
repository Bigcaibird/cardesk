package com.cardesk.launcher.core

import android.content.Context
import com.cardesk.launcher.core.media.MediaSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 领克 09 普通版首次默认策略：
 * - 全局悬浮 Dock 默认关；
 * - 默认车模 05（SUV）；
 * - 默认媒体源不硬绑未安装的首选播放器；
 * - 820A/E03（osn09=false）不受任何影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Osn09DefaultsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("cardesk", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun prefs() = Prefs(context)

    @Test
    fun `09 首次初始化关闭全局 Dock 车模 05`() {
        val prefs = prefs()
        val applied = Osn09Defaults.applyIfNeeded(prefs, osn09 = true) { false }
        assertTrue(applied)
        assertFalse(prefs.globalDockEnabled)
        assertEquals(CarModels.MODEL_05, prefs.carModel)
        assertFalse(prefs.ambientEnabled)
    }

    @Test
    fun `09 第二次启动不覆盖用户设置`() {
        val prefs = prefs()
        Osn09Defaults.applyIfNeeded(prefs, osn09 = true) { false }
        // 用户显式改回来
        prefs.globalDockEnabled = true
        prefs.carModel = CarModels.MODEL_03
        prefs.ambientEnabled = true

        val appliedAgain = Osn09Defaults.applyIfNeeded(prefs, osn09 = true) { false }
        assertFalse(appliedAgain)
        assertTrue(prefs.globalDockEnabled)
        assertEquals(CarModels.MODEL_03, prefs.carModel)
        assertTrue(prefs.ambientEnabled)
    }

    @Test
    fun `820A 与 E03 完全不受默认策略影响`() {
        val prefs = prefs()
        val applied = Osn09Defaults.applyIfNeeded(prefs, osn09 = false) { false }
        assertFalse(applied)
        // 既有默认值：全局 Dock 默认开、车模 03、氛围灯默认关
        assertTrue(prefs.globalDockEnabled)
        assertEquals(CarModels.MODEL_03, prefs.carModel)
        assertFalse(prefs.contains(Osn09Defaults.KEY_APPLIED))
    }

    @Test
    fun `首选源未安装时回退到已安装的播放器`() {
        val preferred = MediaSources.PRIMARY_PACKAGES.getValue("netease")
        assertEquals(
            "netease",
            Osn09Defaults.fallbackMediaSource(MediaSources.QQ_ID) { it == preferred },
        )
    }

    @Test
    fun `首选源已安装时保持不变`() {
        val primaryPkg = MediaSources.PRIMARY_PACKAGES.getValue(MediaSources.QQ_ID)
        assertEquals(
            MediaSources.QQ_ID,
            Osn09Defaults.fallbackMediaSource(MediaSources.QQ_ID) { it == primaryPkg },
        )
    }

    @Test
    fun `所有播放器都没装时回到通用空态`() {
        assertEquals(
            MediaSources.GENERIC_ID,
            Osn09Defaults.fallbackMediaSource(MediaSources.QQ_ID) { false },
        )
    }

    @Test
    fun `媒体源回退时同时修正当前生效来源`() {
        val prefs = prefs()
        prefs.defaultMusicSource = MediaSources.QQ_ID
        prefs.musicSource = MediaSources.QQ_ID
        Osn09Defaults.applyIfNeeded(prefs, osn09 = true) { pkg ->
            pkg == MediaSources.PRIMARY_PACKAGES.getValue("netease")
        }
        assertEquals("netease", prefs.defaultMusicSource)
        assertEquals("netease", prefs.musicSource)
    }
}
