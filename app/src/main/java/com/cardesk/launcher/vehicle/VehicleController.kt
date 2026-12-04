package com.cardesk.launcher.vehicle

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 车控单例：负责选通道、装监听、把 UI 动作转给 [HvacLogic]。
 *
 * 通道选择：设置里「自动」= 先探测 AdaptAPI，探不到就用模拟车；
 * 也可以强制「模拟」或「真车」。连接期间不阻塞 UI，全部异步回到主线程。
 *
 * ## 为什么要暴露写入失败
 *
 * 车控写入失败时，最早的版本会**静默**回退到模拟车辆：UI 照常乐观更新，
 * 看起来「点得动」，但车机一点反应也没有——这就是「实际车控功能无效」的观感来源。
 * 现在这条链路上每一次失败都会留痕，并且通过 Toast + 设置页暴露给用户：
 *  - [lastWriteOk] / [lastWriteError]：最近一次写入的结果与原因；
 *  - [sourceLabel]：当前实际生效的通道（模拟车会明确标出）。
 */
object VehicleController {

    /** 启动期等待车控服务就绪的写入窗口（毫秒）。 */
    private const val STARTUP_WRITE_WINDOW_MS = 15_000L

    /** 启动期排队补发的轮询间隔（毫秒）。 */
    private const val STARTUP_GATE_POLL_MS = 250L

    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<(HvacState) -> Unit>()

    lateinit var gateway: VehicleGateway
        private set

    lateinit var logic: HvacLogic
        private set

    var sourceLabel: String = "未初始化"
        private set

    var initialized = false
        private set

    val state: HvacState
        get() = logic.state

    /** 360 状态（真车 PAC 回调或模拟开关） */
    var on360State: ((Boolean) -> Unit)? = null

    /**
     * **当前 360 是否开着**（第218轮：按键增强要「切换」360，得知道当前值）。
     *
     * 两条来源：
     * - 车端 PAC 回调（[on360State] 收到 true/false）；
     * - 本进程自己写出去的 [set360] 结果。
     */
    @Volatile
    var is360On: Boolean = false
        private set

    /**
     * 车身状态（车门 / 引擎盖 / 后备箱）变化的回调。
     *
     * 是**事件驱动**的：BCM_DOOR_POS 的函数值一变
     * （`onFunctionValueChanged`）就立刻
     * `car_signal` 的信号回调同理。
     *
     * 我们桌面是每秒轮询一次，所以车门开了最多要等 1 秒才显示 ——
     * 这里把车端的变化回调接出来，桌面**立刻**刷新车况卡。
     */
    var onBodyStateChanged: (() -> Unit)? = null

    /** 还没执行的下一次 360 视角请求（单飞）。 */
    private var pending360View: Runnable? = null

    /** 当前平台画像（屏幕密度/长边/签名/uid/通知权），设置页与兼容逻辑共用。 */
    var platformProfile: com.cardesk.launcher.core.PlatformProfile? = null
        private set

    /** 最近一次车控写入是否成功。 */
    var lastWriteOk: Boolean = true
        private set

    /** 最近一次写入失败的原因（成功时为 null）。 */
    var lastWriteError: String? = null
        private set

    /** 最近一次写入的时间戳（毫秒，SystemClock）。 */
    var lastWriteAt: Long = 0L
        private set

    /** 是否已经回退到模拟车辆（= 车控不会作用于实车）。 */
    var isMockFallback: Boolean = false
        private set

    /** 上一次通知出去的空调状态快照（用于只记录「变化」）。 */
    private var lastNotifiedState: HvacState? = null

    /** 是否有一笔「写入失败后的回读回滚」在等结果（用来把回滚结果也记下来）。 */
    private var rollbackPending = false

    /**
     * 启动期写入排队：车控服务未就绪时先攒着，就绪后补发。
     *
     * 冷启动时自动任务/进桌面任务会在服务回调之前集中写车，
     * 不排队就会逐条失败并各弹一次 toast。
     */
    private val startupGate = StartupWriteGate(STARTUP_WRITE_WINDOW_MS)

    /** automation 线程也会触发排期，volatile 保证补发轮询不会因可见性丢掉。 */
    @Volatile
    private var startupGatePumpScheduled = false

    /**
     * 正在执行补发的线程（主线程）；只有该线程上的失败计入这一轮汇总。
     *
     * 补发在 15s 窗口末尾/服务就绪瞬间进行，automation 与车辆信号线程也可能
     * 恰在此刻直写；它们的失败不属于这一轮，必须照常提示，不能被吞进汇总。
     */
    @Volatile
    private var flushThread: Thread? = null
    private var suppressedWriteFailures = 0
    private var lastSuppressedWriteReason: String? = null

    /** 启动期排队中的写入条数（诊断页展示）。 */
    val pendingStartupWrites: Int get() = startupGate.size

    private var appCtx: Context? = null

    /** 应用上下文（供信号/媒体等兼容通道延迟探测）。 */
    fun appContext(): Context? = appCtx

    /**
     * 启动期排队使用的时间源（默认系统时钟）。
     *
     * 生产路径没有理由替换它；单测注入假时钟才能精确卡到 15s 窗口边界。
     */
    internal var startupClock: () -> Long = { SystemClock.elapsedRealtime() }

    /**
     * 单测专用：注入假通道/假逻辑，绕过 [init] 的真机探测与异步连接。
     *
     * 「排队 → 补发 → 汇总一条 toast」要在 [VehicleController] 这一层验证，
     * 但 [init] 依赖车机服务与平台探测，Robolectric 里跑不起来。
     */
    internal fun installForTest(
        testGateway: VehicleGateway,
        testLogic: HvacLogic,
        context: Context,
        clock: () -> Long,
    ) {
        gateway = testGateway
        logic = testLogic
        appCtx = context.applicationContext
        startupClock = clock
        startupGate.reset(clock())
        startupGatePumpScheduled = false
        flushThread = null
        suppressedWriteFailures = 0
        lastSuppressedWriteReason = null
        rollbackPending = false
        lastNotifiedState = null
        lastWriteOk = true
        lastWriteError = null
        lastWriteAt = 0L
        initialized = true
    }

    /** 单测专用：清掉排队、挂起的主线程任务与汇总状态，避免用例之间串场。 */
    internal fun resetAfterTest() {
        main.removeCallbacksAndMessages(null)
        startupGate.clear()
        startupGatePumpScheduled = false
        flushThread = null
        suppressedWriteFailures = 0
        lastSuppressedWriteReason = null
        rollbackPending = false
        lastNotifiedState = null
        lastWriteOk = true
        lastWriteError = null
        lastWriteAt = 0L
        initialized = false
        appCtx = null
        startupClock = { SystemClock.elapsedRealtime() }
    }

    fun init(context: Context, prefs: Prefs) {
        if (initialized) return
        initialized = true
        // 冷启动计时从这里开始：窗口内车控服务未就绪的写入先排队，避免逐条失败弹 toast。
        startupGate.reset(startupClock())
        appCtx = context.applicationContext
        // `car_signal` 信号变化 → 车身状态变化 → 桌面立刻刷新
        // （收到变化就 publishBodyState）。
        EcarxSignals.onSignalChanged = {
            main.post { onBodyStateChanged?.invoke() }
        }
        platformProfile = com.cardesk.launcher.core.Platforms.detect(context, prefs.platformOverride)
        val profile = platformProfile!!
        val wantReal = when (prefs.vehicleSource) {
            2 -> true
            1 -> false
            else -> true
        }
        val candidates = if (wantReal) {
            val order = com.cardesk.launcher.core.Platforms.gatewayPriority(profile.platform)
            order.mapNotNull { channel ->
                when (channel) {
                    VehicleGateway.CHANNEL_ADAPTAPI ->
                        if (AdaptapiGateway.probe()) AdaptapiGateway(context) else null
                    VehicleGateway.CHANNEL_CARLIB ->
                        if (CarLibGateway.probe()) CarLibGateway(context) else null
                    VehicleGateway.CHANNEL_MOCK -> MockVehicleGateway()
                    else -> null
                }
            }
        } else {
            listOf(MockVehicleGateway())
        }
        val list = if (candidates.isEmpty()) listOf(MockVehicleGateway()) else candidates
        // 排障场景：要能回答「这台车机上到底选了哪条通道、按什么顺序试的」。
        Logx.i(
            LogTags.VEHICLE,
            "初始化车控",
            "platform" to profile.platform.label,
            "wantReal" to wantReal,
            "candidates" to list.joinToString(",") { it.id },
            "vehicleSourcePref" to prefs.vehicleSource,
        )
        tryNext(list, 0)
    }

    /** 依次尝试通道，全部失败才落到模拟车。 */
    private fun tryNext(candidates: List<VehicleGateway>, index: Int) {
        if (index >= candidates.size) {
            fallbackToMock()
            return
        }
        val gw = candidates[index]
        sourceLabel = "${gw.displayName}（连接中…）"
        // 排障场景：通道降级链的每一跳都要留痕——
        // 「真车通道连不上」是车控无效最常见的原因。
        Logx.i(
            LogTags.VEHICLE,
            "尝试连接车控通道",
            "channel" to gw.id,
            "impl" to gw.displayName,
            "index" to index,
            "total" to candidates.size,
        )
        bind(gw)
        gw.connect { ok ->
            main.post {
                if (ok) {
                    sourceLabel = gw.displayName
                    Logx.i(
                        LogTags.VEHICLE,
                        "车控通道连接成功",
                        "channel" to gw.id,
                        "impl" to gw.displayName,
                        "serviceConnected" to runCatching { gw.isServiceConnected() }.getOrDefault(false),
                    )
                    appCtx?.let { ctx -> runCatching { EcarxSignals.connect(ctx) } }
                    notifyChanged()
                    main.postDelayed({ resync() }, 1500L)
                } else {
                    val reason = gw.lastError() ?: "通道未返回失败原因"
                    Logx.w(
                        LogTags.VEHICLE,
                        "车控通道连接失败",
                        "channel" to gw.id,
                        "impl" to gw.displayName,
                        "reason" to reason,
                    )
                    try {
                        gw.disconnect()
                    } catch (ignored: Throwable) {
                        Logx.d(LogTags.VEHICLE, "断开失败通道时异常", "channel" to gw.id)
                    }
                    tryNext(candidates, index + 1)
                }
            }
        }
    }

    /** 运行时切换数据源：断开旧通道后按 prefs 重新探测/连接。 */
    fun reconnect(context: Context, prefs: Prefs) {
        // 排障场景：用户改设置里的「车控数据源」后要重连，日志里要能看到这次切换。
        Logx.i(LogTags.VEHICLE, "重连车控通道", "vehicleSourcePref" to prefs.vehicleSource)
        if (::gateway.isInitialized) {
            try {
                gateway.disconnect()
            } catch (t: Throwable) {
                // 旧通道断不开也不影响新通道
                Logx.w(LogTags.VEHICLE, "断开旧通道异常", t, "channel" to runCatching { gateway.id }.getOrDefault("?"))
            }
        }
        initialized = false
        isMockFallback = false
        lastWriteError = null
        lastWriteOk = true
        init(context, prefs)
    }

    fun addObserver(observer: (HvacState) -> Unit) {
        observers.add(observer)
        if (initialized) observer(state)
    }

    fun removeObserver(observer: (HvacState) -> Unit) {
        observers.remove(observer)
    }

    // ------------------------------------------------------------ 空调动作

    fun togglePower() = act("电源") { togglePower() }
    fun toggleAc() = act("A/C") { toggleAc() }
    /** @param deferUntilReady 启动期自动任务写入：服务未就绪时先排队，就绪后补发。 */
    fun setAc(on: Boolean, deferUntilReady: Boolean = false) =
        act("A/C", deferUntilReady) { setAc(on) }
    fun toggleAuto() = act("AUTO") { toggleAuto() }
    fun setAuto(on: Boolean, deferUntilReady: Boolean = false) =
        act("AUTO", deferUntilReady) { setAuto(on) }
    fun toggleCirculation() = act("循环模式") { toggleCirculation() }
    fun setCirculation(inner: Boolean, deferUntilReady: Boolean = false) =
        act("循环模式", deferUntilReady) { setCirculation(inner) }
    fun stepFan(delta: Int) = act("风量") { stepFan(delta) }
    /** MAX 风量：7↔3 两态切换，未开机先上电（场景页 MAX 键）。 */
    fun toggleMaxFan() = act("MAX风量") { toggleMaxFan() }
    // 温度同样是主/副驾两个独立属性：key 带 zone，避免将来进入启动排队时互相覆盖。
    fun stepTemp(zone: Int, delta: Float) = act("温度", zone = zone) { stepTemp(zone, delta) }
    fun toggleSync() = act("双区同步") { toggleSync() }
    fun toggleDefrostFront() = act("前除霜") { toggleDefrostFront() }
    fun toggleDefrostRear() = act("后除霜") { toggleDefrostRear() }
    fun setBlowing(index: Int) = act("吹风模式") { setBlowing(index) }

    /** 按位掩码设吹风（face=1 / leg=2 / window=4）。 */
    fun setBlowingMask(mask: Int) = act("吹风模式(掩码)") { setBlowingMask(mask) }
    fun cycleSeat(zone: Int, heat: Boolean) =
        act(if (heat) "座椅加热" else "座椅通风", zone = zone) { cycleSeat(zone, heat) }
    fun setSeatLevel(zone: Int, heat: Boolean, level: Int, deferUntilReady: Boolean = false) =
        act(if (heat) "座椅加热" else "座椅通风", deferUntilReady, zone = zone) {
            setSeatLevel(zone, heat, level)
        }

    /**
     * 切驾驶模式（第九十五轮补丁）：给状态栏「驾驶模式 · xx」胶囊的快捷面板用。
     *
     * 厂商没有公开的「设置驾驶模式」封装，这里按 AdaptAPI 的 `setFunctionValue`
     * 语义写，**写完回读确认**：
     *
     * 写入顺序（第一百三十五轮改）：
     * - **两参** `setFunctionValue(570491136, 模式号)`（文档口径，无 zone）——
     *   对标 App `DriveModeController.writeDriveModeAdaptApi` 的第一选择；
     * - 失败再试 **三参** `(570491136, zone=2, 模式号)`，再试 `(…, zone=1, …)`。
     *
     * 以前只有两参一条路（`writeFunction`），固件不提供两参重载时就**切不了**；
     * 现在与对标 App 口径一致（见 [DriveModeSwitch]）。
     *
     * 写车是同步 binder，放后台线程；结果回主线程。
     * Mock 通道不做回读（它本来就没有真实模式值，回读校验必然失败）。
     *
     * @param value [DriveMode.SELECTION_*]
     * @param onResult `(ok, message)`，message 可直接展示给用户
     */
    fun setDriveMode(value: Int, onResult: (Boolean, String) -> Unit) {
        if (!initialized || !::gateway.isInitialized) {
            Logx.w(LogTags.VEHICLE, "切换驾驶模式被忽略（车控未初始化）", "value" to value)
            onResult(false, "车控还没连接好，稍后再试")
            return
        }
        val gw = gateway
        val mock = gw.id == "mock"
        Thread {
            val label = DriveMode.fullLabel(value)
            // 两参优先 + zone 降级（与对标 App DriveModeController.writeDriveModeAdaptApi 一致）。
            var written = DriveModeSwitch.write(gw, value)
            var ok = written
            if (!mock && written) ok = verifyDriveMode(gw, value)
            val failureReason = runCatching { gw.lastError() }.getOrNull()
            Logx.i(
                LogTags.VEHICLE,
                if (ok) "切换驾驶模式成功" else "切换驾驶模式失败",
                "value" to value,
                "label" to label,
                "written" to written,
                "channel" to runCatching { gw.id }.getOrDefault("?"),
                "reason" to failureReason,
            )
            main.post {
                if (ok) {
                    notifyChanged()
                    onResult(true, "已切换到 $label")
                } else {
                    onResult(false, "切换失败：这台车机不允许桌面直接写驾驶模式（${failureReason ?: "文档口径的写入接口不可用"}）")
                }
            }
        }.start()
    }

    /**
     * 写完后回读，最多等 1.2 秒确认模式真的变了。
     *
     * 读也按文档口径：先一参 `getFunctionValue(0x22010100)`，读不到再退两参
     * （部分固件只实现带 zone 的读取；两者都在文档的方法族里）。
     */
    private fun verifyDriveMode(gw: VehicleGateway, want: Int): Boolean {
        repeat(6) {
            Thread.sleep(200)
            val now = runCatching { gw.readFunction(DriveMode.FUNCTION_DRIVE_MODE_SELECT) }.getOrNull()
                ?: runCatching { gw.readValue(DriveMode.FUNCTION_DRIVE_MODE_SELECT, 0) }.getOrNull()
                ?: runCatching { gw.readValue(DriveMode.FUNCTION_DRIVE_MODE_SELECT, DriveMode.ZONE) }.getOrNull()
            if (now != null && DriveMode.normalizeModeId(now) == DriveMode.normalizeModeId(want)) {
                return true
            }
        }
        return false
    }

    // ------------------------------------------------------------ 动态驾驶模式清单

    /** 车机动态返回的原始支持驾驶模式列表（由后台采样线程刷新，主线程只读缓存）。 */
    @Volatile
    private var supportedDriveModesRaw: IntArray? = null

    /** 最近一次向车机查询支持驾驶模式的单调时间戳（毫秒）。 */
    @Volatile
    private var supportedDriveModesAt: Long = 0L

    /**
     * 返回本车当前支持的驾驶模式（按规范顺序排好，无主线程 binder 开销）。
     *
     * 尚未采到或固件返回空列表时自动回落到 [DriveMode.SUPPORTED_VALUES]（经济 / 舒适 / 运动）。
     *
     * @param currentRaw 可选的当前模式原始值；若有效但不在动态列表里，会自动补入保证高亮与可读。
     */
    fun supportedDriveModes(currentRaw: Int? = null): IntArray =
        DriveMode.resolveSupportedModes(supportedDriveModesRaw, currentRaw)

    /**
     * 后台线程节流刷新「本车支持的驾驶模式」。
     *
     * `CarFunctionSupported.getSupportedFunctionValue(DM_FUNC_DRIVE_MODE_SELECT)` 每次要查
     * 12 路 `PaDm*` 信号，不需要每秒刷一次：已有非空结果时 15 秒刷一次，空/未查时 3 秒重试。
     */
    internal fun maybeRefreshSupportedDriveModes(gw: VehicleGateway, force: Boolean = false) {
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
        val existing = supportedDriveModesRaw
        val minInterval = if (existing != null && existing.isNotEmpty()) {
            SUPPORTED_MODES_REFRESH_MS
        } else {
            SUPPORTED_MODES_RETRY_MS
        }
        if (!force && supportedDriveModesAt > 0L && now - supportedDriveModesAt < minInterval) {
            return
        }
        supportedDriveModesAt = now
        val raw = runCatching { gw.supportedFunctionValues(DriveMode.FUNCTION_DRIVE_MODE_SELECT) }.getOrNull()
        val prev = supportedDriveModesRaw
        if (raw != null && raw.isNotEmpty()) {
            val resolved = DriveMode.resolveSupportedModes(raw)
            if (prev == null || !prev.contentEquals(resolved)) {
                supportedDriveModesRaw = resolved
                Logx.i(
                    LogTags.SIGNAL,
                    "动态读取支持驾驶模式",
                    "channel" to runCatching { gw.id }.getOrDefault("?"),
                    "count" to resolved.size,
                    "modes" to resolved.joinToString(",") { "${DriveMode.chipLabel(it)}($it)" },
                )
            }
        } else if (prev == null) {
            Logx.d(
                LogTags.SIGNAL,
                "动态驾驶模式列表为空，使用默认兜底",
                "channel" to runCatching { gw.id }.getOrDefault("?"),
                "rawNull" to (raw == null),
            )
        }
    }

    /** 单测或切换网关时重置动态驾驶模式缓存。 */
    internal fun resetSupportedDriveModesCache() {
        supportedDriveModesRaw = null
        supportedDriveModesAt = 0L
    }

    /**
     * 写发动机启停（ISS）。
     *
     * 功能号 `537002240`（`0x20020100`，
     * `IVehicle.SETTING_FUNC_ENGINE_STOP_START`），见 [IssControl]。
     *
     * 写完**回读确认**：厂商的读侧在信号缺失时返回默认值 `1`，
     * 所以只有读到 `0` 才算「确凿关闭」（见 [IssControl.State.isOn]）。
     * 回读确认不了时**如实说「已下发但没确认」**，不谎报成功。
     *
     * 写车是同步 binder，放后台线程；结果回主线程。
     *
     * @param onResult `(ok, message)`，message 可直接展示给用户
     */
    fun setIssEnabled(on: Boolean, onResult: (Boolean, String) -> Unit) {
        if (!initialized || !::gateway.isInitialized) {
            Logx.w(LogTags.VEHICLE, "切换启停被忽略（车控未初始化）", "target" to on)
            onResult(false, "车控还没连接好，稍后再试")
            return
        }
        val gw = gateway
        val mock = gw.id == "mock"
        Thread {
            val written = IssControl.write(gw, on)
            val reason = runCatching { gw.lastError() }.getOrNull()
            // 模拟通道没有真值：写入即视为生效（回读校验必然失败）。
            var confirmed = mock && written
            if (written && !mock) {
                confirmed = verifyIss(gw, on)
            }
            Logx.i(
                LogTags.VEHICLE,
                if (written) "启停写入已下发" else "启停写入失败",
                "target" to if (on) "开启" else "关闭",
                "written" to written,
                "confirmed" to confirmed,
                "channel" to runCatching { gw.id }.getOrDefault("?"),
                "reason" to reason,
            )
            main.post {
                when {
                    written && confirmed -> onResult(true, if (on) "已开启启停" else "已关闭启停")
                    written -> onResult(
                        true,
                        "已下发启停指令，但这台车机回读没确认（回读不可信或还没应用）",
                    )
                    else -> onResult(
                        false,
                        "这台车机不接受桌面写启停（${reason ?: "文档口径的写入接口不可用"}）",
                    )
                }
            }
        }.start()
    }

    /**
     * 写完后回读启停状态，最多等 1.2 秒确认真的变了。
     *
     * 只有读到**目标值**才算确认：关 = 读到 `0`；开 = 读到 `1`
     * **且**固件确认有这条信号（否则读到的是信号缺失时的默认值 1）。
     */
    private fun verifyIss(gw: VehicleGateway, want: Boolean): Boolean {
        repeat(6) {
            Thread.sleep(200)
            val state = IssControl.read(gw)
            if (state.isOn == want) return true
        }
        return false
    }

    /**
     * 读一次启停状态（给设置页显示用）。
     *
     * 读不到返回 null；**读得到也不一定是准的**（见 [IssControl.State.isOn]）。
     */
    fun readIssState(): IssControl.State? {
        if (!initialized || !::gateway.isInitialized) return null
        return runCatching { IssControl.read(gateway) }.getOrNull()
    }

    /**
     * 复位行程2（自复位行程）。
     *
     * ## 文档依据与限制
     *
     * `docs/ecarx-adapterapi/15-energy-trip-tpms.md` 里 `ITripData` 只有复位**常量**
     * （`TRIP_FUNC_RESET = 0x24800200` 等），jar 里**没有任何消费方**；
     * 行程2 的复位入口只能按文档里出现的几种方式依次尝试：
     *
     * 1. `ICarFunction` 两参写 `0x24800200 = 1`（文档口径的复位功能号）；
     * 2. 事件属性 `Trip2(0x21603022) = 1`（`GeelyProto.ManualResetTripValues`）；
     * 3. DID 属性 `TS_Callback_manualResetTrip(0x21402057) = 1`；
     *
     * 每次写入后回读行程2（`TS_OdometerTripMeter2` / `TS_EDT_time2`），
     * 里程或时长归零才算成功；全部失败就如实返回「不支持」。
     */
    fun resetTrip2(onResult: (Boolean, String) -> Unit) {
        if (!initialized || !::gateway.isInitialized) {
            Logx.w(LogTags.VEHICLE, "复位行程2被忽略（车控未初始化）")
            onResult(false, "车控还没连接好，稍后再试")
            return
        }
        val gw = gateway
        val mock = gw.id == "mock"
        Thread {
            val before = runCatching { TripSignals.readTrip2() }.getOrNull()
            val attempts = listOf<Pair<String, () -> Boolean>>(
                "功能号 0x24800200=1" to {
                    gw.writeFunction(TripSignals.FUNCTION_TRIP_RESET, 1)
                },
                "属性 Trip2(0x21603022)=1" to {
                    CarProperties.writeInt(TripSignals.PROP_TRIP2_RESET, 0, 1)
                },
                "属性 手动复位回调(0x21402057)=1" to {
                    CarProperties.writeInt(TripSignals.PROP_MANUAL_RESET_CALLBACK, 0, 1)
                },
            )
            var written = false
            var applied = false
            var attempted = 0
            for ((name, write) in attempts) {
                attempted++
                val ok = runCatching { write() }.getOrDefault(false)
                Logx.i(
                    LogTags.VEHICLE,
                    "行程2复位尝试",
                    "attempt" to name,
                    "written" to ok,
                    "channel" to runCatching { gw.id }.getOrDefault("?"),
                )
                if (!ok && !mock) continue
                written = true
                if (mock) {
                    applied = true
                    break
                }
                Thread.sleep(300)
                val after = runCatching { TripSignals.readTrip2() }.getOrNull()
                if (resetApplied(before, after)) {
                    applied = true
                    break
                }
            }
            val ok = applied
            Logx.i(
                LogTags.VEHICLE,
                if (ok) "复位行程2成功" else "复位行程2失败",
                "attempts" to attempted,
                "written" to written,
                "channel" to runCatching { gw.id }.getOrDefault("?"),
            )
            main.post {
                if (ok) {
                    notifyChanged()
                    onResult(true, "已复位行程2")
                } else if (written) {
                    onResult(false, "已下发复位指令，但这台车机回读不到行程2，无法确认是否生效")
                } else {
                    onResult(false, "这台车机不支持桌面复位行程2（文档里的 3 种复位入口都不可写）")
                }
            }
        }.start()
    }

    /** 复位生效判定：里程或时长明显下降（归零）才算。 */
    private fun resetApplied(before: TripSignals.Trip2?, after: TripSignals.Trip2?): Boolean {
        if (after == null) return false
        val afterKm = after.distanceKm
        val afterMs = after.durationMs
        if (afterKm == null && afterMs == null) return false
        if (afterKm != null && before?.distanceKm != null) {
            if (afterKm < before.distanceKm - 0.001) return true
        }
        if (afterMs != null && before?.durationMs != null) {
            if (afterMs < before.durationMs - 1_000L) return true
        }
        return afterKm == 0.0 || afterMs == 0L
    }

    private fun act(
        op: String,
        deferUntilReady: Boolean = false,
        zone: Int? = null,
        block: HvacLogic.() -> Unit,
    ) {
        if (!initialized) {
            Logx.w(LogTags.HVAC, "空调操作被忽略（车控未初始化）", "op" to op)
            return
        }
        // 去重键必须区分 zone：座椅加热/通风主驾与副驾是两个独立属性，
        // 共用 "座椅加热" 会让后一条覆盖前一条，启动时静默丢一侧配置。
        val key = if (zone != null) "$op:$zone" else op
        // 仅启动期自动任务/进桌面任务（deferUntilReady=true）在服务未就绪时排队；
        // 用户手动操作必须立即乐观更新，不能为等车控服务而卡住界面。
        if (deferUntilReady && shouldQueueStartupWrite() &&
            startupGate.submit(key, startupClock()) { performAct(op, block) }
        ) {
            // 排障场景：启动瞬间规则/进桌面任务集中触发时，要能看出它们没有立刻写车。
            Logx.d(
                LogTags.HVAC,
                "车控操作排队（等待车机服务就绪）",
                "op" to op,
                "key" to key,
                "pending" to startupGate.size,
            )
            scheduleStartupGatePump()
            return
        }
        // 服务已就绪或窗口已过：这笔是更新的意图，丢掉同 key 尚未补发的旧值。
        startupGate.remove(key)
        performAct(op, block)
    }

    /** 真正执行一次车控动作；排队补发与正常路径共用。 */
    private fun performAct(op: String, block: HvacLogic.() -> Unit) {
        val before = logic.writeAttempts
        logic.block()
        // 只有真的写过车才汇报结果（有些操作会因为值没变而直接返回）
        if (logic.writeAttempts != before) reportWriteResult(op)
        notifyChanged()
        scheduleResync()
    }

    /** 启动窗口内、车控服务尚未就绪时才排队。 */
    private fun shouldQueueStartupWrite(): Boolean {
        if (!this::gateway.isInitialized) return false
        if (!startupGate.withinWindow(startupClock())) return false
        return runCatching { !gateway.isServiceConnected() }.getOrDefault(false)
    }

    private val startupGatePump = object : Runnable {
        override fun run() {
            startupGatePumpScheduled = false
            if (!initialized) return
            val ready = runCatching { gateway.isServiceConnected() }.getOrDefault(false)
            if (!ready && startupGate.withinWindow(startupClock())) {
                startupGatePumpScheduled = true
                main.postDelayed(this, STARTUP_GATE_POLL_MS)
                return
            }
            flushStartupGate(deadline = !ready)
        }
    }

    private fun scheduleStartupGatePump() {
        if (startupGatePumpScheduled) return
        startupGatePumpScheduled = true
        main.postDelayed(startupGatePump, STARTUP_GATE_POLL_MS)
    }

    /**
     * 补发启动期排队的写入。
     *
     * 补发期间即使失败也只汇总提示一次（[suppressedWriteFailures]），
     * 避免「启动时一次弹好几条」；每笔失败仍按原逻辑记诊断日志并回读回滚。
     */
    private fun flushStartupGate(deadline: Boolean) {
        val actions = startupGate.drain()
        if (actions.isEmpty()) return
        Logx.i(
            LogTags.HVAC,
            if (deadline) "启动期车控写入补发（等待超时）" else "启动期车控写入补发（服务已就绪）",
            "count" to actions.size,
            "ops" to actions.joinToString(",") { it.key },
            "waitedMs" to if (deadline) STARTUP_WRITE_WINDOW_MS else -1L,
        )
        // 只汇总本线程（主线程）补发产生的失败；automation/信号线程恰在此刻的
        // 直写失败仍按原逻辑立即提示，不能被算进这一轮。
        flushThread = Thread.currentThread()
        suppressedWriteFailures = 0
        lastSuppressedWriteReason = null
        try {
            for (action in actions) {
                runCatching { action.run() }.onFailure {
                    Logx.e(LogTags.HVAC, "启动期补发车控操作异常", it, "key" to action.key)
                }
            }
        } finally {
            flushThread = null
        }
        val text = startupWriteFailureToast(suppressedWriteFailures, lastSuppressedWriteReason)
        if (text != null) {
            toast(text)
            rollbackPending = true
            main.post { resync() }
        }
        // 补发过程中（automation 线程）可能又排进了新动作；别让它们等到没人轮询。
        if (startupGate.size > 0) scheduleStartupGatePump()
    }

    /**
     * 把最近一次写入的结果记录下来，并在失败时给出可见提示。
     *
     * 失败时立刻回读一次，把乐观更新回滚——否则 UI 会一直显示一个车机并不认可的状态。
     */
    private fun reportWriteResult(op: String) {
        val ok = logic.lastWriteOk
        lastWriteOk = ok
        lastWriteAt = SystemClock.elapsedRealtime()
        if (ok) {
            lastWriteError = null
            Logx.i(
                LogTags.HVAC,
                "车控写入成功",
                "op" to op,
                "channel" to runCatching { gateway.id }.getOrDefault("?"),
                "ok" to true,
            )
            return
        }
        val reason = gateway.lastError() ?: "通道 ${runCatching { gateway.id }.getOrDefault("?")} 未返回成功"
        lastWriteError = reason
        val suppressed = flushThread === Thread.currentThread()
        // 排障场景：写入失败是用户最常反馈的问题——失败原因、是否回读回滚都要能看到。
        Logx.w(
            LogTags.HVAC,
            "车控写入失败",
            "op" to op,
            "channel" to runCatching { gateway.id }.getOrDefault("?"),
            "reason" to reason,
            "rollback" to "计划回读",
            "toast" to if (suppressed) "suppressed" else "shown",
        )
        // 回滚乐观值
        rollbackPending = true
        if (suppressed) {
            // 启动期补发：先记账，整轮结束只提示一条。
            suppressedWriteFailures++
            lastSuppressedWriteReason = reason
            return
        }
        toast("车控写入失败：$reason")
        main.post { resync() }
    }

    // ------------------------------------------------------------ 360

    fun set360(on: Boolean): Boolean {
        if (!initialized) {
            Logx.w(LogTags.CAM360, "360 操作被忽略（车控未初始化）", "on" to on)
            return false
        }
        val ok = gateway.set360(on)
        if (!ok) {
            val reason = gateway.lastError() ?: "通道 ${runCatching { gateway.id }.getOrDefault("?")} 未接受 360 请求"
            lastWriteError = reason
            lastWriteOk = false
            // 排障场景：360 打不开/关不掉，要能看出是写入被拒还是通道不支持。
            Logx.w(
                LogTags.CAM360,
                "360 写入失败",
                "on" to on,
                "channel" to runCatching { gateway.id }.getOrDefault("?"),
                "reason" to reason,
            )
        } else {
            // 第218轮：写成功了就把状态记住 —— 按键增强要「切换」360，得知道当前值。
            is360On = on
            Logx.event(
                LogTags.CAM360,
                if (on) "打开 360" else "关闭 360",
                "channel" to runCatching { gateway.id }.getOrDefault("?"),
                "ok" to true,
            )
        }
        return ok
    }

    fun select360View(view: Int): Boolean {
        if (!initialized) {
            Logx.w(LogTags.CAM360, "360 视角切换被忽略（车控未初始化）", "view" to view)
            return false
        }
        val ok = gateway.select360View(view)
        if (!ok) {
            val reason = gateway.lastError() ?: "通道 ${runCatching { gateway.id }.getOrDefault("?")} 未接受视角切换"
            lastWriteError = reason
            lastWriteOk = false
            Logx.w(
                LogTags.CAM360,
                "360 视角切换失败",
                "view" to view,
                "channel" to runCatching { gateway.id }.getOrDefault("?"),
                "reason" to reason,
            )
        } else {
            Logx.event(
                LogTags.CAM360,
                "切换 360 视角",
                "view" to view,
                "channel" to runCatching { gateway.id }.getOrDefault("?"),
                "ok" to true,
            )
        }
        return ok
    }

    /**
     * 按时序切 360 视角
     * 延时（设置里的「视角延迟」，是 100/300/800ms）→ 下发 → 800ms 后回读校验
     * 不一致就补发一次。
     *
     *  是**单飞**的：新一次调度会撤掉上一次还没执行的视角请求
     * （`MAIN.removeCallbacks(APPLY_VIEW)`），这里用同一个 pending 句柄保持一致。
     *
     * @param view 车端视角编号（0..9，-1 = 不设置）
     */
    fun schedule360View(view: Int, delayMs: Int) {
        if (!initialized) {
            Logx.w(LogTags.CAM360, "360 视角调度被忽略（车控未初始化）", "view" to view)
            return
        }
        pending360View?.let { main.removeCallbacks(it) }
        Logx.d(LogTags.CAM360, "调度 360 视角", "view" to view, "delayMs" to delayMs)
        val runnable = Runnable {
            pending360View = null
            select360View(view)
            // 是写完 700ms 回读校验
            // 这里取 800ms，回读不一致就补发一次。
            main.postDelayed({
                val readBack = runCatching {
                    gateway.readValue(HvacIds.FUNC_360_VIEW, HvacIds.ZONE_GLOBAL)
                }.getOrNull()
                if (readBack != null && readBack != view) {
                    Logx.w(
                        LogTags.CAM360, "360 视角回读不一致，补发一次",
                        "want" to view, "actual" to readBack,
                    )
                    select360View(view)
                }
            }, VIEW_VERIFY_MS)
        }
        pending360View = runnable
        main.postDelayed(runnable, delayMs.toLong())
    }

    /**
     * 车控通道自检：写一次 A/C 并读回，用来在真机上确认「写」这条路是通的。
     *
     * 返回一行可直接展示给用户的结果描述。
     */
    fun selfTest(): String {
        if (!initialized) return "车控未初始化"
        val before = logic.state.ac
        val want = !before
        Logx.i(LogTags.VEHICLE, "车控自检开始", "channel" to runCatching { gateway.id }.getOrDefault("?"))
        val ok = gateway.setHvac(HvacIds.AC, HvacIds.ZONE_GLOBAL, if (want) 1 else 0)
        if (!ok) {
            val reason = gateway.lastError() ?: "通道 ${runCatching { gateway.id }.getOrDefault("?")} 未返回成功"
            lastWriteOk = false
            lastWriteError = reason
            Logx.w(LogTags.VEHICLE, "车控自检：写入失败", "reason" to reason)
            return "写入失败：$reason"
        }
        lastWriteOk = true
        lastWriteError = null
        val readBack = gateway.readValue(HvacIds.AC, HvacIds.ZONE_GLOBAL)
        val readText = when {
            readBack == null -> "回读失败（该通道不支持回读）"
            (readBack != 0) == want -> "回读一致（A/C = ${if (want) "开" else "关"}）"
            else -> "回读不一致（写入 ${if (want) "开" else "关"}，读到 ${if (readBack != 0) "开" else "关"}）"
        }
        // 自检改变了车机状态，写回原值
        gateway.setHvac(HvacIds.AC, HvacIds.ZONE_GLOBAL, if (before) 1 else 0)
        // 排障场景：自检结果要能回答「写这条路到底通不通」。
        Logx.i(
            LogTags.VEHICLE,
            "车控自检完成",
            "write" to "ok",
            "readBack" to readBack,
            "result" to readText,
        )
        return "写入成功，$readText"
    }

    // ------------------------------------------------------------ 同步

    /**
     * **车辆信号自检**（第三十六轮新增）：逐条探测各条**读取**通道，输出一份可读结论。
     *
     * 与 [selfTest]（测「写」这条路）互补——这里测的是「读」：
     * 车门、车窗、总里程、续航、油耗、车速、行程各读得到读不到。
     *
     * 真机上这四条通道能不能通，之前只能靠翻日志猜；现在点一下就有明确结论。
     */
    fun signalSelfTest(): String {
        val ctx = appCtx
        val lines = ArrayList<String>(8)

        // —— CarPropertyManager（车门 / 车窗 / 总里程）——
        val carOk = ctx != null && CarBodySignals.attach(ctx)
        lines += "CarPropertyManager：${if (carOk) "可用" else "不可用（${CarProperties.lastError() ?: "未知原因"}）"}"

        val windows = if (carOk) CarBodySignals.readWindows() else null
        lines += "车窗 WINDOW_POS：${describeWindows(windows)}"

        val doors = if (carOk) CarBodySignals.readDoorsViaProperty() else null
        lines += "车门 DOOR_POS：${describeDoors(doors)}"

        // 第四十五轮新增的第四档：MC / Geely 事件属性。
        // 第七十二轮：这组属性在车机的 car_service 清单里确实存在（只读），
        // 之前读不到是属性通道没建起来（createCar 重载调错），现在通了。
        val mc = McDoorSignals.read()
        lines += "车门 MC 事件属性：${if (mc == null) "读不到（属性通道上没读到这组属性）" else {
            describeDoors(mc.doors) + " 后备箱=" + (mc.trunk?.let { if (it) "关" else "开" } ?: "?")
        }}"
        // 第七十八轮新增：这组属性的**实读结果**（类型 / 原始值）。
        // 之前只列了「清单里有什么」，却答不出「车机到底返回了什么」——
        // 因为读失败时一条日志都没有（类型不符的异常被吞成 null）。
        // 这一行把那个洞补上：下一份诊断包能直接看到
        // 「左前门 0x21701414 area=0 类型=byte[] 值=1」这样的结论。
        runCatching { McDoorSignals.probeRaw() }
            .onSuccess { probe -> if (probe.isNotEmpty()) lines += "车门属性原始值：" + probe.joinToString("; ") }
            .onFailure { lines += "车门属性原始值探测失败：${it.message}" }

        // 第七十二轮：属性清单 —— 唯一能回答「这台车到底支持哪些属性」的权威来源。
        val propCfgs = CarProperties.propertyConfigs()
        lines += "car_service 属性清单：" + (
            if (propCfgs == null) "读不到" else {
                val doors = propCfgs.filter { it.propertyId in PaCpDoorProps.ALL }
                "共 ${propCfgs.size} 个 | 车门属性 " +
                    (if (doors.isEmpty()) "未注册" else doors.joinToString(",") {
                        "0x%08X(areas=%s,type=%s)".format(it.propertyId, it.areaIds.joinToString("&"), it.typeName)
                    })
            }
            )

        // —— 第六十六轮新增：车机原生的 IDoorAndWindow（车门 + 车窗的唯一布尔来源）——
        val oemOk = ctx != null && OemDoorWindowSignals.attach(ctx)
        lines += "IDoorAndWindow 通道：${if (oemOk) "可用" else "不可用（${OemDoorWindowSignals.lastError() ?: "未知原因"}）"}"
        val oemDoors = OemDoorWindowSignals.doorsClosed()
        lines += "车门 IDoorAndWindow：${describeDoors(oemDoors)}"
        val oemWindows = OemDoorWindowSignals.windowsOpenEach()
        lines += "车窗 IDoorAndWindow：${describeEach(oemWindows, true)}"

        // —— 第六十六轮新增：Adapt 常量按名解析（zone / 功能号）——
        val doorZones = AdaptapiConstants.doorZones()
        lines += "Adapt 门区常量：" + (
            if (doorZones == null) "按名解析不到（退回 {1,4,16,64}）"
            else AdaptapiConstants.DOOR_ZONE_NAMES.mapIndexed { i, n ->
                "$n=" + (doorZones.getOrNull(i)?.toString() ?: "?")
            }.joinToString(",")
            )
        val windowFunc = AdaptapiConstants.funcId(AdaptapiConstants.FUNC_WINDOW)
        lines += "Adapt 车窗功能号 BCM_FUNC_WINDOW：${windowFunc?.toString() ?: "按名解析不到"}"
        val windowZones = AdaptapiConstants.windowZones()
        lines += "Adapt 窗区常量：" + (
            if (windowZones == null) "按名解析不到"
            else AdaptapiConstants.WINDOW_ZONE_NAMES.mapIndexed { i, n ->
                "$n=" + (windowZones.getOrNull(i)?.toString() ?: "?")
            }.joinToString(",")
            )
        val adaptWindows = AdaptapiBody.readWindowsEach(gateway)
        lines += "车窗 BCM_FUNC_WINDOW：${describeEach(adaptWindows, true)}"

        // 车身状态走的是**哪一条来源**（降级链
        // car_signal → IDoorAndWindow → BCM_DOOR_POS → DOOR_POS 属性 → MC）。
        // 真车排障最需要的就是这一行 —— 「车门状态读不到」时能立刻知道卡在哪一档。
        val body = runCatching { BodyState.resolve(gateway, EcarxSignals.isAvailable(), ctx) }.getOrNull()
        lines += "车身状态降级链：${if (body == null) "读不到" else {
            "来源=${body.source} 全关=${body.allClosed} 有效=${body.valid}"
        }}"

        // 车窗降级链：IDoorAndWindow → BCM_FUNC_WINDOW → WINDOW_POS 属性。
        val win = runCatching { WindowState.resolve(gateway, ctx) }.getOrNull()
        lines += "车窗状态降级链：${if (win == null) "读不到" else {
            "来源=${win.source} 全关=${win.allClosed}"
        }}"

        val odo = if (carOk) CarBodySignals.readOdometerKm() else null
        lines += "总里程 PERF_ODOMETER：${if (odo != null) "$odo km" else "读不到"}"

        // —— AdaptAPI 通道 ——
        // 第七十五轮：总里程多了一条**真正可用**的路（ISensor ODOMETER = 1050368）。
        // 两条都列出来，才能一眼看出是哪一条能读、哪一条读不到。
        val odoSensor = runCatching { AdaptapiSensors.odometerKm() }.getOrDefault(-1)
        lines += "总里程 ISensor：${if (odoSensor > 0) "$odoSensor km" else "读不到"}"
        lines += "续航 ISensor：${runCatching { AdaptapiSensors.rangeKm() }.getOrDefault(-1).let { if (it > 0) "$it km" else "读不到" }}"
        // 第六十四轮：油量这一行把**原始值 + 油箱容量**一起报出来 ——
        // 「油量没拿到」到底是传感器没推、还是容量没读到，只有这两个数能分清。
        val fuelPct = runCatching { AdaptapiSensors.fuelPercent() }.getOrDefault(-1)
        val fuelRaw = runCatching { AdaptapiSensors.lastFuelRaw() }.getOrDefault(Float.NaN)
        val fuelCap = runCatching { AdaptapiSensors.fuelCapacityValue() }.getOrDefault(0f)
        lines += "油量 ISensor：${if (fuelPct >= 0) "$fuelPct%" else "读不到"}" +
            "（原始值 ${if (fuelRaw.isNaN()) "无" else fuelRaw}，油箱容量 ${if (fuelCap > 0f) fuelCap else "读不到"}）"
        lines += "胎压 TPMS：${runCatching { AdaptapiTpms.tirePressures() }.getOrNull()?.let { a ->
            a.joinToString(",") { if (it.isNaN()) "-" else String.format(java.util.Locale.US, "%.2f", it) }
        } ?: "读不到"}"

        // —— 行程 / 油耗（HEV/PHEV 才有）——
        val trip = TripDataReader.stats()
        lines += "行程 ITripData：${if (TripDataReader.isAvailable()) "可用" else "不可用（${TripDataReader.lastError() ?: "无 getHevManager"}）"}"
        // 第三十七轮：平均油耗与本行程油耗**分开报**。
        // 之前只报「平均油耗」一个口径，而桌面卡片显示的是
        // `avgFuelConsumption ?: tripFuelConsumption` 的兜底值 —— 两者对不上，
        // 诊断快照里就会出现「平均油耗：读不到」但日志里明明有值的矛盾。
        //
        // 第七十五轮：**单位也标对了**。
        // `getAvgFuelConsumption()` 是 L/100km；`getTripFuelConsumption()` 是 **L**（总升数）。
        // 之前这行把行程油耗也打成「L/100km」，属于单位标错。
        lines += "平均油耗：${trip.avgFuelConsumption?.let { String.format(java.util.Locale.US, "%.2f L/100km", it) } ?: "读不到"}"
        lines += "本行程油耗：${trip.tripFuelConsumption?.let { String.format(java.util.Locale.US, "%.2f L", it) } ?: "读不到"}"
        // 兜底用的平均油耗（由行程油耗反解，单位同样是 L/100km）
        lines += "平均油耗（行程反解）：${trip.avgFuelConsumptionFromTrip?.let { String.format(java.util.Locale.US, "%.2f L/100km", it) } ?: "读不到"}"
        lines += "行程里程/时长：${trip.tripKm?.let { String.format(java.util.Locale.US, "%.1f km", it) } ?: "--"} / ${trip.tripDurationMs?.let { "${it / 60000.0} 分钟" } ?: "--"}"
        // 行程1（总行程）是读 VHAL 原始属性，跟 ITripData 不是一条路；
        // 单独报类型与各通道结果，避免「UI 显示 -- 但不知道卡在哪」。
        lines += "行程1 信号：${TripSignals.probe()}"

        // 电瓶电压候选通道 + OBD2 + Android 电源/内核节点 + 扩展传感器自检
        runCatching { BatteryVoltageProbe.diagnosticLines(ctx) }
            .onSuccess { lines += it }
            .onFailure { lines += "电瓶电压探测异常：${it.javaClass.simpleName}: ${it.message}" }

        val text = lines.joinToString("\n")
        Logx.i(LogTags.SIGNAL, "车辆信号自检", "report" to text.replace("\n", " | "))
        return text
    }

    private fun describeWindows(flags: BooleanArray?): String = when {
        flags == null -> "读不到"
        else -> flags.joinToString(",") { if (it) "开" else "关" }
    }

    /**
     * 逐项描述一组可空布尔。
     *
     * @param openWhenTrue true 表示「true = 开」（车窗）；false 表示「true = 关」（车门）
     */
    private fun describeEach(flags: List<Boolean?>?, openWhenTrue: Boolean): String = when {
        flags == null -> "读不到"
        else -> flags.joinToString(",") { c ->
            when {
                c == null -> "?"
                else -> if (c == openWhenTrue) "开" else "关"
            }
        }
    }

    private fun describeDoors(flags: List<Boolean?>?): String = when {
        flags == null -> "读不到"
        else -> flags.joinToString(",") { c -> c?.let { if (it) "关" else "开" } ?: "?" }
    }

    private val resyncRunnable = Runnable { resync() }

    private fun scheduleResync() {
        main.removeCallbacks(resyncRunnable)
        main.postDelayed(resyncRunnable, HvacLogic.HOLD_MS + 250L)
    }

    /** 从车端全量读回，修正任何本地偏差（含其他端改了空调的情况）。 */
    fun resync() {
        if (!initialized) return
        val channel = runCatching { gateway.id }.getOrDefault("?")
        val snapshot = try {
            gateway.readAll()
        } catch (t: Throwable) {
            Logx.w(LogTags.HVAC, "回读全量失败", t, "channel" to channel)
            emptyMap()
        }
        var changed = logic.applySnapshot(snapshot)
        // 双区项按区域单独读回，避免副驾温度/座椅被主驾值覆盖。
        // 第七十四轮：**座椅通风不在这个列表里** ——
        // 厂商的座椅通风是单座信号 `PaSvcSts`，按左右舵决定哪个 zone 有效
        // （`zone == 4 && isSteeringwheelRight() || zone == 1 && !isSteeringwheelRight()`，
        // `CarFunctionValueImpl.java:2037-2044`）。dcy11 是左舵车，
        // 副驾（zone 4）读回来恒 0 —— 回读它只会把「副驾通风没有值」
        // 渲染成「副驾通风已关」。
        for (func in listOf(HvacIds.TEMP, HvacIds.SEAT_HEAT)) {
            val value = try {
                gateway.readValue(func, HvacIds.ZONE_PASSENGER)
            } catch (t: Throwable) {
                Logx.d(LogTags.HVAC, "回读分区属性失败", "func" to VehicleLog.hex(func), "channel" to channel)
                null
            } ?: continue
            if (logic.applyZone(func, HvacIds.ZONE_PASSENGER, value)) changed = true
        }
        if (changed) notifyChanged()
        // 排障场景：写入失败后的「回读回滚」靠这里完成，
        // 所以要能看到这次回读到底有没有把状态拉回车机的真值。
        Logx.d(
            LogTags.HVAC,
            "回读对齐完成",
            "channel" to channel,
            "snapshotSize" to snapshot.size,
            "changed" to changed,
        )
        if (rollbackPending) {
            rollbackPending = false
            // 回滚结果单独用 INFO 落盘：这是「UI 显示的和车机实际不一致」的关键证据。
            Logx.i(
                LogTags.HVAC,
                "回读回滚完成",
                "channel" to channel,
                "rolledBack" to changed,
                "state" to stateSummary(logic.state),
            )
        }
    }

    /**
     * 当前通道上的值变化监听者。
     *
     * 换通道时必须用它把旧通道的监听摘掉 —— 旧网关的监听者列表是长生命周期的
     * （CopyOnWriteArrayList），不摘就是泄漏，而且旧通道的回调还会继续触发刷新。
     */
    private var valueListener: ((Int, Int, Int) -> Unit)? = null

    private fun bind(gw: VehicleGateway) {
        val previous = if (::gateway.isInitialized) runCatching { gateway.id }.getOrDefault("?") else "无"
        if (::gateway.isInitialized) {
            // 排障场景：切通道后旧通道还在回调（重复刷新 / 内存泄漏）——摘监听要留痕。
            val old = gateway
            valueListener?.let { l ->
                runCatching { old.unregisterListener(l) }
                    .onFailure { Logx.w(LogTags.VEHICLE, "摘除旧通道监听失败", it, "from" to previous) }
                Logx.d(LogTags.VEHICLE, "摘除旧通道监听者", "from" to previous, "to" to gw.id)
            }
            old.on360State = null
        }
        gateway = gw
        resetSupportedDriveModesCache()
        // 排障场景：通道实现切换（AdaptAPI / AOSP Car / 模拟车）必须留痕——
        // 「车控点了没反应」时，第一件事就是确认当前到底跑在哪条通道上。
        Logx.i(LogTags.VEHICLE, "切换车控通道实现", "from" to previous, "to" to gw.id, "impl" to gw.displayName)
        gw.on360State = { on ->
            Logx.i(LogTags.CAM360, "360 状态通知", "on" to on, "channel" to gw.id)
            main.post { is360On = on; on360State?.invoke(on) }
        }
        logic = HvacLogic(
            clock = { SystemClock.elapsedRealtime() },
            write = { func, zone, value -> gw.setHvac(func, zone, value) },
            writeTempCelsius = { zone, celsius -> gw.setTemp(zone, celsius) },
            writeDefrost = { func, on -> gw.setDefrost(func, on) },
            // 写前从车端同步真值（每个 toggle 前的 sync*FromVehicle）
            readSync = { func, zone -> gw.readValue(func, zone) },
        )
        val listener: (Int, Int, Int) -> Unit = { func, zone, value ->
            main.post {
                // 车身状态变化：立刻刷新桌面（是事件驱动的 publishBodyState）
                if (func == AdaptapiBody.BCM_DOOR_POS) {
                    Logx.i(LogTags.SIGNAL, "车门位置回调", "zone" to zone, "value" to value)
                    onBodyStateChanged?.invoke()
                }
                if (logic.onRemote(func, zone, value)) notifyChanged()
            }
        }
        valueListener = listener
        gw.registerListener(listener)
    }

    private fun fallbackToMock() {
        val old = gateway.displayName
        val mock = MockVehicleGateway()
        bind(mock)
        isMockFallback = true
        sourceLabel = "$old 不可用，已回退模拟车辆"
        // 排障场景：回退模拟车 = 车控**不会**作用于实车，这是最关键的降级，必须落盘。
        Logx.w(LogTags.VEHICLE, "所有真车通道都失败，回退模拟车辆", "failed" to old, "mockFallback" to true)
        mock.connect { ok ->
            main.post {
                if (ok) {
                    sourceLabel = "模拟车辆（$old 无权限）"
                    Logx.w(LogTags.VEHICLE, "已切换到模拟车辆", "source" to sourceLabel)
                    notifyChanged()
                    main.postDelayed({ resync() }, 300L)
                    toast("未连上真车通道（$old），已切换到模拟车辆：车控不会作用于实车")
                }
            }
        }
    }

    private fun toast(message: String) {
        val ctx = appCtx ?: return
        runCatching {
            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun notifyChanged() {
        if (!initialized) return
        val snapshot = logic.state
        val prev = lastNotifiedState
        lastNotifiedState = snapshot
        if (prev != null && prev != snapshot) {
            // 排障场景：空调状态快照变化记一次。
            // 关键开关（电源/A-C/AUTO/风量/循环/除霜）变化用 INFO 落盘，
            // 其余（温度、座椅、吹风）用 DEBUG，避免高频刷盘。
            val keyChanged = prev.power != snapshot.power ||
                prev.ac != snapshot.ac ||
                prev.auto != snapshot.auto ||
                prev.fanLevel != snapshot.fanLevel ||
                prev.circulation != snapshot.circulation ||
                prev.defrostFront != snapshot.defrostFront ||
                prev.defrostRear != snapshot.defrostRear
            if (keyChanged) {
                Logx.i(LogTags.HVAC, "空调状态变化", "state" to stateSummary(snapshot))
            } else {
                Logx.d(LogTags.HVAC, "空调状态变化", "state" to stateSummary(snapshot))
            }
        }
        observers.forEach { it(snapshot) }
    }

    /** 空调状态快照的紧凑表示（方便真机日志里直接比对前后两条）。 */
    private fun stateSummary(s: HvacState): String = buildString {
        append("power=").append(s.power)
        append(" ac=").append(s.ac)
        append(" auto=").append(s.auto)
        append(" fan=").append(s.fanLevel)
        append(" fanAuto=").append(s.fanAuto)
        append(" circ=").append(s.circulation)
        append(" temp=").append(s.tempDriver).append('/').append(s.tempPassenger)
        append(" sync=").append(s.tempSynced)
        append(" defF=").append(s.defrostFront)
        append(" defR=").append(s.defrostRear)
        append(" blow=").append(s.blowing)
        append(" seatH=").append(s.seatHeatDriver).append('/').append(s.seatHeatPassenger)
        append(" seatV=").append(s.seatVentDriver).append('/').append(s.seatVentPassenger)
    }

    /** 视角下发后的回读校验间隔（是 700ms）。 */
    private const val VIEW_VERIFY_MS = 800L

    /** 已获取到动态驾驶模式列表后的刷新间隔（毫秒）。 */
    private const val SUPPORTED_MODES_REFRESH_MS = 15_000L

    /** 尚未获取到动态驾驶模式列表时的重试间隔（毫秒）。 */
    private const val SUPPORTED_MODES_RETRY_MS = 3_000L
}
