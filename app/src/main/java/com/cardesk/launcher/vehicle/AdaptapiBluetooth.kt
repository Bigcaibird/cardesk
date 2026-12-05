package com.cardesk.launcher.vehicle

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 车机蓝牙连接态的 **OEM 通道**（`com.ecarx.xui.adaptapi.device.Device` → `getBtExtension()`）。
 *
 * ## 为什么需要这条通道
 *
 * 状态栏原来只读 Android 自带的 `BluetoothAdapter` / `BluetoothManager`，
 * 在领克车机上**读不准**，用户报的「蓝牙无法正确显示设备连接状态」就是这么来的：
 *
 * 1. 车机的蓝牙栈由车厂自管（`BtExtensionImpl` 挂在 `DeviceImpl` 上），
 *    Android 侧的 `getProfileConnectionState()` / `getConnectedDevices()`
 *    读的是 AOSP 的 BT 服务，**与车机自己的 BT 模块不是同一套状态**；
 * 2. 手机连的是车机 BT 模块（PBAP / A2DP 都走厂商栈），
 *    AOSP 侧可能一直报 `DISCONNECTED` —— 用户手机明明连上了，图标还是灰的。
 *
 * ## 厂商侧有什么（从领克真机 framework 的 `ecarx.adapterapi.jar` 反查得到）
 *
 * ```
 * com.ecarx.xui.adaptapi.device.Device
 *   └─ getBtExtension() : IBtExtension
 *        ├─ isConnected()            : boolean      ← 手机是否连上
 *        ├─ getConnectionState()      : int         ← 连接态枚举
 *        ├─ getConnectedDevices()     : List<?>     ← 已连设备
 *        └─ registerConnectWatcher()  : void        ← 连接变化回调
 * ```
 *
 * ## 实现方式
 *
 * 与 [AdaptapiDayNight] 同一套路（全反射 + 动态代理）：
 * - `Device.create(context)` → `getBtExtension()`；
 * - `IBtExtension` 上的方法按名字探测（不同固件方法名/参数可能不同，逐个试）。
 *
 * **缺任何一环都只意味着「读不到」**（返回 null），调用方回落到 Android 侧那几条证据，
 * 不会让桌面崩溃 —— 这与 [AdaptapiDayNight] 的降级策略一致。
 *
 * ## 为什么不用 `Device.create` 之外的路子
 *
 * `DeviceImpl` 与车控通道（`Car.create`）共用单例 `VehicleSignalManager`，
 * 桌面本来就会建 `Device`（昼夜通道），所以这里**复用同一个 Device 句柄**，
 * 不新建实例 —— 新建会在共享信号管理器上重复注册回调。
 */
object AdaptapiBluetooth {

    private const val CLS_DEVICE = "com.ecarx.xui.adaptapi.device.Device"

    /**
     * 车机蓝牙扩展（`Device.getBtExtension()` 的返回类型）。
     *
     * ⚠️ 实测（5572 上打方法清单得到）：**`BtExtensionImpl` 本体上只有**
     * `getConnectedPhoneNumber()` / `getPbapExtension()` 等，
     * **没有** `isConnected()` —— 真正的「手机连没连」在
     * **PBAP 扩展**（`IPbapExtension`）上。
     */
    private const val CLS_BT_EXTENSION = "com.ecarx.xui.adaptapi.device.ext.IBtExtension"

    /** PBAP 扩展（`BtExtension.getPbapExtension()`）—— 真正的连接态在这里。 */
    private const val CLS_PBAP_EXTENSION = "com.ecarx.xui.adaptapi.device.ext.IPbapExtension"

    /** 连接变化回调接口（不同固件可能叫别的名字，按候选名单逐个试）。 */
    private val CLS_WATCHERS = listOf(
        "com.ecarx.xui.adaptapi.device.ext.IPbapExtension\$IConnectWatcher",
        "com.ecarx.xui.adaptapi.device.ext.IPbapExtension\$IPbapConnectWatcher",
        "com.ecarx.xui.adaptapi.device.ext.IBtExtension\$IConnectWatcher",
        "com.ecarx.xui.adaptapi.device.ext.IBtExtension\$IBtConnectWatcher",
        "com.ecarx.xui.adaptapi.device.ext.IBtExtension\$ConnectWatcher",
    )

    /** 挂载失败后的重试间隔（毫秒）。 */
    private const val RETRY_INTERVAL_MS = 5_000L

    /** 重试间隔上限（毫秒）。 */
    private const val MAX_RETRY_INTERVAL_MS = 30_000L

    /** 连续失败多少次记一条日志（第一次必记）。 */
    private const val FAIL_LOG_EVERY = 10

    private val main = Handler(Looper.getMainLooper())

    /** `Device` 句柄（与昼夜通道共用同一实例）。 */
    @Volatile
    private var device: Any? = null

    /** `IBtExtension` 句柄。 */
    @Volatile
    private var extension: Any? = null

    /** `IPbapExtension` 句柄（真正的连接态在这里）。 */
    @Volatile
    private var pbap: Any? = null

    /** 已注册的连接态回调。 */
    @Volatile
    private var registered = false

    private var lastAttemptAt = 0L

    /** 挂载用的 application context。 */
    @Volatile
    private var appContext: Context? = null

    private var failCount = 0

    @Volatile
    private var retryIntervalMs = RETRY_INTERVAL_MS

    /**
     * 最近一次读到的**连接态**快照。
     *
     * - `true` = 手机已连上；
     * - `false` = 明确没连；
     * - `null` = 读不到（调用方回落到 Android 侧证据）。
     */
    @Volatile
    private var cachedConnected: Boolean? = null

    /** 回调推送来的连接态（主线程写入，采样线程只读）。 */
    @Volatile
    private var callbackConnected: Boolean? = null

    /** 变化回调（主线程触发）：`true` = 已连接，`false` = 已断开。 */
    @Volatile
    var onConnectionChanged: ((Boolean) -> Unit)? = null

    /**
     * 幂等挂载车机蓝牙通道。
     *
     * @return true = 通道可用（能读到连接态）
     */
    fun attach(context: Context, force: Boolean = false): Boolean {
        if (registered) return true
        appContext = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastAttemptAt < currentRetryIntervalMs()) return false
        lastAttemptAt = now

        // ① Device 句柄：优先复用昼夜通道已经建好的那个（避免重复注册信号回调）。
        if (device == null && !createDevice(context)) {
            onAttachFailed()
            return false
        }
        // ② 蓝牙扩展
        if (extension == null && !createExtension()) {
            onAttachFailed()
            return false
        }
        // ③ PBAP 扩展（连接态在这里；拿不到不算失败 —— 下面的轮询读会退到 BtExtension 层）
        pbapExtension()
        // ④ 连接变化回调
        registerWatcher()

        registered = true
        failCount = 0
        retryIntervalMs = RETRY_INTERVAL_MS
        Logx.i(
            LogTags.SYS,
            "接上车机蓝牙通道",
            "extension" to extension?.javaClass?.name,
            "pbap" to pbap?.javaClass?.name,
            "connected" to cachedConnected,
        )
        return true
    }

    private fun onAttachFailed() {
        failCount++
        retryIntervalMs = (retryIntervalMs * 2).coerceAtMost(MAX_RETRY_INTERVAL_MS)
        if (failCount % FAIL_LOG_EVERY != 1) return
        Logx.w(
            LogTags.SYS,
            "接车机蓝牙通道仍不可用（已退避重试）",
            "连续失败次数" to failCount,
            "下次重试间隔ms" to retryIntervalMs,
        )
    }

    private fun currentRetryIntervalMs(): Long = retryIntervalMs

    /** 建 Device 实例（复用 [AdaptapiDayNight] 的句柄，避免重复建）。 */
    private fun createDevice(context: Context): Boolean = runCatching {
        val existing = AdaptapiDayNight.deviceForReuse()
        if (existing != null) {
            device = existing
            return@runCatching true
        }
        val app = context.applicationContext
        val deviceCls = Class.forName(CLS_DEVICE)
        device = deviceCls.getMethod("create", Context::class.java).invoke(null, app)
        device != null
    }.getOrElse { t ->
        device = null
        Logx.d(
            LogTags.SYS,
            "建设备失败（蓝牙通道）",
            "reason" to "${t.javaClass.simpleName}: ${t.message}",
        )
        false
    }

    /** 取蓝牙扩展（`Device.getBtExtension()`）。 */
    private fun createExtension(): Boolean = runCatching {
        val dev = device ?: return@runCatching false
        val ext = dev.javaClass.methods
            .firstOrNull { it.name == "getBtExtension" && it.parameterTypes.isEmpty() }
            ?.invoke(dev)
            ?: return@runCatching false
        extension = ext
        true
    }.getOrElse { t ->
        extension = null
        Logx.d(
            LogTags.SYS,
            "取蓝牙扩展失败",
            "reason" to "${t.javaClass.simpleName}: ${t.message}",
        )
        false
    }

    /**
     * 读当前连接态（**同步跨进程读取**，只放采样线程用）。
     *
     * ## 读取路径（第三百三十五轮实测修正）
     *
     * 实测在 5572 上打出 `BtExtensionImpl` 的方法清单，只有：
     * `getConnectedPhoneNumber()` / `getPbapExtension()` —— **没有** `isConnected()`。
     * 真正的连接态在 **PBAP 扩展**上：
     *
     * ```
     * Device.getBtExtension()            → IBtExtension
     *   └─ getPbapExtension()            → IPbapExtension
     *        ├─ isConnected()             : boolean   ← 手机是否连上
     *        ├─ getConnectedDevices()     : List<?>   ← 已连设备
     *        └─ getConnectionState()      : int
     * ```
     *
     * 顺序：
     * 1. 回调推来的值优先（车机主动推的更准）；
     * 2. PBAP 的 `isConnected()`；
     * 3. PBAP 的 `getConnectionState()`（0 = 已连接）。
     *
     * @return true=已连接 / false=明确没连 / null=读不到
     */
    fun readConnected(): Boolean? {
        if (!registered) appContext?.let { attach(it) }
        callbackConnected?.let { return it }

        // ① PBAP 扩展（不同固件可能把「手机连没连」放在这层）。
        val pbapObj = pbapExtension()
        // 第三百三十六轮：第一次读时把各候选方法的真实读数打出来（只打一次）。
        dumpEvidenceOnce(pbapObj, extension)
        pbapObj?.let { pbap ->
            callBoolean(pbap, "isConnected")?.let {
                cachedConnected = it
                return it
            }
            callListSize(pbap, "getConnectedDevices")?.let {
                val connected = it > 0
                cachedConnected = connected
                return connected
            }
            // ⚠️ `getSyncPhonebookStatus()` **不是**连接态！
            // 真机（领克 AAOS 820A）实测：它返回的是**电话簿同步状态**
            // （`IPbapExtension` 里是 `STATUS_START` / `STATUS_COMPLETED` /
            // `STATUS_IN_SYNC` / `STATUS_FAILED` / `STATUS_UNKNOWN`），
            // 手机连着时它照样返回 **0**（= 未开始同步）。
            // 把它当连接态 ⇒ **连着的手机被误判成「没连」**（本轮真机实测到的）。
            // 所以这里**不再**用它做判定，只留作诊断读数。
        }

        // ② 退到蓝牙扩展本体（不同固件把 `isConnected` 放在这层）。
        extension?.let { ext ->
            callBoolean(ext, "isConnected")?.let {
                cachedConnected = it
                return it
            }
            // ③ 当前连接的手机号：非空 ⇒ 确实有手机连着。
            //    空串**不能**判成「没连」—— 「没连」与「连了但车机没拿到号码」
            //    在这个 API 上都是空串 ⇒ 只能算「读不到」。
            val number = callString(ext, "getConnectedPhoneNumber")
            if (!number.isNullOrBlank()) {
                cachedConnected = true
                return true
            }
        }

        // 第三百三十五轮：两条都不通时，把 PBAP / BT 扩展上**实际有哪些方法**打出来 ——
        // 厂商各固件的方法名/参数都可能不同，盲试容易全军覆没。
        dumpMethods(pbapObj ?: extension ?: return null, "pbap")
        return null
    }

    /**
     * 取 PBAP 扩展（`BtExtension.getPbapExtension()`）。
     *
     * 缓存住 —— 它是跨进程调用，每 2 秒取一次太浪费。
     */
    private fun pbapExtension(): Any? {
        pbap?.let { return it }
        val ext = extension ?: return null
        val p = runCatching {
            ext.javaClass.methods
                .firstOrNull { it.name == "getPbapExtension" && it.parameterTypes.isEmpty() }
                ?.invoke(ext)
        }.getOrNull()
        pbap = p
        return p
    }

    /** 最近一次已知连接态（零 IPC，采样线程可安全读）。 */
    fun cachedConnected(): Boolean? = callbackConnected ?: cachedConnected

    /**
     * 注册连接变化回调（车机主动推 ⇒ 用户连上手机时图标立刻变）。
     *
     * 不同固件的回调接口名/方法名都可能不同，逐个候选试；
     * 一个都注册不上也不影响 [readConnected] 的轮询读取。
     */
    private fun registerWatcher() {
        // 回调挂在 **PBAP 扩展**上（连接态在那儿）。
        val target = pbapExtension() ?: extension ?: return
        val method = runCatching {
            target.javaClass.methods.firstOrNull { m ->
                m.name == "registerConnectWatcher" && m.parameterTypes.size == 1
            }
        }.getOrNull() ?: return
        val watcherCls = CLS_WATCHERS.firstNotNullOfOrNull { name ->
            runCatching { Class.forName(name) }.getOrNull()
        } ?: return
        val handler = InvocationHandler { proxyObj, m, args ->
            when (m.name) {
                "onConnected", "onConnectChanged", "onConnectionChanged", "onStateChanged" -> {
                    // 回调参数形态各固件不一：可能是 Boolean、可能是状态枚举。
                    val connected = interpretConnectionArg(args?.firstOrNull())
                    if (connected != null) {
                        callbackConnected = connected
                        main.post { onConnectionChanged?.invoke(connected) }
                    }
                }
                // `java.lang.reflect.Proxy` 会把 Object 的三个方法也转交给 handler。
                // 厂商 SDK 很可能拿回调对象当 key 用（`hashCode()`），
                // 返回 null 会被拆箱成 int ⇒ NPE，注册链路直接挂掉。
                // 与 `SystemStatusSampler` 里热点回调踩的是同一个坑。
                "hashCode" -> System.identityHashCode(proxyObj)
                "equals" -> (args?.firstOrNull() === proxyObj)
                "toString" -> "CarDeskBtWatcher"
            }
            null
        }
        val proxy = runCatching {
            Proxy.newProxyInstance(watcherCls.classLoader, arrayOf(watcherCls), handler)
        }.getOrNull() ?: return
        runCatching { method.invoke(target, proxy) }
            .onFailure {
                Logx.d(LogTags.SYS, "注册车机蓝牙连接回调失败", "reason" to it.javaClass.simpleName)
            }
    }

    /** 把回调参数解释成连接态（Boolean / 枚举 / 整数）。 */
    private fun interpretConnectionArg(arg: Any?): Boolean? = when (arg) {
        null -> null
        is Boolean -> arg
        is Int -> arg == 0
        is Number -> arg.toInt() == 0
        else -> {
            // 枚举：名字里带 CONNECTED / CONNECT 视为已连。
            val name = arg.javaClass.name.uppercase()
            when {
                name.contains("CONNECTED") && !name.contains("DISCONNECTED") -> true
                name.contains("DISCONNECTED") -> false
                else -> null
            }
        }
    }

    /** 反射调一个返回 boolean 的方法。 */
    private fun callBoolean(target: Any, name: String): Boolean? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return@runCatching null
        m.invoke(target) as? Boolean
    }.getOrNull()

    /** 反射调一个返回 int 的方法。 */
    private fun callInt(target: Any, name: String): Int? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return@runCatching null
        (m.invoke(target) as? Number)?.toInt()
    }.getOrNull()

    /** 反射调一个返回 List 的方法，取其长度（null = 读不到）。 */
    private fun callListSize(target: Any, name: String): Int? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return@runCatching null
        (m.invoke(target) as? List<*>)?.size
    }.getOrNull()

    /** 反射调一个返回 String 的方法。 */
    private fun callString(target: Any, name: String): String? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return@runCatching null
        m.invoke(target) as? String
    }.getOrNull()

    /** 反射调任意无参方法，把原始返回值原样带出来（诊断用）。 */
    private fun callRaw(target: Any, name: String): String? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            ?: return@runCatching null
        val v = m.invoke(target) ?: return@runCatching "null"
        "${v.javaClass.simpleName}:$v"
    }.getOrNull()

    /** 证据读数只打一次（避免 2 秒一条刷屏）。 */
    private var evidenceDumped = false

    /**
     * 把各候选方法的**真实读数**一次性打出来（第三百三十六轮）。
     *
     * ## 为什么要有这个
     *
     * 厂商各固件的方法名/返回值约定都可能不同，光看方法清单不够 ——
     * 真机实测：手机明明连着（A2DP/HFP/PBAP 全 Connected），
     * OEM 通道却读出「没连」，说明**读到的那个方法的语义和假设相反**。
     * 把每个候选方法的原始返回值一次性打出来，才能定位到底是哪个方法、
     * 它的值代表什么。
     */
    private fun dumpEvidenceOnce(pbap: Any?, ext: Any?) {
        if (evidenceDumped) return
        evidenceDumped = true
        runCatching {
            val parts = ArrayList<String>()
            pbap?.let { p ->
                parts += "pbap.methods=" + methodNames(p)
                parts += "pbap.isConnected=" + callBoolean(p, "isConnected")
                parts += "pbap.getConnectionState=" + callInt(p, "getConnectionState")
                parts += "pbap.getConnectedDevices=" + callListSize(p, "getConnectedDevices")
                parts += "pbap.getSyncPhonebookStatus=" + callRaw(p, "getSyncPhonebookStatus")
                parts += "pbap.getPhoneBookContactsCount=" + callInt(p, "getPhoneBookContactsCount")
            }
            ext?.let { e ->
                parts += "ext.methods=" + methodNames(e)
                parts += "ext.isConnected=" + callBoolean(e, "isConnected")
                parts += "ext.getConnectionState=" + callInt(e, "getConnectionState")
                parts += "ext.getConnectedPhoneNumber=" + callRaw(e, "getConnectedPhoneNumber")
            }
            Logx.i(LogTags.SYS, "车机蓝牙证据读数", "detail" to parts.joinToString(" | ").take(1600))
        }
    }

    /** 列出对象上全部方法名（诊断用）。 */
    private fun methodNames(target: Any): String = target.javaClass.methods
        .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
        .distinct()
        .sorted()
        .joinToString(";")

    /**
     * 列出目标对象上**全部**方法的签名（诊断用）。
     *
     * 厂商各固件的方法名/参数都可能不同，盲试容易全军覆没；
     * 一次性把真实签名打出来，比猜快得多。
     */
    private fun dumpMethods(target: Any, tag: String) {
        runCatching {
            val text = target.javaClass.methods
                .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
                .distinct()
                .sorted()
                .joinToString(";")
            Logx.d(LogTags.SYS, "车机蓝牙扩展方法清单", tag to text.take(1200))
        }
    }


    /** 断开监听（视图销毁时调用）。 */
    fun detach() {
        onConnectionChanged = null
    }

    /** 清空通道状态（**仅供单测**）。 */
    fun resetForTest() {
        detach()
        device = null
        extension = null
        pbap = null
        registered = false
        lastAttemptAt = 0L
        appContext = null
        cachedConnected = null
        callbackConnected = null
        failCount = 0
        retryIntervalMs = RETRY_INTERVAL_MS
    }
}
