package com.cardesk.launcher.ui.shell

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import com.cardesk.launcher.R
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * Dock 按键的点击音效。
 *
 * ## 为什么自己做，而不是 `View.playSoundEffect(CLICK)`
 *
 * 用户反馈「Dock 栏按钮点击没有声音」。整个工程此前**从来没有**任何点击音
 * （`git log -S playSoundEffect`、`-S SoundPool` 都是空的），所以这不是某轮改坏的，
 * 是这块能力一直没做。
 *
 * 用系统的 `playSoundEffect(SoundEffectConstants.CLICK)` 看起来很省事，但它依赖
 * `AudioManager` 的**系统音效开关**（`Settings.System.SOUND_EFFECTS_ENABLED`）和
 * 车机镜像里 framework-res 的音效资源 —— 车机上这两样经常是关的/没有的，
 * 结果就是「代码跑了、没声音」，等于没修。所以这里随包带一个 45ms 的合成「嗒」
 * （res/raw/dock_click.wav，4KB，程序生成，无版权问题），用 SoundPool 自己放。
 *
 * ## 生命周期
 *
 * SoundPool 是进程级单例：第一次播时才创建并异步 [SoundPool.load]，
 * 加载完成前的那几下点击直接跳过（不会排队、不会攒一堆延迟音）。
 * 音量压在中档（[VOLUME]），别在车里炸一下。
 */
object DockClickSound {

    /** 点击音开关（设置 → Dock 与导航栏 → 按键音效）。默认开。 */
    const val KEY_ENABLED = "dock_click_sound"

    private const val VOLUME = 0.45f
    private const val MAX_STREAMS = 3

    private var pool: SoundPool? = null
    private var soundId = 0
    private var prefs: Prefs? = null

    /** 播放一下。没加载好、或用户关了开关，就静默返回。 */
    fun play(context: Context) {
        val p = prefs ?: Prefs(context.applicationContext).also { prefs = it }
        if (!p.flag(KEY_ENABLED, true)) return
        val id = soundId
        if (id == 0) return
        val sp = pool ?: return
        runCatching {
            sp.play(id, VOLUME, VOLUME, 1, 0, 1f)
        }.onFailure { Logx.w(LogTags.DOCK, "Dock 点击音播放失败", it) }
    }

    /** 确保音效已加载（DockBarView 挂到窗口时调一次）。 */
    fun load(context: Context) {
        if (pool != null) return
        runCatching {
            val app = context.applicationContext
            val attrs = AudioAttributes.Builder()
                // 车机上音量旋钮管的是多媒体流；用 STREAM_SYSTEM 容易被系统静音。
                .setLegacyStreamType(AudioManager.STREAM_MUSIC)
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val sp = SoundPool.Builder()
                .setMaxStreams(MAX_STREAMS)
                .setAudioAttributes(attrs)
                .build()
            sp.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) soundId = sampleId else Logx.w(LogTags.DOCK, "Dock 点击音加载失败", "status" to status)
            }
            pool = sp
            sp.load(app, R.raw.dock_click, 1)
        }.onFailure { Logx.w(LogTags.DOCK, "Dock 点击音初始化失败", it) }
    }

    /** 进程退出/测试清理时用（正常业务里不需要调）。 */
    fun release() {
        runCatching { pool?.release() }
        pool = null
        soundId = 0
        prefs = null
    }
}
