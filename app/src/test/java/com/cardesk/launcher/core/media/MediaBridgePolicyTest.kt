package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第八十七轮：OEM MediaCenter 桥的准入 / 接线规则（[MediaBridgePolicy]）单测。
 *
 * 真车上没有原车 SDK 就没法验这条反射链，所以**边界必须在 JVM 上钉死**：
 * 谁能进白名单、什么时候抢播放权、暂停要上报什么值、诊断字段有哪些。
 */
class MediaBridgePolicyTest {

    // ------------------------------------------------------------ 谁能进白名单

    @Test
    fun eligiblePackages_onlyThirdPartyOnlinePlayers() {
        // 顺序固定（日志 / 报告按它对照），内容只有三方在线播放器
        assertEquals(
            listOf(
                "com.netease.cloudmusic.iot",
                "com.tencent.qqmusiccar",
                "com.tencent.qqmusic",
                "com.luna.music.car",
            ),
            MediaBridgePolicy.eligiblePackages(),
        )
        assertTrue(MediaBridgePolicy.eligiblePackages().contains("com.netease.cloudmusic.iot"))
    }

    @Test
    fun isEligible_acceptsExactlyTheWhitelist() {
        assertTrue(MediaBridgePolicy.isEligible("com.netease.cloudmusic.iot"))
        assertTrue(MediaBridgePolicy.isEligible("com.tencent.qqmusiccar"))
        assertTrue(MediaBridgePolicy.isEligible("com.tencent.qqmusic"))
        // 第127轮：汽水音乐车机版也是三方在线播放器，必须能接管播放权
        assertTrue(MediaBridgePolicy.isEligible("com.luna.music.car"))
        // 容错空格（会话包名偶尔带空白）
        assertTrue(MediaBridgePolicy.isEligible(" com.tencent.qqmusic "))
    }

    @Test
    fun isEligible_rejectsEverythingElseIncludingOnesRadioAndBt() {
        // 红线：原车收音机 / USB / 蓝牙 / 系统多媒体有自己的 owner，绝不接管
        assertFalse(MediaBridgePolicy.isEligible("ecarx.xsf.mediacenter"))
        assertFalse(MediaBridgePolicy.isEligible("com.ecarx.multimedia"))
        assertFalse(MediaBridgePolicy.isEligible("com.android.bluetooth"))
        assertFalse(MediaBridgePolicy.isEligible("com.ecarx.radio"))
        // 手机版网易云不是车机版（它没那套按键行为）
        assertFalse(MediaBridgePolicy.isEligible("com.netease.cloudmusic"))
        assertFalse(MediaBridgePolicy.isEligible(null))
        assertFalse(MediaBridgePolicy.isEligible(""))
        assertFalse(MediaBridgePolicy.isEligible("   "))
    }

    // ------------------------------------------------------------ 抢播放权

    @Test
    fun shouldAcquire_onlyWhenPlayingAndSomethingChanged() {
        // 刚开始播（暂停→播放）
        assertTrue(MediaBridgePolicy.shouldAcquire(playing = true, stateChanged = true, sourceChanged = false))
        // 换了来源（网易云→QQ 音乐）且正在播
        assertTrue(MediaBridgePolicy.shouldAcquire(playing = true, stateChanged = false, sourceChanged = true))
        // 两个都变
        assertTrue(MediaBridgePolicy.shouldAcquire(playing = true, stateChanged = true, sourceChanged = true))
    }

    @Test
    fun shouldAcquire_neverWhenPaused() {
        // 暂停时抢播放权会让原车把「当前音频源」切到在线音乐，
        // 而用户其实可能在听收音机 —— 所以任何变化都不抢。
        assertFalse(MediaBridgePolicy.shouldAcquire(playing = false, stateChanged = true, sourceChanged = true))
        assertFalse(MediaBridgePolicy.shouldAcquire(playing = false, stateChanged = true, sourceChanged = false))
        assertFalse(MediaBridgePolicy.shouldAcquire(playing = false, stateChanged = false, sourceChanged = true))
    }

    @Test
    fun shouldAcquire_neverWhenNothingChanged() {
        // 每 200ms 一 tick 都抢会把原车播放权来回甩，必须只在变化时抢一次
        assertFalse(MediaBridgePolicy.shouldAcquire(playing = true, stateChanged = false, sourceChanged = false))
    }

    // ------------------------------------------------------------ 上报给原车的播放状态

    @Test
    fun wirePlayback_matchesOriginalProtocolValues() {
        // 原车 IMusicPlaybackInfo.getPlaybackStatus：1 = 播放中，0 = 非播放（不是布尔）
        assertEquals(1, MediaBridgePolicy.wirePlayback(true))
        assertEquals(0, MediaBridgePolicy.wirePlayback(false))
    }

    // ------------------------------------------------------------ 诊断字段

    @Test
    fun snapshotKeywords_areFlatStableAndComplete() {
        val keys = MediaBridgePolicy.snapshotKeywords()
        assertEquals(
            listOf(
                "registered",
                "playbackAccepted",
                "playClaimed",
                "bound",
                "sourceType",
                "sourceKind",
                "source",
                "controlTarget",
                // 第203轮：样本清空后，方控回退用的最后已知来源
                "lastBridgeableSource",
                "title",
                // 第132轮：仪表有没有图
                "artwork",
                "artworkSource",
                // 第135轮：方控有没有被我们接管
                "claimTarget",
                "nativeSourcePlaying",
                "callbackCount",
                "lastCallback",
                "reason",
            ),
            keys,
        )
        // 顺序即设置页展示顺序，且不许有重复
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun diagnosticLabelsCoverEveryKeyword() {
        // 设置页要靠 labelFor 显示中文；漏一个字段就等于设置页多一行英文键名
        MediaBridgePolicy.snapshotKeywords().forEach { key ->
            assertTrue(
                "字段 $key 缺少中文标签",
                MediaBridgePolicy.labelFor(key) != key,
            )
        }
        assertEquals("当前状态说明", MediaBridgePolicy.labelFor("reason"))
        // 未知键原样返回，不抛
        assertEquals("unknown-key", MediaBridgePolicy.labelFor("unknown-key"))
    }

    @Test
    fun onlineSourceType_isSix() {
        // 原车协议常量：在线音乐 = 6（UNI 的 ONLINE）
        assertEquals(6, MediaBridgePolicy.ONLINE_SOURCE_TYPE)
    }

    // ------------------------------------------------------------ 来源合并（第126轮）

    @Test
    fun pickSource_sessionWinsOverBroadcast() {
        // 真的有别的 App 接管了会话 → 广播那份让位。
        // 否则仪表上会一直挂着上一首 QQ 音乐的歌。
        assertEquals(
            MediaBridgePolicy.BridgeSource.SESSION,
            MediaBridgePolicy.pickSource(sessionAvailable = true, broadcastAvailable = true),
        )
    }

    @Test
    fun pickSource_broadcastUsedWhenNoSession() {
        // QQ 音乐车机版没有可用会话 → 只能用广播那份。
        // 不然桥拿不到样本 → 不注册到原车 → 方控还在爱趣听上（真车现象）。
        assertEquals(
            MediaBridgePolicy.BridgeSource.BROADCAST,
            MediaBridgePolicy.pickSource(sessionAvailable = false, broadcastAvailable = true),
        )
    }

    @Test
    fun pickSource_noneWhenBothMissing() {
        assertEquals(
            MediaBridgePolicy.BridgeSource.NONE,
            MediaBridgePolicy.pickSource(sessionAvailable = false, broadcastAvailable = false),
        )
    }

    // ------------------------------------------------------------ 第128轮：解耦「方控」与「歌名」

    @Test
    fun shouldRegister_doesNotRequireAnySample() {
        // 真车诊断包：bound=true 但 registered=false、callbackCount=0、
        // reason 停在「正在连接原车媒体中心」—— 说明 registerMusic 一次都没被调用过。
        // 卡住它的就是「必须先有样本（歌名）」。
        // 现在：只要桥在跑、Binder 就绪、还没注册 → 就该注册。
        assertTrue(MediaBridgePolicy.shouldRegister(running = true, apiReady = true, registered = false))
    }

    @Test
    fun shouldRegister_notWhenNotRunningOrNotReadyOrAlreadyRegistered() {
        assertFalse(MediaBridgePolicy.shouldRegister(running = false, apiReady = true, registered = false))
        assertFalse(MediaBridgePolicy.shouldRegister(running = true, apiReady = false, registered = false))
        assertFalse(MediaBridgePolicy.shouldRegister(running = true, apiReady = true, registered = true))
    }

    @Test
    fun controlTarget_prefersSampleSource() {
        // 有歌名时以歌名的来源为准（正在放的就是它）
        assertEquals(
            "com.netease.cloudmusic.iot",
            MediaBridgePolicy.controlTargetFor("com.netease.cloudmusic.iot", "com.tencent.qqmusiccar"),
        )
    }

    @Test
    fun controlTarget_fallsBackToChosenSourceWhenNoSample() {
        // 没有歌名（QQ 音乐车机版的常态）→ 用「用户选的媒体源」当兜底目标。
        assertEquals(
            "com.tencent.qqmusiccar",
            MediaBridgePolicy.controlTargetFor("", "com.tencent.qqmusiccar"),
        )
        assertEquals(
            "com.tencent.qqmusiccar",
            MediaBridgePolicy.controlTargetFor(null, "com.tencent.qqmusiccar"),
        )
        // 样本来源是空白字符时也算没有
        assertEquals(
            "com.tencent.qqmusiccar",
            MediaBridgePolicy.controlTargetFor("   ", "com.tencent.qqmusiccar"),
        )
    }

    @Test
    fun controlTarget_emptyWhenNeitherAvailable() {
        assertEquals("", MediaBridgePolicy.controlTargetFor(null, null))
        assertEquals("", MediaBridgePolicy.controlTargetFor("", ""))
    }

    @Test
    fun acceptsControl_thirdPartyPlayersAndSystemBluetooth() {
        // 方控能发给：三方在线播放器（音频） + 系统蓝牙音乐（音频），
        // 后者在车机上没有自己的 MediaCenter 客户端 —— 仪表和方控本来就收不到它，
        // 由桥转报（见 MediaBridgePolicy.isBridgeable）。
        // 原车收音机 / USB / 系统多媒体仍然不碰。
        assertTrue(MediaBridgePolicy.acceptsControl("com.tencent.qqmusiccar"))
        assertTrue(MediaBridgePolicy.acceptsControl("com.netease.cloudmusic.iot"))
        assertTrue(MediaBridgePolicy.acceptsControl("com.luna.music.car"))
        assertTrue(MediaBridgePolicy.acceptsControl("com.android.bluetooth"))
        assertFalse(MediaBridgePolicy.acceptsControl("com.tencent.wecarflow"))
        assertFalse(MediaBridgePolicy.acceptsControl("com.ecarx.radio"))
        assertFalse(MediaBridgePolicy.acceptsControl("com.ecarx.multimedia"))
        assertFalse(MediaBridgePolicy.acceptsControl(null))
        assertFalse(MediaBridgePolicy.acceptsControl(""))
    }

    // ------------------------------------------------------------ 第135轮：主动 claim

    @Test
    fun shouldClaim_yesWhenRegisteredAndTargetIsThirdPartyPlayer() {
        // 对标 App「启用即 claim」：注册成功 + 目标是三方在线播放器 → 主动接管播放入口。
        assertTrue(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.tencent.qqmusiccar",
                claimedTarget = null,
                nativeSourcePlaying = false,
            )
        )
    }

    @Test
    fun shouldClaim_noWhenNotRegisteredYet() {
        // 没注册就没有令牌，claim 无从谈起。
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = false,
                target = "com.tencent.qqmusiccar",
                claimedTarget = null,
                nativeSourcePlaying = false,
            )
        )
    }

    @Test
    fun shouldClaim_noForRadioUsbAndNativeAudio() {
        // 红线：原车收音机 / USB / 系统多媒体 / 车机自带播放器，一概不碰。
        for (pkg in listOf(
            "com.tencent.wecarflow",
            "com.ecarx.media",
            "com.ecarx.radio",
            "",
        )) {
            assertFalse(
                "不该 claim $pkg",
                MediaBridgePolicy.shouldClaim(
                    registered = true,
                    target = pkg,
                    claimedTarget = null,
                    nativeSourcePlaying = false,
                )
            )
        }
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = null,
                claimedTarget = null,
                nativeSourcePlaying = false,
            )
        )
    }

    @Test
    fun shouldClaim_noForSystemBluetooth() {
        // 蓝牙音乐只转报，**绝不 claim**（BUG-20261203-04）。
        // claim = `requestPlay` + `updateCurrentSourceType`，原车会把当前音源切到桥身上，
        // 手机那条 A2DP 通路随即被原车暂停：日志里 claim 之后约 1.7 秒手机就停了，
        // 用户听到的是「刚连上没声音，过一会儿还自己暂停」。
        for (pkg in listOf(
            "com.android.bluetooth",
            "com.ecarx.btmusic",
        )) {
            assertFalse(
                "蓝牙不该 claim $pkg",
                MediaBridgePolicy.shouldClaim(
                    registered = true,
                    target = pkg,
                    claimedTarget = null,
                    nativeSourcePlaying = false,
                ),
            )
        }
        // 但「能桥接」的契约不变：注册 + 转报歌名/播放态/进度照旧，
        // 仪表上的蓝牙播放状态和方控转发都靠这条链路。
        assertTrue(MediaBridgePolicy.isBridgeable("com.android.bluetooth"))
        assertTrue(MediaBridgePolicy.acceptsControl("com.android.bluetooth"))
        assertTrue(MediaBridgePolicy.isRelayOnly("com.android.bluetooth"))
        assertTrue(MediaBridgePolicy.isRelayOnly("com.ecarx.btmusic"))
        // 三方在线播放器不是「只转报」，照旧可以 claim
        assertFalse(MediaBridgePolicy.isRelayOnly(MediaBridgePolicy.eligiblePackages().first()))
        assertFalse(MediaBridgePolicy.isRelayOnly(null))
        assertFalse(MediaBridgePolicy.isRelayOnly(""))
    }

    @Test
    fun shouldClaim_noWhenNativeSourceIsPlaying() {
        // 对标 App SessionBridge.pushToMediaCenter 开头就是
        // `else if (isNativeSystemMediaSource(pkg)) { ...skip... }` ——
        // 用户正在听电台时对标 App 自己都不 claim，我们照做。
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.tencent.qqmusiccar",
                claimedTarget = null,
                nativeSourcePlaying = true,
            )
        )
    }

    @Test
    fun shouldClaim_noWhenAlreadyClaimedForThatTarget() {
        // 只 claim 一次：不跟用户在车机里手动切源来回打架。
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.tencent.qqmusiccar",
                claimedTarget = "com.tencent.qqmusiccar",
                nativeSourcePlaying = false,
            )
        )
        // 目标换了 → 可以再 claim 一次
        assertTrue(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.netease.cloudmusic.iot",
                claimedTarget = "com.tencent.qqmusiccar",
                nativeSourcePlaying = false,
            )
        )
    }

    @Test
    fun hasNativeSourcePlaying_detectsNonThirdPartyPlayingSources() {
        // 对标 App 口径：车机自带音源（爱趣听一类）在放的时候，对标 App 自己都不 claim。
        assertTrue(
            MediaBridgePolicy.hasNativeSourcePlaying(
                listOf("com.tencent.wecarflow"),
            )
        )
        assertTrue(
            MediaBridgePolicy.hasNativeSourcePlaying(
                listOf("com.tencent.wecarflow", "com.ecarx.multimedia"),
            )
        )
        // 系统蓝牙音乐**不算**「车机自带音源」：它由桥转报，
        // 一接上手机就让出方控的话，仪表永远看不到蓝牙歌名、方控也永远落不到它身上。
        assertFalse(
            MediaBridgePolicy.hasNativeSourcePlaying(
                listOf("com.android.bluetooth"),
            )
        )
        // 蓝牙和三方同时存在也不算 —— 蓝牙不是让出的理由
        assertFalse(
            MediaBridgePolicy.hasNativeSourcePlaying(
                listOf("com.tencent.qqmusiccar", "com.android.bluetooth"),
            )
        )
        // 三方在线播放器在放 → 不是「车机自带音源在放」→ 正常 claim
        assertFalse(
            MediaBridgePolicy.hasNativeSourcePlaying(
                listOf("com.tencent.qqmusiccar"),
            )
        )
        assertFalse(MediaBridgePolicy.hasNativeSourcePlaying(emptyList()))
        // 空包名不算（那是「没有会话」，不是「车机自带音源在放」）
        assertFalse(MediaBridgePolicy.hasNativeSourcePlaying(listOf("")))
        // 原车 mediacenter 壳会话不算真实自带播放器
        assertFalse(MediaBridgePolicy.hasNativeSourcePlaying(listOf("ecarx.xsf.mediacenter")))
    }

    @Test
    fun isNativeSource_identifiesNativePlayersExcludingMediaCenterShellAndBluetooth() {
        assertTrue(MediaBridgePolicy.isNativeSource("com.tencent.wecarflow"))
        assertTrue(MediaBridgePolicy.isNativeSource("com.ecarx.multimedia"))
        // 蓝牙音乐由桥转报（它不是原车自带音源，也不该触发让出）
        assertFalse(MediaBridgePolicy.isNativeSource("com.android.bluetooth"))
        assertFalse(MediaBridgePolicy.isNativeSource("com.ecarx.btmusic"))
        assertFalse(MediaBridgePolicy.isNativeSource("ecarx.xsf.mediacenter"))
        assertFalse(MediaBridgePolicy.isNativeSource("com.tencent.qqmusiccar"))
        assertFalse(MediaBridgePolicy.isNativeSource("com.netease.cloudmusic.iot"))
        assertFalse(MediaBridgePolicy.isNativeSource("com.luna.music.car"))
        assertFalse(MediaBridgePolicy.isNativeSource(""))
        assertFalse(MediaBridgePolicy.isNativeSource(null))
    }

    @Test
    fun shouldRegister_blockedWhenNativeSourceIsActive() {
        assertFalse(
            MediaBridgePolicy.shouldRegister(
                running = true,
                apiReady = true,
                registered = false,
                nativeSourcePlaying = true,
            ),
        )
    }

    @Test
    fun shouldYieldToNative_yieldsForPlayingBoundOrLockedAiquting() {
        // 爱趣听正在出声 → 让出
        assertTrue(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.tencent.wecarflow"),
                activeSessionPkg = null,
                lockedPkg = "com.tencent.qqmusiccar",
            ),
        )
        // 爱趣听刚暂停（未出声但仍为当前绑定会话）→ 继续让出，不能抢回 MediaCenter
        assertTrue(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = emptyList(),
                activeSessionPkg = "com.tencent.wecarflow",
                lockedPkg = "com.tencent.qqmusiccar",
            ),
        )
        // 用户显式选中多媒体（锁定爱趣听）→ 让出
        assertTrue(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = emptyList(),
                activeSessionPkg = null,
                lockedPkg = "com.tencent.wecarflow",
            ),
        )
        // 仅存在 mediacenter 壳会话 + 三方播放器 → 不让出
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.tencent.qqmusiccar"),
                activeSessionPkg = "ecarx.xsf.mediacenter",
                lockedPkg = "com.tencent.qqmusiccar",
            ),
        )
        // 切回三方在线播放器（无原生音源活跃）→ 不让出，允许重新注册与接管
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.netease.cloudmusic.iot"),
                activeSessionPkg = "com.netease.cloudmusic.iot",
                lockedPkg = "com.netease.cloudmusic.iot",
            ),
        )
        // 系统蓝牙音乐在放 / 是当前绑定会话 / 被用户选为来源 → 都不让出（它由桥转报）
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.android.bluetooth"),
                activeSessionPkg = null,
                lockedPkg = "",
            ),
        )
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.android.bluetooth"),
                activeSessionPkg = "com.android.bluetooth",
                lockedPkg = "com.android.bluetooth",
            ),
        )
        // 蓝牙和车机自带音源同时在放 → 仍然让出（别打断用户正在听的电台）
        assertTrue(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.android.bluetooth", "com.tencent.wecarflow"),
                activeSessionPkg = "com.android.bluetooth",
                lockedPkg = "com.android.bluetooth",
            ),
        )
    }

    @Test
    fun shouldYieldToNative_lockedNativeLosesToActuallyPlayingBridgeableSource() {
        val eligible = MediaBridgePolicy.eligiblePackages().first()
        val native = "com.example.oem.player"

        // 锁了车机自带音源，但手机蓝牙正在放 → 不让出。
        // 否则桥会永久注销：手机被暂停、仪表和方控都拿不到蓝牙（BUG-20261202-04）。
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.android.bluetooth"),
                activeSessionPkg = null,
                lockedPkg = native,
            ),
        )

        // 锁了车机自带音源，但三方在线播放器正在放 → 也不让（锁只是偏好，不是一票否决）。
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf(eligible),
                activeSessionPkg = eligible,
                lockedPkg = native,
            ),
        )

        // 什么都没在放 → 仍然让出，保留早期修复的意图（用户选定的车机音源别被抢走）。
        assertTrue(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = emptyList(),
                activeSessionPkg = null,
                lockedPkg = native,
            ),
        )
    }

    @Test
    fun snapshotKeywords_includeClaimDiagnostics() {
        // 真车排障第一眼要看的两行：接管了没有、接管的是谁。
        val keys = MediaBridgePolicy.snapshotKeywords()
        assertTrue(keys.contains("claimTarget"))
        assertTrue(keys.contains("nativeSourcePlaying"))
        assertTrue(keys.contains("lastBridgeableSource"))
        assertEquals("已接管的播放入口", MediaBridgePolicy.labelFor("claimTarget"))
        assertEquals("车机自带音源正在放", MediaBridgePolicy.labelFor("nativeSourcePlaying"))
        assertEquals("最后已知可桥接来源", MediaBridgePolicy.labelFor("lastBridgeableSource"))
    }

    // ------------------------------------------------------------ 系统蓝牙音乐（本次修复）

    @Test
    fun isBluetoothSource_recognizesSystemA2dpSessions() {
        // 各家 ROM 的蓝牙包名不同，按特征认（与桌面识别蓝牙来源的口径一致）
        assertTrue(MediaBridgePolicy.isBluetoothSource("com.android.bluetooth"))
        assertTrue(MediaBridgePolicy.isBluetoothSource("  com.android.bluetooth  "))
        assertTrue(MediaBridgePolicy.isBluetoothSource("com.ecarx.btmusic"))
        assertTrue(MediaBridgePolicy.isBluetoothSource("com.ecarx.bluetooth"))
        assertTrue(MediaBridgePolicy.isBluetoothSource("com.example.a2dp"))
        assertTrue(MediaBridgePolicy.isBluetoothSource("com.example.avrcp"))
        // 不能误伤别的来源
        assertFalse(MediaBridgePolicy.isBluetoothSource("com.tencent.wecarflow"))
        assertFalse(MediaBridgePolicy.isBluetoothSource("com.ecarx.multimedia"))
        assertFalse(MediaBridgePolicy.isBluetoothSource("com.ecarx.radio"))
        assertFalse(MediaBridgePolicy.isBluetoothSource("com.cardesk.launcher"))
        assertFalse(MediaBridgePolicy.isBluetoothSource(""))
        assertFalse(MediaBridgePolicy.isBluetoothSource(null))
    }

    @Test
    fun isBridgeable_coversPlayersAndBluetoothButNotNativeOwners() {
        // 能桥接 = 三方在线播放器 + 系统蓝牙音乐
        assertTrue(MediaBridgePolicy.isBridgeable("com.tencent.qqmusiccar"))
        assertTrue(MediaBridgePolicy.isBridgeable("com.android.bluetooth"))
        // 蓝牙**不在**注册白名单里：它不该被当成三方播放器（也不该被 launch 到设置页）
        assertFalse(MediaBridgePolicy.isEligible("com.android.bluetooth"))
        // 有自己的 owner 的音源仍然不桥接
        assertFalse(MediaBridgePolicy.isBridgeable("com.ecarx.radio"))
        assertFalse(MediaBridgePolicy.isBridgeable("com.ecarx.multimedia"))
        assertFalse(MediaBridgePolicy.isBridgeable("com.tencent.wecarflow"))
        assertFalse(MediaBridgePolicy.isBridgeable(""))
        assertFalse(MediaBridgePolicy.isBridgeable(null))
    }

    @Test
    fun bluetooth_playbackStateIsReportedToCluster() {
        // 仪表上的播放/暂停图标来自 updateMusicPlaybackState：
        // 1 = 播放中，0 = 非播放（原车协议不是布尔）。
        assertEquals(1, MediaBridgePolicy.wirePlayback(true))
        assertEquals(0, MediaBridgePolicy.wirePlayback(false))
        // 手机上暂停（只有播放态变化）→ 不抢播放权，但状态要上报 0
        assertFalse(
            MediaBridgePolicy.shouldAcquire(
                playing = false,
                stateChanged = true,
                sourceChanged = false,
            )
        )
        // 手机开始放 / 换了一首歌（会话换来源）→ 抢一次，原车才知道当前音源是桥
        assertTrue(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = false,
            )
        )
        assertTrue(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = true,
            )
        )
        // 蓝牙来源**一律不 acquire**：哪怕播放态/来源都在变，也不能发 `requestPlay`，
        // 否则原车把当前音源切走 → 手机 A2DP 被暂停（BUG-20261203-04）。
        assertFalse(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = false,
                source = "com.android.bluetooth",
            )
        )
        assertFalse(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = true,
                source = "com.ecarx.btmusic",
            )
        )
        // 三方在线播放器不受这条限制（默认 source = null 时行为也保持原样）
        assertTrue(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = false,
                source = MediaBridgePolicy.eligiblePackages().first(),
            )
        )
        assertTrue(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = false,
            )
        )
    }

    @Test
    fun bluetooth_registersButNeverClaimsWhilePhonePlays() {
        // 蓝牙在放时 `nativeSourcePlaying()` 必须为 false，否则桥一接上手机就
        // `unregister` 让出方控 —— 这正是线上「桌面能放、仪表不显示、切歌没反应」的根因。
        val native = MediaBridgePolicy.hasNativeSourcePlaying(listOf("com.android.bluetooth"))
        assertFalse(native)
        assertTrue(
            MediaBridgePolicy.shouldRegister(
                running = true,
                apiReady = true,
                registered = false,
                nativeSourcePlaying = native,
            )
        )
        // 注册照旧（仪表要显示歌名、方控要能转给手机），但**不 claim**：
        // claim 会 requestPlay，把手机那条 A2DP 通路暂停掉（BUG-20261203-04）。
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.android.bluetooth",
                claimedTarget = null,
                nativeSourcePlaying = native,
            )
        )
        // 播放态一变就想 acquire 的那条路径同样要拦住
        assertFalse(
            MediaBridgePolicy.shouldAcquire(
                playing = true,
                stateChanged = true,
                sourceChanged = true,
                source = "com.android.bluetooth",
            )
        )
        // 手机暂停（会话仍在、没有出声）→ 注册保持、不注销
        assertTrue(
            MediaBridgePolicy.shouldRegister(
                running = true,
                apiReady = true,
                registered = false,
                nativeSourcePlaying = MediaBridgePolicy.hasNativeSourcePlaying(
                    listOf("com.android.bluetooth"),
                ),
            )
        )
    }

    @Test
    fun bluetooth_nextPreviousRoutesToBluetoothPackage() {
        // 仪表/方向盘按键会带着「当前样本来源」过来；蓝牙在放时目标必须是蓝牙包，
        // 否则按键会在 acceptsControl 那一步被丢掉。
        assertEquals(
            "com.android.bluetooth",
            MediaBridgePolicy.controlTargetFor("com.android.bluetooth", "com.tencent.qqmusiccar"),
        )
        assertTrue(MediaBridgePolicy.acceptsControl("com.android.bluetooth"))
        // 手机暂停后样本来源仍在 → 目标仍在蓝牙上（暂停时按下一曲要能唤醒它）
        assertEquals(
            "com.android.bluetooth",
            MediaBridgePolicy.controlTargetFor("com.android.bluetooth", ""),
        )
        // 其它 ROM 的蓝牙包名同样能收方控
        assertTrue(MediaBridgePolicy.acceptsControl("com.ecarx.btmusic"))
        assertEquals(
            "com.ecarx.btmusic",
            MediaBridgePolicy.controlTargetFor("com.ecarx.btmusic", null),
        )
    }

    @Test
    fun bluetoothAndOnlineApp_claimOnlyForOnlineTarget() {
        // 蓝牙在放 → 不接管（只转报）
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.android.bluetooth",
                claimedTarget = null,
                nativeSourcePlaying = false,
            )
        )
        // 手机停掉蓝牙、车机上开三方播放器 → 目标变了，允许 claim 一次
        assertTrue(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.netease.cloudmusic.iot",
                claimedTarget = "com.android.bluetooth",
                nativeSourcePlaying = false,
            )
        )
        // 反向：从三方播回蓝牙（手机又连上放歌）→ **不允许**：这时候 claim
        // 正好会把刚出声的手机暂停掉，是最典型的「刚连上就被暂停」场景。
        assertFalse(
            MediaBridgePolicy.shouldClaim(
                registered = true,
                target = "com.android.bluetooth",
                claimedTarget = "com.netease.cloudmusic.iot",
                nativeSourcePlaying = false,
            )
        )
        // 切到蓝牙期间，蓝牙不算「车机自带音源在放」→ 不拦注册、不触发让出
        assertFalse(
            MediaBridgePolicy.shouldYieldToNative(
                playingPackages = listOf("com.android.bluetooth"),
                activeSessionPkg = "com.android.bluetooth",
                lockedPkg = "",
            )
        )
    }

    @Test
    fun bluetoothFocusOwnerReleasesButStillNotNativeSource() {
        // 蓝牙「在放」时我们不让出（否则仪表永远没有它）……
        assertFalse(MediaBridgePolicy.isNativeSource("com.android.bluetooth"))
        // ……但原车焦点要是真被蓝牙客户端抢走了，我们已不是 owner，必须注销让位。
        assertTrue(MediaBridgePolicy.isForeignFocusOwner("com.android.bluetooth"))
        assertTrue(MediaBridgePolicy.isForeignFocusOwner("com.ecarx.btmusic"))
        // 爱趣听 / 系统多媒体照旧算「别人」；三方播放器与空值不算。
        assertTrue(MediaBridgePolicy.isForeignFocusOwner("com.tencent.wecarflow"))
        assertTrue(MediaBridgePolicy.isForeignFocusOwner("com.ecarx.multimedia"))
        assertFalse(MediaBridgePolicy.isForeignFocusOwner("com.netease.cloudmusic.iot"))
        assertFalse(MediaBridgePolicy.isForeignFocusOwner("ecarx.xsf.mediacenter"))
        assertFalse(MediaBridgePolicy.isForeignFocusOwner(""))
        assertFalse(MediaBridgePolicy.isForeignFocusOwner(null))
    }
}
