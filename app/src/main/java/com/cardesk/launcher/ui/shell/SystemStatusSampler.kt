package com.cardesk.launcher.ui.shell

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.cardesk.launcher.core.SystemStatusPolicy
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 状态栏连接状态**采样器**（第138轮，Android 侧）。
 *
 * 采样口径见 [SystemStatusPolicy]（纯逻辑那一份）。
 * 这里只负责**把真机状态读出来**，并按「**变了才回调**」往上送。
 *
 * ## 四条链路分别怎么读
 *
 * | 图标 | 数据源 | 说明 |
 * |---|---|---|
 * | WiFi | `ConnectivityManager` + `WifiManager` | 连没连 / 信号等级（`calculateSignalLevel(rssi, 5)` → 0..4） |
 * | 热点 | `WifiManager.isWifiApEnabled`（**反射**） | 隐藏 API；读不到就**不显示**（不猜） |
 * | 蓝牙 | `BluetoothAdapter` | 开没开 / 有没有连上（A2DP 或通话任一） |
 * | 蜂窝 | **车机 TBox**（`com.ecarx.xui.adaptapi.tbox.TBox`） | 车机自己的 4G 信号，见下 |
 *
 * ## 蜂窝信号为什么走 TBox 而不是 TelephonyManager
 *
 * `TelephonyManager.getDataNetworkType()` / `getSignalStrength()` 在 Android 9+
 * 需要 `READ_PHONE_STATE`（dangerous 权限，平台签名也拿不到，除非额外 `pm grant`）。
 *
 * 而这台车机的**车机 SDK 本身就带 TBox**：
 *
 * ```
 * com.ecarx.xui.adaptapi.tbox.TBox.create(Context)
 *   ├─ getSignalStrength() : android.telephony.SignalStrength   ← 车机 4G 信号
 *   └─ getNetworkType()    : String                            ← 网络类型文案
 * ```
 *
 * 那个 `SignalStrength` 是**车机给的**（TBOX / eSIM 侧），
 * 正好就是原车状态栏那几格信号 —— 这才是「信号」该显示的东西。
 *
 * ## 采样节奏
 *
 * 后台线程 **2 秒**一轮（与参考工程一致），**只在快照变了**时才回调 ——
 * 状态栏每秒重绘，但连接状态不会每秒变，没必要每次都重算。
 */
class SystemStatusSampler(private val context: Context) {

    /** 采样回调（主线程）。 */
    fun interface Listener {
        fun onStatus(snapshot: SystemStatusPolicy.Snapshot)
    }

    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    /** 主线程 Handler（回调要落在主线程 —— 状态栏是 View）。 */
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    /** 上一份快照的指纹（变了才回调、变了才记日志）。 */
    private var lastSignature: String? = null

    /**
     * 最近一次采样的 WiFi 原始 RSSI（实车闪屏诊断，第三百零三轮）。
     * 不进快照签名（签名含原值会每 2 秒都变、日志刷屏），
     * 只在「签名变了」时随日志带出来，用于判断是不是档位边缘抖动。
     */
    @Volatile
    private var lastWifiRawRssi: Int = Int.MIN_VALUE

    /** 当前订阅者（广播触发「立刻补采」时要用）。 */
    private var listener: Listener? = null

    /**
     * ACL 已连接的设备地址（蓝牙「连上了」的最直接证据）。
     *
     * 部分车机的 profile 连接态读不出来（`getProfileConnectionState` 恒为
     * DISCONNECTED、`getConnectedDevices` 也空），只有 ACL 广播是真的 ——
     * 这种情况下就靠这里兜底，否则用户手机明明连上了，状态栏还是灰的。
     */
    private val aclDevices: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    /** 上一次蓝牙「已连接」口径（变了才打日志，避免 2 秒一条）。 */
    private var lastBtConnected: Boolean? = null

    /**
     * 蓝牙连接事件广播（BUG-20261203-01）。
     *
     * 除了 ACL 连接/断开，还听 A2DP / HFP 的连接态变化 —— 手机上「连车机」时
     * 这几条广播的到达时间不一样，任意一条都值得立刻重采一次，
     * 不能等 2 秒轮询（用户的观感是「连上了图标还没变」）。
     */
    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action
            @Suppress("DEPRECATION")
            val device = intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) as? BluetoothDevice
            when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> device?.address?.let { aclDevices.add(it) }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> device?.address?.let { aclDevices.remove(it) }
            }
            poke()
        }
    }

    /**
     * 启动采样。
     *
     * @param listener 变化回调（**主线程**）
     */
    fun start(listener: Listener) {
        if (running) return
        running = true
        this.listener = listener
        val t = HandlerThread("cardesk-system-status").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        worker = h
        registerBtEvents()
        h.post(poll(listener))
    }

    /** 停止采样。 */
    fun stop() {
        running = false
        unregisterBtEvents()
        listener = null
        worker?.removeCallbacksAndMessages(null)
        worker = null
        thread?.quitSafely()
        thread = null
        lastSignature = null
        lastBtConnected = null
        aclDevices.clear()
    }

    private fun poll(listener: Listener): Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val h = worker ?: return
            sampleAndEmit(listener)
            if (running) h.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    /**
     * 采一次并「变了才回调」；广播触发的补采也走这里。
     *
     * 与 [poll] 分开是为了让广播补采**不额外排一轮定时任务**。
     */
    private fun sampleAndEmit(listener: Listener) {
        val snapshot = try {
            sample()
        } catch (t: Throwable) {
            Logx.w(LogTags.SYS, "系统状态采样失败", t)
            null
        } ?: return
        val sig = snapshot.signature()
        if (sig == lastSignature) return
        lastSignature = sig
        val rssi = lastWifiRawRssi
        // 实车闪屏诊断（第三百零三轮）：签名变化日志带原始 RSSI。
        Logx.i(
            LogTags.SYS, "系统状态变化",
            "status" to sig,
            "wifiRssi" to (if (rssi == Int.MIN_VALUE) "n/a" else rssi),
        )
        // 回调到**主线程**（状态栏是 View，只能在主线程改）。
        main.post {
            if (running) listener.onStatus(snapshot)
        }
    }

    /** 广播触发：立刻补采一次（不打断 2 秒轮询）。 */
    private fun poke() {
        val l = listener ?: return
        worker?.post { if (running) sampleAndEmit(l) }
    }

    private fun registerBtEvents() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        runCatching { context.applicationContext.registerReceiver(btReceiver, filter) }
            .onFailure { Logx.w(LogTags.SYS, "蓝牙连接广播注册失败", "error" to it.javaClass.simpleName) }
    }

    private fun unregisterBtEvents() {
        runCatching { context.applicationContext.unregisterReceiver(btReceiver) }
    }

    // ------------------------------------------------------------------ 采样

    /**
     * 采一次样。
     *
     * 单项失败**不影响其它项** —— 每一项各自 try/catch，
     * 读不到就是「读不到」，不猜、也不让整次采样失败。
     */
    fun sample(): SystemStatusPolicy.Snapshot {
        val wifi = readWifi()
        val hotspot = readHotspot()
        val bt = readBluetooth()
        val mobile = readMobile()
        // 排障场景（第三百零三轮实车闪屏诊断）：档位签名在两档间抖动时
        // （WiFi RSSI 在档位边缘来回跳），图标区周期性闪。
        // 原始 RSSI 只进这条日志（不进签名），用来判断「是不是边缘抖动」。
        lastWifiRawRssi = wifi.rawRssi
        return SystemStatusPolicy.Snapshot(
            wifiKnown = wifi.known,
            wifiConnected = wifi.connected,
            wifiLevel = wifi.level,
            hotspotOn = hotspot,
            mobileKnown = mobile.known,
            mobileEnabled = mobile.enabled,
            mobileLevel = mobile.level,
            mobileLabel = mobile.label,
            bluetoothKnown = bt.known,
            bluetoothEnabled = bt.enabled,
            bluetoothConnected = bt.connected,
        )
    }

    private data class WifiRead(
        val known: Boolean,
        val connected: Boolean,
        val level: Int,
        /** 原始 RSSI（dBm），只在诊断日志里出现，不进快照签名。 */
        val rawRssi: Int = Int.MIN_VALUE,
    )

    /** WiFi：连没连 + 信号等级。 */
    private fun readWifi(): WifiRead {
        val connected = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true
        }.getOrDefault(false)
        if (!connected) return WifiRead(known = true, connected = false, level = SystemStatusPolicy.LEVEL_UNKNOWN)
        val rssi = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.connectionInfo?.rssi ?: Int.MIN_VALUE
        }.getOrDefault(Int.MIN_VALUE)
        val level = if (rssi in -100..0) {
            runCatching { WifiManager.calculateSignalLevel(rssi, 5) }
                .getOrDefault(SystemStatusPolicy.LEVEL_UNKNOWN)
                .coerceIn(0, SystemStatusPolicy.LEVEL_MAX)
        } else {
            SystemStatusPolicy.LEVEL_UNKNOWN
        }
        return WifiRead(known = true, connected = true, level = level, rawRssi = rssi)
    }

    /**
     * 车机热点开没开。
     *
     * `WifiManager.isWifiApEnabled()` 是**隐藏 API**，用反射取。
     *
     * 读不到 → 当作**没开**（不显示热点图标）。
     * 宁可少显示一个图标，也不要显示一个「其实没开热点」的图标。
     */
    private fun readHotspot(): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return false
        return runCatching {
            val m = wm.javaClass.getMethod("isWifiApEnabled")
            m.invoke(wm) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private data class BtRead(
        val known: Boolean,
        val enabled: Boolean,
        val connected: Boolean,
    )

    /**
     * 蓝牙：开没开 / 有没有连上。
     *
     * ## 「连上」的口径（BUG-20261203-01 修）
     *
     * 原来是**只**看 `getProfileConnectionState(A2DP / HEADSET)`。
     * 实车上手机连上了、状态栏还是灰的 —— 说明这两个 profile 态在部分车机上
     * 读不出来（车机 BT 栈由车厂自管，profile 连接态不一定回吐给三方应用）。
     *
     * 现在按**三条证据取或**（任一条成立就算已连接）：
     *
     * | 证据 | 来源 | 说明 |
     * |---|---|---|
     * | profile | `getProfileConnectionState` | A2DP / HFP 任一 CONNECTED |
     * | devices | `BluetoothManager.getConnectedDevices` | A2DP / HFP / GATT / GATT_SERVER 任一非空 |
     * | acl | ACL 广播 | `ACTION_ACL_CONNECTED` 记下的设备地址（见 [aclDevices]） |
     *
     * 另外 [btReceiver] 收到连接/断开广播会**立刻补采**，不等 2 秒轮询 ——
     * 用户手机连上的那一刻图标就该变。
     *
     * 读失败**要说出来**（限频一条）：否则「蓝牙图标一直不出现」，
     * 排查时完全看不出是「蓝牙没开」还是「根本没读到」。
     */
    private fun readBluetooth(): BtRead {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
        if (adapter == null) {
            warnOnce("bt-adapter", "蓝牙适配器取不到", "hint" to "系统没有蓝牙或服务没起来")
            return BtRead(known = false, enabled = false, connected = false)
        }
        val enabled = runCatching { adapter.isEnabled }.getOrElse {
            warnOnce("bt-enabled", "蓝牙开关读不到", "error" to it.javaClass.simpleName)
            false
        }
        val probe = runCatching { probeConnected(adapter) }.getOrElse {
            warnOnce("bt-profile", "蓝牙连接态读不到", "error" to it.javaClass.simpleName)
            BtProbe(profile = false, devices = false, acl = aclDevices.isNotEmpty(), audio = false)
        }
        // 连接态翻转落一条 —— 实车排查时能直接看出是哪条证据成立的。
        if (lastBtConnected != probe.connected) {
            lastBtConnected = probe.connected
            Logx.i(
                LogTags.SYS, "蓝牙连接状态变化",
                "connected" to probe.connected,
                "profile" to probe.profile,
                "devices" to probe.devices,
                "acl" to probe.acl,
                "audio" to probe.audio,
            )
        }
        return BtRead(known = true, enabled = enabled, connected = probe.connected)
    }

    /** 四条连接证据的一次探测结果。 */
    private data class BtProbe(
        val profile: Boolean,
        val devices: Boolean,
        val acl: Boolean,
        val audio: Boolean,
    ) {
        val connected: Boolean get() = profile || devices || acl || audio
    }

    /** 探测蓝牙连接态（四条证据各自独立 try/catch，读不到不影响其它几条）。 */
    private fun probeConnected(adapter: BluetoothAdapter): BtProbe {
        val profile = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED ||
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val manager = runCatching {
            context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }.getOrNull()
        val devices = manager != null && CONNECTED_PROFILES.any { p ->
            runCatching { manager.getConnectedDevices(p).isNotEmpty() }.getOrDefault(false)
        }
        // 音频路由里有没有蓝牙设备 —— 车机把「手机已连」落到音频路由上时，
        // 即使 profile/ACL 都读不到，这条也在。
        val audio = runCatching {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { d ->
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            } == true
        }.getOrDefault(false)
        return BtProbe(profile = profile, devices = devices, acl = aclDevices.isNotEmpty(), audio = audio)
    }

    /**
     * 限频告警（同一类最多 60 秒一条）。
     *
     * 采样每 2 秒跑一次，不限频就是每 2 秒刷一条日志。
     */
    private fun warnOnce(key: String, msg: String, extra: Pair<String, Any>) {
        val now = System.currentTimeMillis()
        val last = warnAt[key] ?: 0L
        if (now - last < WARN_INTERVAL_MS) return
        warnAt[key] = now
        Logx.w(LogTags.SYS, msg, extra)
    }

    private val warnAt = HashMap<String, Long>()

    private data class MobileRead(
        val known: Boolean,
        val enabled: Boolean,
        val level: Int,
        val label: String,
    )

    /**
     * 车机自己的 4G 信号（走 ecarx TBox）。
     *
     * 读不到 TBox → **回落到 `ConnectivityManager`**：
     * 默认网络带 `TRANSPORT_CELLULAR` 就说明「车机在蜂窝网络上」，
     * 这时蜂窝图标**该出现**，只是强度读不到（画弱色空图标）。
     *
     * 回落这一刀是为了对齐参考工程：那边 `mobileKnown` 是「TelephonyManager 拿得到」
     * 就为真，所以蜂窝图标几乎一直显示。我们不能因为 TBox 缺失就**整个图标都不画**
     * —— 那会让状态栏看着像「车机没网」。
     */
    private fun readMobile(): MobileRead {
        val tbox = tboxInstance()
        if (tbox != null) {
            val ss = runCatching {
                tbox.javaClass.getMethod("getSignalStrength").invoke(tbox)
            }.getOrNull()
            val level = if (ss != null) {
                runCatching { (ss as android.telephony.SignalStrength).level }
                    .getOrDefault(SystemStatusPolicy.LEVEL_UNKNOWN)
                    .let { if (it in 0..SystemStatusPolicy.LEVEL_MAX) it else SystemStatusPolicy.LEVEL_UNKNOWN }
            } else {
                SystemStatusPolicy.LEVEL_UNKNOWN
            }
            val label = runCatching {
                tbox.javaClass.getMethod("getNetworkType").invoke(tbox)?.toString().orEmpty()
            }.getOrDefault("")
            // 「移动数据开没开」车机侧没有直接开关 —— TBox 有信号就当作链路是通的。
            return MobileRead(
                known = true,
                enabled = level >= 0 || label.isNotEmpty(),
                level = level,
                label = label,
            )
        }
        // 回落：默认网络是不是蜂窝？
        val onCellular = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }.getOrDefault(false)
        if (!onCellular) {
            return MobileRead(
                known = false, enabled = false, level = SystemStatusPolicy.LEVEL_UNKNOWN, label = "",
            )
        }
        // 在蜂窝网络上，但强度读不到（TBox 没有 / 没 READ_PHONE_STATE）→ 弱色空图标。
        return MobileRead(
            known = true,
            enabled = true,
            level = SystemStatusPolicy.LEVEL_UNKNOWN,
            label = "",
        )
    }

    // ------------------------------------------------------------------ TBox

    /** TBox 实例（创建一次，缓存住 —— 每次反射创建太贵）。 */
    @Volatile
    private var tbox: Any? = null

    @Volatile
    private var tboxTried = false

    /**
     * 取车机 TBox 实例（`com.ecarx.xui.adaptapi.tbox.TBox.create(Context)`）。
     *
     * 拿不到就一直是 null（只试一次，别每轮都去 Class.forName）。
     */
    private fun tboxInstance(): Any? {
        tbox?.let { return it }
        if (tboxTried) return null
        tboxTried = true
        val inst = runCatching {
            val cls = Class.forName(CLS_TBOX)
            val create = cls.methods.firstOrNull { m ->
                m.name == "create" &&
                    m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0])
            } ?: return null
            create.invoke(null, context.applicationContext)
        }.getOrNull()
        tbox = inst
        if (inst == null) {
            Logx.d(LogTags.SYS, "车机 TBox 取不到，蜂窝信号图标不显示", "cls" to CLS_TBOX)
        }
        return inst
    }

    companion object {
        /** 采样间隔（毫秒）。与参考工程一致（桌面可见时 2 秒）。 */
        const val SAMPLE_INTERVAL_MS = 2000L

        /** 车机 TBox 类名。 */
        const val CLS_TBOX = "com.ecarx.xui.adaptapi.tbox.TBox"

        /** 同类告警的最小间隔（毫秒）—— 采样每 2 秒一轮，不限频就是刷屏。 */
        const val WARN_INTERVAL_MS = 60_000L

        /**
         * 「有没有连着设备」要查的 profile（BUG-20261203-01）。
         *
         * 除了音乐（A2DP）与通话（HEADSET），把 GATT / GATT_SERVER 也算上 ——
         * 车机上还有用 BLE 连手机钥匙、手环的场景，连上了也该算「已连接」。
         */
        val CONNECTED_PROFILES = intArrayOf(
            BluetoothProfile.A2DP,
            BluetoothProfile.HEADSET,
            BluetoothProfile.GATT,
            BluetoothProfile.GATT_SERVER,
        )
    }
}
