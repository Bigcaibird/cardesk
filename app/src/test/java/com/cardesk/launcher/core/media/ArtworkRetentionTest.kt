package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 封面粘性判据（[ArtworkRetention]）单测。
 *
 * 真车诊断包（2.0.16-preview 4377）里，导航页音乐卡在同一首歌内每 0.3~1.5s 跳一次封面：
 * 车机蓝牙栈把 A2DP / AVRCP 元数据分多次补发，会交替出现「带 ALBUM_ART」和
 * 「只有描述文本、没有图」两种样本。按样本各自解析封面，卡片就在真封面和占位音符之间闪。
 *
 * 蓝牙栈的补发节奏在模拟器上复现不了，所以**判据必须在 JVM 上钉死**：
 * 什么时候允许沿用上一份封面，什么时候必须老老实实退回占位图。
 */
class ArtworkRetentionTest {

    private val bt = "com.android.bluetooth"

    // ------------------------------------------------------------ 同一首歌 → 沿用

    @Test
    fun sameSong_yesForSameTrackOfSameSource() {
        // 最典型的补发对：先一帧只有描述文本，后一帧带图；两帧歌名/来源都一样。
        assertTrue(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "海陆风",
                pkg = bt,
                title = "海陆风",
                trackChanged = false,
            )
        )
    }

    @Test
    fun sameSong_ignoresSurroundingWhitespace() {
        // 蓝牙栈偶尔在字段里带空格/不可见字符，不该因此丢掉封面。
        assertTrue(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "  海陆风 ",
                pkg = " $bt",
                title = "海陆风",
                trackChanged = false,
            )
        )
    }

    @Test
    fun sameSong_survivesDurationJitter() {
        // 蓝牙报的时长会在 285000 / 285590 之间抖（<2s），`isTrackChanged` 不认为换歌，
        // 这里也不该因为时长抖动就把封面清掉 —— 判据里根本没有时长。
        assertTrue(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "海陆风",
                pkg = bt,
                title = "海陆风",
                trackChanged = false,
            )
        )
    }

    // ------------------------------------------------------------ 换歌 / 换源 → 不沿用

    @Test
    fun sameSong_noWhenTrackChanged() {
        // 调用方已经判成换歌（歌名变了、时长差 >2s、mediaId 变了）→ 一律不沿用，
        // 否则新歌会挂着上一首的封面。
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "海陆风",
                pkg = bt,
                title = "海陆风",
                trackChanged = true,
            )
        )
    }

    @Test
    fun sameSong_noWhenTitleDiffers() {
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "海陆风",
                pkg = bt,
                title = "模特",
                trackChanged = false,
            )
        )
    }

    @Test
    fun sameSong_noWhenSourceDiffers() {
        // 蓝牙 → 三方在线播放器：就算歌名撞了，也不是同一路音源，封面不能串。
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt,
                prevTitle = "海陆风",
                pkg = "com.example.online",
                title = "海陆风",
                trackChanged = false,
            )
        )
    }

    // ------------------------------------------------------------ 没歌 / 拿不到字段 → 不沿用

    @Test
    fun sameSong_noForEmptyTitles() {
        // 「暂无播放」/空歌名不是「同一首歌」：那是没歌，该退占位图。
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt, prevTitle = "", pkg = bt, title = "", trackChanged = false,
            )
        )
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt, prevTitle = "海陆风", pkg = bt, title = "", trackChanged = false,
            )
        )
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt, prevTitle = "", pkg = bt, title = "海陆风", trackChanged = false,
            )
        )
    }

    @Test
    fun sameSong_noForEmptyPackages() {
        // 拿不到包名就无法证明是同一路音源 → 不粘图（宁可短暂没图，也不挂错封面）。
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = null, prevTitle = "海陆风", pkg = bt, title = "海陆风", trackChanged = false,
            )
        )
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = bt, prevTitle = "海陆风", pkg = "", title = "海陆风", trackChanged = false,
            )
        )
        assertFalse(
            ArtworkRetention.sameSong(
                prevPkg = null, prevTitle = "海陆风", pkg = null, title = "海陆风", trackChanged = false,
            )
        )
    }

    @Test
    fun fromStickyMarker_isStable() {
        // 排障日志 `artFrom=沿用` 是报告里的对照口径，别随手改名。
        assertEquals("沿用", ArtworkRetention.FROM_STICKY)
    }
}
