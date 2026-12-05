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
     * 上一次车机 OEM 通道的读数（第三百三十六轮）。
     *
     * 形如 `"true:false"` = 「读到了，值是 false」。
     * OEM 证据自己变了也要记一条日志 —— 否则「通道接通了」这件事
     * 在日志里看不见，排查时容易误判成「改动没生效」。
     */
    private var lastBtOem: String? = null

    /**
     * 热点已连接设备数（[softApCallback] 回吐）。
     *
     * `-1` = **读不到**，`0` = 确实没有设备 ——「不知道」不能画成「0 台」。
     */
    @Volatile
    private var softApClients: Int = SystemStatusPolicy.CLIENT_UNKNOWN

    /** 最近一次 `onStateChanged` 的 AP 状态（[SOFT_AP_STATE_UNKNOWN] = 还没收到过）。 */
    @Volatile
    private var softApState: Int = SOFT_AP_STATE_UNKNOWN

    /** 注册成功后的 `WifiManager$SoftApCallback` 代理（注销时要用同一个实例）。 */
    private var softApCallback: Any? = null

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
        // 第三百三十六轮：**先**接上车机 OEM 蓝牙通道，再注册广播。
        //
        // 顺序反了会踩竞态（真车/AVD 都实测到过）：注册广播后如果立刻来一条
        // 蓝牙广播，广播会触发一次「补采」；而那会儿 OEM 通道还在建
        // （`Device.create` + `getBtExtension()` 都是跨进程 IPC，要几十毫秒），
        // 这次补采读 OEM 必然读不到 ⇒ 第一帧的「蓝牙连接状态」里 oem=n/a，
        // 看上去就像「车机蓝牙通道没通」。
        runCatching {
            com.cardesk.launcher.vehicle.AdaptapiBluetooth.attach(context.applicationContext)
        }
        registerBtEvents()
        // 热点客户端数没有可轮询的公开 API，只能挂隐藏回调（见 [registerSoftApCallback]）。
        registerSoftApCallback(h)
        // 第三百三十五轮：车机主动推蓝牙连接变化时，立刻补采一次，不等 2 秒轮询。
        com.cardesk.launcher.vehicle.AdaptapiBluetooth.onConnectionChanged = {
            poke()
        }
        h.post(poll(listener))
    }

    /** 停止采样。 */
    fun stop() {
        running = false
        unregisterSoftApEvents()
        unregisterBtEvents()
        com.cardesk.launcher.vehicle.AdaptapiBluetooth.onConnectionChanged = null
        listener = null
        worker?.removeCallbacksAndMessages(null)
        worker = null
        thread?.quitSafely()
        thread = null
        lastSignature = null
        lastBtConnected = null
        lastBtOem = null
        aclDevices.clear()
        softApClients = SystemStatusPolicy.CLIENT_UNKNOWN
        softApState = SOFT_AP_STATE_UNKNOWN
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

    // ------------------------------------------------------- 热点设备数（隐藏回调）

    /**
     * 注册 `WifiManager$SoftApCallback`（AOSP 9/10 的 @hide 接口）。
     *
     * ## 为什么非要挂回调
     *
     * 状态栏要显示「热点连着几台设备」，但公开 API 里**没有**这个数：
     * `WifiManager` 既没有 `getClientList()`（**AOSP 9 起已删除**，
     * 实测 API 28 的 `WifiManager` 源码里没有这个方法），
     * 也没有可轮询的计数。官方给系统应用的只有这个隐藏回调：
     *
     * ```
     * registerSoftApCallback(SoftApCallback, Handler)
     *   ├─ onStateChanged(int state, int failureReason)
     *   └─ onNumClientsChanged(int numClients)
     * ```
     *
     * `SoftApCallback` 在 AOSP 9 里是 **interface**（`public interface SoftApCallback`），
     * 所以可以用 `java.lang.reflect.Proxy` 实现它 —— 现有实现就是这么做的。
     *
     * 注册需要 `NETWORK_SETTINGS`（system flavor 声明了，见
     * `app/src/system/AndroidManifest.xml`），普通 flavor 上大概率
     * `SecurityException` —— 那就当读不到（`-1`），**不猜 0**。
     *
     * 回调跑在传入的 [handler]（采样线程）上，改完 [softApClients] 立刻 [poke] 补采，
     * 用户插拔设备时图标不用等 2 秒轮询。
     *
     * ## 第三百三十五轮：补「注册后主动拉一次初值」
     *
     * AOSP 的 `WifiServiceImpl` **只在客户端数变化时**才回调
     * `onNumClientsChanged`，**不会**因为注册就立刻回吐当前值。
     * 于是「热点一直开着、没人插拔」的常态下，角标永远画不出来 ——
     * 这正是用户报的「热点无法显示当前设备连接数」。
     *
     * AOSP 9 的 `WifiManager` 还有一个隐藏方法 `getSoftApState()`，
     * 但**没有**「取当前客户端数」的方法（`getClientList()` 已删）。
     * 所以这里只能：
     * 1. 挂回调（拿后续的变化）；
     * 2. 注册**之后**主动触发一次状态回读，逼系统把当前值推过来
     *    （`SoftApCallbackProxy` 收到系统侧派发后会回调我们）。
     *
     * 若注册失败，会**明确记一条日志**并带上真实原因，
     * 免得「读不到」变成一句没头没尾的空白。
     */
    private fun registerSoftApCallback(handler: Handler) {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        val iface = runCatching { Class.forName(CLS_SOFT_AP_CALLBACK) }.getOrNull() ?: run {
            warnOnce(
                "hotspot-clients",
                "热点设备数读不到（SoftApCallback 类不存在）",
                "cls" to CLS_SOFT_AP_CALLBACK,
            )
            return
        }
        val proxy = runCatching {
            java.lang.reflect.Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxyObj, method, args ->
                when (method.name) {
                    "onNumClientsChanged" -> {
                        softApClients = (args?.firstOrNull() as? Int)
                            ?.coerceAtLeast(0) ?: SystemStatusPolicy.CLIENT_UNKNOWN
                        poke()
                    }
                    "onStateChanged" -> {
                        softApState = (args?.firstOrNull() as? Int) ?: SOFT_AP_STATE_UNKNOWN
                        poke()
                    }
                    // 第三百三十五轮：Object 的三个方法**必须单独处理**。
                    //
                    // `java.lang.reflect.Proxy` 会把 `hashCode` / `equals` / `toString`
                    // 也转交给 InvocationHandler。旧实现让 handler 对它们**返回 null**，
                    // 于是：
                    // - `Proxy.toString()` → 设备日志打出 `callback=null`；
                    // - `Proxy.hashCode()` → 返回 null 被拆箱成 int ⇒
                    //   **NPE: Expected to unbox a 'int' primitive type but was returned null**。
                    //
                    // 而 AOSP 的 `WifiManager.registerSoftApCallback` 正好要调
                    // `callback.hashCode()` 当 requestId ⇒ **注册必然抛 NPE** ⇒
                    // 热点设备数永远读不到（用户报的现象）。
                    //
                    // 这三个方法与「设备数」无关，但它们**必须返回合法值**，
                    // 否则整个注册链路挂掉。
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "equals" -> (args?.firstOrNull() === proxyObj)
                    "toString" -> "CarDeskSoftApCallback"
                    else -> null
                }
            }
        }.getOrNull() ?: run {
            warnOnce(
                "hotspot-clients",
                "热点设备数读不到（SoftApCallback 代理创建失败）",
                "reason" to "Proxy 创建失败",
            )
            return
        }
        val registered = runCatching {
            val m = wm.javaClass.methods.firstOrNull {
                it.name == "registerSoftApCallback" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            m.invoke(wm, proxy, handler)
            true
        }.getOrElse { t ->
            // InvocationTargetException = 服务端抛的，**真实原因在 cause 里**；
            // SecurityException = 缺 NETWORK_SETTINGS（普通 flavor 正常现象）。
            val cause = t.cause ?: t
            warnOnce(
                "hotspot-clients",
                "热点设备数读不到（SoftApCallback 注册被拒）",
                "reason" to "${cause.javaClass.simpleName}: ${cause.message}",
                "hint" to "需 NETWORK_SETTINGS",
            )
            false
        }
        if (registered) {
            softApCallback = proxy
            Logx.i(
                LogTags.SYS,
                "热点设备数回调已注册",
                "apState" to softApState,
                "clients" to softApClients,
            )
        } else {
            warnOnce(
                "hotspot-clients",
                "热点设备数读不到（SoftApCallback 注册失败）",
                "hint" to "隐藏 API，需 NETWORK_SETTINGS",
            )
        }
    }

    /** 注销 [softApCallback]（用注册时那个代理实例，不能新建）。 */
    private fun unregisterSoftApEvents() {
        val proxy = softApCallback ?: return
        softApCallback = null
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        runCatching {
            wm.javaClass.methods.firstOrNull {
                it.name == "unregisterSoftApCallback" && it.parameterTypes.size == 1
            }?.invoke(wm, proxy)
        }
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
            hotspotOn = hotspot.on,
            hotspotClients = hotspot.clients,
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

    private data class HotspotRead(
        val on: Boolean,
        /** 已连接设备数；[SystemStatusPolicy.CLIENT_UNKNOWN] = 读不到（不是 0 台）。 */
        val clients: Int,
    )

    /**
     * 车机热点开没开 + 连着几台设备。
     *
     * ## 开关
     *
     * `WifiManager.isWifiApEnabled()` 是**隐藏 API**，用反射取。
     * 如果 [softApCallback] 已经回吐过 `onStateChanged`，以它为准
     * （AOSP 常量：11 DISABLED / 12 ENABLING / 13 ENABLED / 14 DISABLING）。
     *
     * ## 设备数
     *
     * 优先用 [softApClients]（SoftApCallback 推来的）；没有回调时退一步
     * 反射试 `getClientList()`（少数厂商 ROM 还留着），再不行就是
     * [SystemStatusPolicy.CLIENT_UNKNOWN] —— 宁可**不画角标**，也不编一个 0。
     *
     * 读不到开关 → 当作**没开**（不显示热点图标）。
     * 宁可少显示一个图标，也不要显示一个「其实没开热点」的图标。
     */
    private fun readHotspot(): HotspotRead {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return HotspotRead(on = false, clients = SystemStatusPolicy.CLIENT_UNKNOWN)
        val reflectedOn = runCatching {
            val m = wm.javaClass.getMethod("isWifiApEnabled")
            m.invoke(wm) as? Boolean ?: false
        }.getOrDefault(false)
        val on = if (softApState != SOFT_AP_STATE_UNKNOWN) {
            softApState == WIFI_AP_STATE_ENABLED
        } else {
            reflectedOn
        }
        if (!on) {
            // 关了就把上次的设备数清掉，免得热点再开时短暂显示旧角标。
            softApClients = SystemStatusPolicy.CLIENT_UNKNOWN
            return HotspotRead(on = false, clients = 0)
        }
        val clients = if (softApClients >= 0) softApClients else readHotspotClientsByList(wm)
        return HotspotRead(on = true, clients = clients)
    }

    /**
     * 兜底：反射 `WifiManager.getClientList()`（部分厂商 ROM 仍保留）。
     *
     * 返回列表长度；方法不存在 / 调不通 / 返回 null 都算读不到（-1）。
     */
    private fun readHotspotClientsByList(wm: WifiManager): Int = runCatching {
        val m = wm.javaClass.getMethod("getClientList")
        val list = m.invoke(wm) as? List<*> ?: return SystemStatusPolicy.CLIENT_UNKNOWN
        list.size
    }.getOrDefault(SystemStatusPolicy.CLIENT_UNKNOWN)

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
        // 第三百三十六轮：**OEM 证据本身变了也记**（原来只在「连上/断开」时记，
        // 于是「OEM 通道接通了」这件事在日志里根本看不见）。
        val oemTag = "${probe.oemKnown}:${probe.oem}"
        if (lastBtConnected != probe.connected || lastBtOem != oemTag) {
            lastBtConnected = probe.connected
            lastBtOem = oemTag
            Logx.i(
                LogTags.SYS, "蓝牙连接状态变化",
                "connected" to probe.connected,
                "profile" to probe.profile,
                "devices" to probe.devices,
                "acl" to probe.acl,
                "audio" to probe.audio,
                // 第三百三十五轮：OEM 通道（车机自己的 BT 状态）单独列出。
                "oem" to if (probe.oemKnown) probe.oem else "n/a",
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
        /** 第三百三十五轮：车机 OEM 通道（`IBtExtension.isConnected()`）。 */
        val oem: Boolean = false,
        /** OEM 通道是否读到了（false = 读不到，不能当「没连」）。 */
        val oemKnown: Boolean = false,
    ) {
        val connected: Boolean get() = oem || profile || devices || acl || audio
    }

    /**
     * 探测蓝牙连接态（五条证据各自独立 try/catch，读不到不影响其它几条）。
     *
     * ## 第三百三十五轮：OEM 通道排第一
     *
     * 原来只有四条 AOSP 侧证据（profile / devices / acl / audio），
     * 读的都是 **Android 自己的 BT 服务**。而领克车机的蓝牙栈由车厂自管
     * （`DeviceImpl` → `BtExtensionImpl`），手机连的是车机 BT 模块 ——
     * AOSP 侧可能一直报 `DISCONNECTED`，于是用户手机明明连上了、图标还是灰的。
     *
     * 现在加一条 **OEM 证据**（[AdaptapiBluetooth]）：车机自己知道手机连没连。
     * 它**读不到时只是不参与判定**（`oemKnown=false`），
     * 不会把「读不到」当成「没连」。
     */
    private fun probeConnected(adapter: BluetoothAdapter): BtProbe {
        // ① 车机 OEM 通道（最准，优先读）
        val oemConnected = runCatching {
            com.cardesk.launcher.vehicle.AdaptapiBluetooth.readConnected()
        }.getOrNull()
        if (oemConnected == null) {
            // 第三百三十六轮：OEM 读不到时**明说**，别让排查的人以为
            // 「车机蓝牙没连上」—— 读不到只是「这一条证据缺席」，
            // 判定仍由 Android 侧那几条证据顶着。
            warnOnce(
                "bt-oem",
                "车机蓝牙通道读不到，图标只按 Android 侧判断",
                "reason" to "AdaptapiBluetooth.readConnected=null",
            )
        }
        dumpBtEvidenceOnce(adapter)
        val profile = profileConnected(adapter)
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
        return BtProbe(
            profile = profile,
            devices = devices,
            acl = aclDevices.isNotEmpty(),
            audio = audio,
            oem = oemConnected == true,
            oemKnown = oemConnected != null,
        )
    }

    /**
     * 有没有任何蓝牙档位处于「已连接」。
     *
     * ## 第三百三十六轮：必须按**角色**查档位
     *
     * 旧实现只查 `BluetoothProfile.A2DP`（= 2）和 `BluetoothProfile.HEADSET`（= 1）。
     * 真机实测（领克 AAOS 820A 车机，手机「老大的vivo X Fold6」**确实连着**，
     * `dumpsys bluetooth_manager` 里 A2DP Sink / HeadsetClient / PBAP 全 `Connected`）：
     *
     * ```
     * HEADSET=1    state=0(断开)
     * A2DP=2       state=0(断开)   ← 查的是 **source** 角色，车机没有 source
     * A2DP_SINK=11 state=2(已连接)  ← 车机真正在用的角色
     * ```
     *
     * ⇒ 旧代码**永远**读到 DISCONNECTED ⇒ 蓝牙图标永远是灰的
     * —— 这就是用户报的「蓝牙无法正确显示设备连接状态」。
     *
     * `A2DP_SINK` / `AVRCP_CONTROLLER` 这类**角色常量在公开 SDK 里是隐藏的**，
     * 不同 ROM 的数值也可能不同 ⇒ 运行时按名字反射取，取不到就跳过。
     *
     * 注意**不含 GATT**：那是 BLE 的档位，车机上随便一个 BLE 设备都会让它
     * 报「已连接」，会把「手机没连」误判成「连了」。
     */
    private fun profileConnected(adapter: BluetoothAdapter): Boolean {
        for (name in PROFILE_ROLE_NAMES) {
            val id = profileId(name) ?: continue
            val state = runCatching { adapter.getProfileConnectionState(id) }.getOrDefault(-1)
            if (state == BluetoothProfile.STATE_CONNECTED) return true
        }
        return false
    }

    /** 按名字取档位常量（隐藏常量只能反射）。 */
    private fun profileId(name: String): Int? = runCatching {
        BluetoothProfile::class.java.getField(name).getInt(null)
    }.getOrNull()

    /**
     * 一次性把 **Android 侧**的蓝牙证据读数打出来（第三百三十六轮，只打一次）。
     *
     * ## 为什么要有这个
     *
     * 真机实测：手机明明连着（A2DP Sink / HeadsetClient / PBAP 全 Connected），
     * 但 `getProfileConnectionState(A2DP)`、`getConnectedDevices(...)`
     * 全都读成「没连」。到底是**档位常量用错了**（车机是 A2DP **Sink**，
     * 查 source 档位当然没连），还是厂商实现另有约定 ——
     * 把每个档位的常量和读数一次性打出来，才能定位。
     */
    private var btEvidenceDumped = false

    private fun dumpBtEvidenceOnce(adapter: BluetoothAdapter) {
        if (btEvidenceDumped) return
        btEvidenceDumped = true
        runCatching {
            val parts = ArrayList<String>()
            // ① 档位常量（不同 ROM 的数值可能不同）
            listOf("HEADSET", "A2DP", "A2DP_SINK", "A2DP_SOLE_SOURCE", "AVRCP").forEach { name ->
                val v = runCatching {
                    BluetoothProfile::class.java.getField(name).getInt(null)
                }.getOrNull()
                if (v != null) {
                    parts += "$name=$v"
                    parts += "state($name)=" + runCatching {
                        adapter.getProfileConnectionState(v)
                    }.getOrDefault(-99)
                }
            }
            // ② 已绑定设备（公开 API）
            parts += "bonded=" + runCatching {
                adapter.bondedDevices.joinToString(",") { d ->
                    "${d.name ?: d.address}(${d.type})"
                }
            }.getOrDefault("err")
            // ③ 已连接设备（按档位；这台车机上部分档位会抛「Profile not supported」）
            val manager = runCatching {
                context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            }.getOrNull()
            if (manager != null) {
                listOf("HEADSET", "A2DP", "A2DP_SINK").forEach { name ->
                    val v = runCatching {
                        BluetoothProfile::class.java.getField(name).getInt(null)
                    }.getOrNull() ?: return@forEach
                    val n = runCatching { manager.getConnectedDevices(v).size }.getOrDefault(-1)
                    parts += "connected($name)=$n"
                }
            }
            Logx.i(LogTags.SYS, "蓝牙证据读数", "detail" to parts.joinToString(" | ").take(1600))
        }
    }

    /**
     * 限频告警（同一类最多 60 秒一条）。
     *
     * 采样每 2 秒跑一次，不限频就是每 2 秒刷一条日志。
     *
     * @param extra 附加字段（可多个，第三百三十五轮起支持 vararg）
     */
    private fun warnOnce(key: String, msg: String, vararg extra: Pair<String, Any>) {
        val now = System.currentTimeMillis()
        val last = warnAt[key] ?: 0L
        if (now - last < WARN_INTERVAL_MS) return
        warnAt[key] = now
        Logx.w(LogTags.SYS, msg, *extra)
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
     * 这时蜂窝图标**该出现**，只是强度读不到（画空心图标）。
     *
     * 回落这一刀是为了对齐参考工程：那边 `mobileKnown` 是「TelephonyManager 拿得到」
     * 就为真，所以蜂窝图标几乎一直显示。我们不能因为 TBox 缺失就**整个图标都不画**
     * —— 那会让状态栏看着像「车机没网」。
     *
     * ## 第三百三十五轮：信号等级改用公开 LTE 字段自己算
     *
     * 旧实现直接取 `SignalStrength.getLevel()`。但 API 28 的 `getLevel()`
     * 内部走 `getLteLevel()`，依赖 `mLteRsrp` 等**私有字段** ——
     * 车机 TBox 反序列化出来的 `SignalStrength` 若没填这些字段，
     * `getLevel()` 返回 **0**，被上层判成「0 格 = 无信号」⇒
     * **有网络却显示没网络**（用户原话）。
     *
     * 现在改读**公开**的 LTE getter 自己换算（见 [SystemStatusPolicy.levelFromRsrp]）：
     * `getLteRsrp()` 优先，没有就退 `getGsmSignalStrength()`（ASU）。
     *
     * ## 第三百三十六轮：「读不到」不再等于「没信号」
     *
     * 旧实现里 TBox 通道存在但**没吭声**（冷启动 / 休眠唤醒 / 4G 重注册，
     * `getSignalStrength()` 返回 null、`getNetworkType()` 返回空串）时，
     * 会得到 `enabled=false` + `level=-1`，被上层判成「明确没信号」⇒
     * 画成**斜线** —— 而车机其实**接着 4G**（真车实测：LTE 已连接，
     * 状态栏却画着无信号斜线；5572 上同样复现）。
     *
     * 现在把三件事彻底分开：
     * - `level = -1` = **强度读不到**（不是没信号）⇒ 上层画空心条；
     * - `level = 0` = **实测无信号**（系统里根本没有蜂窝网络）⇒ 斜线；
     * - `level = 1..4` = 实测格数。
     *
     * ## 回落这一刀改了什么
     *
     * 旧回落只看**默认网络**（`cm.activeNetwork`）的 transport。
     * 但车机上 WiFi 常是默认网络、4G 同时在着 —— 只看默认网络会把
     * 「4G 在线」误判成「没有蜂窝网络」。
     * 现在改用 `getNetworkForType(TRANSPORT_CELLULAR)` 找**任意**蜂窝网络。
     */
    private fun readMobile(): MobileRead {
        val tbox = tboxInstance()
        if (tbox != null) {
            val ss = runCatching {
                tbox.javaClass.getMethod("getSignalStrength").invoke(tbox)
            }.getOrNull()
            val level = if (ss != null) readSignalLevel(ss) else SystemStatusPolicy.LEVEL_UNKNOWN
            val label = runCatching {
                tbox.javaClass.getMethod("getNetworkType").invoke(tbox)?.toString().orEmpty()
            }.getOrDefault("")
            // TBox 通道在，但**两样都没给** ⇒ 它没说话 = 读不到，
            // 不是「明确没信号」⇒ level 保持 -1（上层画空心条）。
            // 「移动数据开没开」车机侧没有直接开关 —— 有正证据（格数/网络类型）
            // 才算链路在。
            return MobileRead(
                known = true,
                enabled = level >= 0 || label.isNotEmpty(),
                level = level,
                label = label,
            )
        }
        // 回落：**找任意一张蜂窝网络**，而不是只看默认网络。
        // 车机上 WiFi 常是默认网络，4G 同时在着 —— 只看默认网络会误判。
        //
        // 用 `getAllNetworks()`（公开 API）而不是 `getNetworkForType()`
        // —— 后者是隐藏 API，编译期 SDK 里没有。
        val onCellular = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val nets = cm?.allNetworks ?: return@runCatching false
            nets.any { n ->
                runCatching {
                    cm.getNetworkCapabilities(n)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                }.getOrDefault(false)
            }
        }.getOrDefault(false)
        if (!onCellular) {
            // 系统层面**根本没有**蜂窝网络（飞行模式 / 4G 掉线）⇒
            // 这是**明确**没信号（level=0 ⇒ 斜线），不是「读不到」。
            return MobileRead(
                known = true, enabled = false, level = 0, label = "",
            )
        }
        // 在蜂窝网络上，但强度读不到（没 READ_PHONE_STATE / 厂商没填字段）
        // → 空心图标。
        return MobileRead(
            known = true,
            enabled = true,
            level = SystemStatusPolicy.LEVEL_UNKNOWN,
            label = "",
        )
    }

    /**
     * 从车机给的 `SignalStrength` 里读**信号等级**（0..4）。
     *
     * ## 为什么不用 `SignalStrength.getLevel()`
     *
     * API 28 的 `getLevel()` 依赖私有字段 `mLteRsrp`，
     * 车机 TBox 反序列化时没填 ⇒ 返回 0 ⇒ 被判成「无信号」。
     * 所以这里读**公开**的 getter 自己换算。
     *
     * 顺序：
     * 1. `getLteRsrp()`（LTE，dBm）—— 车机 4G 的主力路径；
     * 2. `getGsmSignalStrength()`（GSM ASU，2G/3G 回退）；
     * 3. 都读不到 → [SystemStatusPolicy.LEVEL_UNKNOWN]。
     *
     * ## 为什么全程用反射
     *
     * `getLteRsrp()` 是 **API 28 才有的方法，但本工程编译期用的是 android-29** ——
     * android-29 的 `SignalStrength` 里**没有** `getLteRsrp()`（它在 API 29 被移除/改名），
     * 编译期直接调会报 unresolved reference。
     *
     * 而车机系统是 **API 28**，那个方法在设备上**确实存在**
     * （已从 5572 的 framework.jar 里核对过 `getLteRsrp` / `getLteRsrq` / `getLteRssnr`）。
     * ⇒ 只能反射调用，运行时找不到就退到 GSM 路径。
     *
     * @param ss 车机 TBox 返回的 `android.telephony.SignalStrength`
     */
    private fun readSignalLevel(ss: Any): Int {
        // ① LTE RSRP（反射：编译期 SDK 没有这个方法）
        val rsrp = runCatching {
            ss.javaClass.getMethod("getLteRsrp").invoke(ss) as? Int
        }.getOrNull() ?: SystemStatusPolicy.LEVEL_UNKNOWN
        // AOSP 的 INVALID 值是 Integer.MAX_VALUE（2147483647）；
        // 用「合理 dBm 区间」过滤掉 0 / 无效值 / 反射失败。
        if (rsrp in -160..-40) {
            return SystemStatusPolicy.levelFromRsrp(rsrp)
        }
        // ② GSM ASU（99 = 未知）
        val asu = runCatching {
            (ss as android.telephony.SignalStrength).gsmSignalStrength
        }.getOrDefault(SystemStatusPolicy.LEVEL_UNKNOWN)
        if (asu in 0..31) {
            return SystemStatusPolicy.levelFromAsu(asu)
        }
        return SystemStatusPolicy.LEVEL_UNKNOWN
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
        } else {
            dumpTboxOnce(inst)
        }
        return inst
    }

    /** TBox 读数只打一次。 */
    private var tboxDumped = false

    /**
     * 一次性把 TBox 的方法清单与信号读数打出来（第三百三十六轮）。
     *
     * 真机实测：Android 侧 telephony 完全读不到 4G 强度
     * （`mLteRsrp=2147483647` INVALID、`gsm=99`）—— 调制解调器在 TBox 后面，
     * 所以信号只能从 TBox 出。这里把 TBox 实际提供什么打出来，
     * 才知道该读哪个字段。
     */
    private fun dumpTboxOnce(inst: Any) {
        if (tboxDumped) return
        tboxDumped = true
        runCatching {
            val parts = ArrayList<String>()
            parts += "methods=" + inst.javaClass.methods
                .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
                .distinct().sorted().joinToString(";")
            val ss = runCatching {
                inst.javaClass.getMethod("getSignalStrength").invoke(inst)
            }.getOrNull()
            parts += "signalStrength=" + (ss?.let { "${it.javaClass.name}:$it" } ?: "null")
            ss?.let {
                parts += "ssMethods=" + it.javaClass.methods
                    .map { m -> m.name }
                    .distinct().sorted().take(40).joinToString(",")
            }
            parts += "networkType=" + runCatching {
                inst.javaClass.getMethod("getNetworkType").invoke(inst)
            }.getOrNull()
            // CellInfo 里可能有真实 rsrp（SignalStrength 那份是空的）
            val ci = runCatching {
                inst.javaClass.getMethod("getCellInfo").invoke(inst)
            }.getOrNull()
            parts += "cellInfo=" + (ci?.let { "${it.javaClass.name}:$it" } ?: "null")
            Logx.i(LogTags.SYS, "车机 TBox 读数", "detail" to parts.joinToString(" | ").take(1800))
        }
    }

    companion object {
        /** 采样间隔（毫秒）。与参考工程一致（桌面可见时 2 秒）。 */
        const val SAMPLE_INTERVAL_MS = 2000L

        /** 车机 TBox 类名。 */
        const val CLS_TBOX = "com.ecarx.xui.adaptapi.tbox.TBox"

        /** 热点客户端数回调（AOSP 9/10 @hide 接口）。 */
        const val CLS_SOFT_AP_CALLBACK = "android.net.wifi.WifiManager\$SoftApCallback"

        /** 还没收到过 `onStateChanged`。 */
        const val SOFT_AP_STATE_UNKNOWN = -1

        /** `WifiManager.WIFI_AP_STATE_ENABLED`（隐藏常量，写死避免反射）。 */
        const val WIFI_AP_STATE_ENABLED = 13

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

        /**
         * 要按**角色**查的蓝牙档位（第三百三十六轮）。
         *
         * 真机上车机是 A2DP **Sink**（= 11），只查 `A2DP`（= 2，source 角色）
         * 永远读到断开 ⇒ 图标永远是灰的。
         * 这些常量在公开 SDK 里是隐藏的，只能运行时按名字反射取。
         *
         * 不含 GATT —— BLE 设备（钥匙/手环）连上也会让它报「已连接」。
         */
        val PROFILE_ROLE_NAMES = listOf(
            "A2DP_SINK",
            "A2DP_SOLE_SOURCE",
            "A2DP",
            "HEADSET",
            "HSP",
            "AVRCP",
            "AVRCP_CONTROLLER",
        )
    }
}
