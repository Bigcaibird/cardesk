package com.cardesk.launcher.core.nav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import com.cardesk.launcher.core.AmapAreaInfo
import com.cardesk.launcher.core.AmapCitySource
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 高德「桌面导航引导」数据源。
 *
 * | 行为 |位置 |
 * |---|---|
 * | 收 `AUTONAVI_STANDARD_BROADCAST_SEND` | |
 * | 导航状态 | |
 * | 车道线 | |
 * | 引导数据 | |
 * | 12 秒没有新数据就收起卡片 | |
 * | 主动向高德索要数据 | |
 *
 * ## 与唯一差异
 *
 * `requestGuideData` 里**发了两次**广播（先 `sendBroadcastAsUser`，再无条件
 * `sendBroadcast`——那是反编译后能看出的重复调用，功能上只是多发一次。
 * 我们只发一次（优先 `sendBroadcastAsUser`），不改变高德侧看到的内容。
 */
class AmapDesktopGuide(context: Context, private val listener: Listener) {

    /** 一条导航引导数据（`AmapDesktopGuide.Guide`）。 */
    data class Guide(
        /** 转向图标编码。 */
        val icon: Int,
        /** 下一段还有多远（米）。 */
        val segmentMeters: Int,
        /** 当前道路名。 */
        val currentRoad: String,
        /** 下一条道路名。 */
        val nextRoad: String,
        /** 全程剩余时间（秒）。 */
        val remainSeconds: Int,
        /** 全程剩余距离（米）。 */
        val remainMeters: Int,
        /** 原始车道线数据（`EXTRA_DRIVE_WAY`），可能为空。 */
        val lanes: String,
    )

    /**
     * 巡航卡数据（不是导航）。
     *
     * @param road 当前道路名（来自最近一次有效引导帧；可能为空）
     * @param lanes 最近一次车道线原文（可能为空）
     * @param icon 最近一次转向图标原始编码（0 = 未知）
     * @param lights 多方向红绿灯（左/直/右，可能为空）
     */
    data class Cruise(
        val road: String?,
        val lanes: String?,
        val icon: Int,
        val lights: List<AmapTrafficLight.DirectionLight>,
    )

    /** 数据回调。 */
    interface Listener {
        /** 有一条新的引导数据。 */
        fun onGuide(guide: Guide)

        /** 收到（可能不带引导数据的）车道线数据。 */
        fun onLanes(raw: String)

        /**
         * 收到一条红绿灯数据（**最近路口**）。
         *
         * null = 这次没有有效信号（协议不匹配 / 字段不全 / 巡航数组多方向无法取舍）。
         */
        fun onTrafficLight(signal: AmapTrafficLight.Signal?)

        /**
         * 巡航态数据更新（巡航红绿灯帧 / 车道线 / 道路名）。
         *
         * 与 [onGuide] 的区别：巡航不是导航，没有分段距离和 ETA，
         * 但要在首页显示「当前道路 + 车道线 + 多方向红绿灯」。
         */
        fun onCruise() {}

        /** 导航结束 / 超时，卡片要收起。 */
        fun onStopped()

        /**
         * 高德广播了当前城市。
         *
         * 天气链路在系统定位拿不到位置时靠这个城市换算经纬度（见 `core/AmapCitySource`），
         * 所以城市一变就该重跑一轮天气。
         */
        fun onCityChanged(city: String)

        /**
         * 高德把自己的日夜状态广播出来了（`10019` + `EXTRA_STATE` 37 白天 / 38 黑夜）。
         *
         * 与导航状态**共用** `10019` 这条通道，所以必须在这里分开认：
         * 以前桌面把 `37`/`38` 当成「导航状态」丢掉了，
         * 于是「跟随高德」的桌面永远读不到高德的日夜。
         */
        fun onDayNight(nightUi: Boolean) {}
    }

    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val main = Handler(Looper.getMainLooper())

    private var registered = false
    private var navigating = false
    private var lastGuideAt = 0L

    /** 最近一次的车道线原文（引导数据里没带车道线时用它兜底）。 */
    private var lastLanes: String? = null

    /**
     * 最近一条红绿灯信号（**最近路口**）。
     *
     * 官方协议（`KEY_TYPE=60073`）与修改版巡航协议（`NAVITOOL_CRUISE_TRAFFIC_LIGHTS`）
     * 各存一份 —— 巡航那份的枚举**已验证**，优先用它。
     */
    private var lightStandard: AmapTrafficLight.Signal? = null
    private var lightCruise: AmapTrafficLight.Signal? = null

    /** 两条信号各自的到达时刻（单调时钟，毫秒）。 */
    private var lightStandardAt = 0L
    private var lightCruiseAt = 0L

    /**
     * 两条信号各自的读秒显示状态机（第八十六轮）。
     *
     * 为什么不能直接拿「原始值 − 本机经过的秒数」显示 ——
     * 高德**不是每秒都刷**这个字段（真车上帧间隔约 2 秒），
     * 原始值没变时每次重新锚回原始值，等于**把已经走掉的秒数又加回去**，
     * 显示就变成 `3 → 2 → 3 → 2` 的锯齿（真车实测到的现象）。
     * 状态机保证**同一灯态里读秒只减不增**，详见 [TrafficCountdown]。
     */
    private val standardCountdown = TrafficCountdown()
    private val cruiseCountdown = TrafficCountdown()

    /**
     * 最近一次引导数据的转向图标。
     *
     * 巡航协议一次会带上**同一个路口的多个方向**，
     * 我们用它挑出「我们正要走的那条方向」—— 挑不出就不画（不猜）。
     */
    private var lastGuideIcon = 0

    /** 最近一次 60021 广播过来的道路名（只在变化时打日志）。 */
    private var lastCurRoadLogged: String? = null

    /** 最近一次有效引导帧里的**当前道路名**（巡航卡展示用）。 */
    private var lastRoadName: String? = null

    /** 巡航态多方向红绿灯（左/直/右各一枚）与到达时刻。 */
    private var cruiseLights: List<AmapTrafficLight.DirectionLight> = emptyList()
    private var cruiseAt = 0L

    /** 最近一次收到的「高德导航状态」原始值（8/10=导航，其它=空闲/巡航）。 */
    private var lastState: Int? = null
    private val probeLogAt = HashMap<Int, Long>()

    /** 最近一次「巡航态引导帧」到达时刻（单调时钟）。 */
    private var cruiseGuideAt = 0L

    /**
     * 官方协议（60073）按方向累积的红绿灯。
     *
     * 官方协议**一帧只带一个方向**，巡航时要显示多个方向就得按 `dir` 累积；
     * 每条各自按 [TRAFFIC_LIGHT_TTL_MS] 过期（key = 官方 dir：1 左 / 4 直 / 2 右）。
     */
    private val standardByDir = HashMap<Int, Pair<AmapTrafficLight.DirectionLight, Long>>()

    /**
     * 上一次记过 INFO 的「导航状态」值。
     *
     * 高德**空闲时也会每 10 秒推一次状态**（实测 `state=40`），
     * 每次都记 INFO 会把车机日志刷爆（是打到 logcat，不落盘）。
     * 这里只在**状态变化**时记 INFO，重复的降 DEBUG。
     */
    private var lastLoggedState: Int? = null

    /**
     * 上一次记过 INFO 的「无效引导」指纹（`keyType|icon|seg`）+ 时间。
     *
     * 高德空闲时**每秒**推一帧引导（`icon=-1 seg=-1`），实测 35 分钟就能刷出 1600+ 行。
     * 把它打进 logcat（不落盘），我们 `Logx.i` 是**落盘**的，直接照抄会把车机存储吃满。
     * 所以：指纹变了（或隔了 30 秒）记 INFO，重复的降 DEBUG。
     */
    private var lastInvalidKey: String? = null
    private var lastInvalidAt = 0L

    /** 上一次记过 INFO 的「有效引导」时间（心跳节流）。 */
    private var lastValidAt = 0L

    private val staleCheck = Runnable {
        if (!navigating) return@Runnable
        if (System.currentTimeMillis() - lastGuideAt < STALE_MS) return@Runnable
        Logx.i(LogTags.NAV_UI, "导航引导超时收起", "staleMs" to STALE_MS)
        stopGuide()
    }

    /** 启动 10 秒后再问一次高德的日夜（高德刚起来时可能还没准备好回）。 */
    private val dayNightQuery = Runnable { requestDayNightMode() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handle(intent)
        }
    }

    // ------------------------------------------------------------------ 生命周期

    /** 注册广播接收器并主动索要一次数据。 */
    fun start() {
        if (registered) return
        val filter = IntentFilter(ACTION_SEND)
        // 修改版（YH）的巡航红绿灯是另一个 action，加进同一个过滤器，
        // 复用同一个接收器（不用再注册一个）。
        filter.addAction(AmapTrafficLight.ACTION_CRUISE)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                // 用字面量 2 = RECEIVER_EXPORTED（高德是别的应用，必须 EXPORTED）
                app.registerReceiver(receiver, filter, 2)
            } else {
                app.registerReceiver(receiver, filter)
            }
        }.onFailure {
            Logx.w(LogTags.NAV_UI, "注册高德导航广播失败", it)
        }.isSuccess
        registered = ok
        AmapGuideStats.onRegistered(ok)
        Logx.i(LogTags.NAV_UI, "启动导航引导数据源", "registered" to ok, "action" to ACTION_SEND)
        if (ok) {
            requestGuideData()
            // 高德现在是白天还是黑夜，桌面上车时并不知道（高德不保证主动广播）。
            // 问一次（`13030`），高德会回 `10019` + `EXTRA_STATE=37/38`。
            // 对标 App 也是启动问一次、10 秒后再问一次，这里照抄。
            requestDayNightMode()
            main.removeCallbacks(dayNightQuery)
            main.postDelayed(dayNightQuery, DAY_NIGHT_QUERY_DELAY_MS)
        }
    }

    /** 注销广播接收器。 */
    fun stop() {
        main.removeCallbacks(staleCheck)
        main.removeCallbacks(dayNightQuery)
        if (registered) {
            runCatching { app.unregisterReceiver(receiver) }
                .onFailure { Logx.w(LogTags.NAV_UI, "注销高德导航广播失败", it) }
        }
        registered = false
        AmapGuideStats.onRegistered(false)
        navigating = false
        lastLanes = null
        lastRoadName = null
        cruiseLights = emptyList()
        cruiseAt = 0L
        cruiseGuideAt = 0L
        standardByDir.clear()
        lightStandard = null
        lightCruise = null
        lightStandardAt = 0L
        lightCruiseAt = 0L
        lastGuideIcon = 0
        lastCurRoadLogged = null
        Logx.i(LogTags.NAV_UI, "停止导航引导数据源")
    }

    // ------------------------------------------------------------------ 广播处理

    private fun handle(intent: Intent?) {
        if (intent == null) return
        // 修改版（YH）的巡航红绿灯是**另一个 action**，
        // 与引导数据分开处理（它带的是 JSON，不是 extras）。
        if (AmapTrafficLight.ACTION_CRUISE == intent.action) {
            handleCruiseTrafficLight(intent)
            return
        }
        if (ACTION_SEND != intent.action) return
        val keyType = intent.getIntExtra(EXTRA_KEY_TYPE, -1)
        AmapGuideStats.onSendFrame(keyType)
        when (val type = keyType) {
            KEY_STATE -> handleState(intent.getIntExtra(EXTRA_STATE, -1))
            KEY_DRIVE_WAY, KEY_DRIVE_WAY_YH_A, KEY_DRIVE_WAY_YH_B -> handleLanes(intent.getStringExtra(EXTRA_DRIVE_WAY))
            KEY_GUIDE, KEY_GUIDE_EXT, KEY_GUIDE_YH -> handleGuide(intent, type)
            // 红绿灯（官方标准协议）：同一个 action，靠 `KEY_TYPE` 区分。
            KEY_TRAFFIC_LIGHT -> handleStandardTrafficLight(intent)
            // 区域信息：高德把自己的当前城市广播出来（`10077`）。
            //
            // 高德车机版自己就用这条做城市兜底
            // 我们收下来存进 [AmapCitySource]，
            // 天气链路在系统定位拿不到位置时用它换算经纬度。
            //
            // 10077 是另一种回包形态（多带区县与国家），同样带城市名，两个都收。
            KEY_AREA_INFO, KEY_AREA_INFO_ALT -> handleAreaInfo(intent)
            // 60021：高德单独播的「当前道路名」（巡航时既没有引导距离也没有路线剩余）。
            KEY_CUR_ROAD -> handleCurRoad(intent.getStringExtra(EXTRA_CUR_ROAD))
            else -> {
                Logx.d(LogTags.NAV_UI, "忽略高德广播", "keyType" to type)
                // 诊断（临时）：60021/13011 等未处理类型把 extra 键打出来，定位真实协议字段。
                if (type == 60021 || type == 13011) {
                    val now = SystemClock.elapsedRealtime()
                    val last = probeLogAt[type] ?: 0L
                    if (now - last >= 10_000L) {
                        probeLogAt[type] = now
                        val keys = intent.extras?.keySet()?.sorted()?.joinToString(",").orEmpty()
                        val preview = intent.extras?.let { b ->
                            b.keySet().sorted().take(8).joinToString(",") { k ->
                                "$k=" + when (val v = b.get(k)) {
                                    is IntArray -> v.joinToString("/")
                                    is ByteArray -> "bytes(${v.size})"
                                    else -> v?.toString().orEmpty()
                                }
                            }
                        }.orEmpty()
                        Logx.i(LogTags.NAV_UI, "未处理广播内容", "keyType" to type, "keys" to keys, "preview" to preview)
                    }
                }
            }
        }
    }

    /**
     * 高德的区域信息广播（`10077`）。
     *
     * 带 `EXTRA_PROVICE`（省）、`EXTRA_CITY`（市）、`EXTRA_AREA_NAME`/`EXTRA_DISTRICT`（区）。
     */
    private fun handleAreaInfo(intent: Intent) {
        val area = AmapCitySource.areaFromExtras(intent.extras)
        val city = AmapAreaInfo.pickCity(area)
        if (city.isNullOrBlank()) {
            Logx.d(LogTags.NAV_UI, "高德区域广播没有城市名", "keyType" to intent.getIntExtra(EXTRA_KEY_TYPE, -1))
            return
        }
        // 写进内存 + 落盘（高德只在收到车机区域信息时广播一次，错过就没了）
        AmapCitySource.recordArea(area)
        // 区县（第三三〇轮）：以前这行日志只打 city/province/areaCode，
        // 排障时看不出「广播里到底有没有区县」，所以单独打出来。
        val district = AmapAreaInfo.pickDistrict(area)
        Logx.i(
            LogTags.NAV_UI,
            "收到高德区域信息",
            "city" to city,
            "district" to (district ?: ""),
            "province" to (area?.province ?: ""),
            "areaCode" to (area?.areaCode ?: ""),
            "keyType" to intent.getIntExtra(EXTRA_KEY_TYPE, -1),
        )
        // 城市变了 → 让天气链路重跑一轮（系统定位不可用时它就是我们的坐标来源）。
        listener.onCityChanged(city)
    }

    /**
     * 导航状态。
     *
     * - 8（导航中）/ 10（模拟导航）→ 开始索要数据
     * - 2 / 9 / 12 / 19 → 收起卡片
     */
    private fun handleState(state: Int) {
        // `10019` 是**共用通道**：37=白天 / 38=黑夜 与导航状态(8/10/2/9/12/19)挤在同一个
        // `EXTRA_STATE` 上。日夜必须先认出来，否则「跟随高德」拿到的永远是导航状态。
        val nightUi = AmapDayNight.nightFromAutoState(state)
        if (nightUi != null) {
            Logx.i(LogTags.THEME, "收到高德日夜状态", "night" to nightUi, "state" to state)
            listener.onDayNight(nightUi)
            return
        }
        lastState = state
        AmapGuideStats.onState(state)
        // 高德空闲时每 10 秒推一次同样的状态；只在**变化**时记 INFO，重复的降 DEBUG。
        // （是打进 logcat 不落盘；我们 Logx.i 落盘，照抄会把车机存储吃满。）
        if (lastLoggedState == state) {
            Logx.d(LogTags.NAV_UI, "高德导航状态（未变化）", "state" to state)
        } else {
            lastLoggedState = state
            Logx.i(LogTags.NAV_UI, "高德导航状态", "state" to state)
        }
        if (state == STATE_NAVIGATING || state == STATE_SIMULATING) {
            // 第 100 轮：导航标志由**引导帧内容**决定（见 handleGuide），
            // 这里只顺手向高德要一次详细数据，避免 start 早期没有帧。
            requestGuideData()
        } else if (state == STATE_IDLE_1 || state == STATE_IDLE_2 || state == STATE_IDLE_3 || state == STATE_IDLE_4) {
            stopGuide()
        }
    }

    /**
     * 车道线。
     *
     * 空串直接忽略（`TextUtils.isEmpty` 分支）。
     */
    private fun handleLanes(raw: String?) {
        if (raw.isNullOrEmpty()) {
            Logx.d(LogTags.NAV_UI, "车道线数据为空，忽略")
            return
        }
        Logx.i(
            LogTags.NAV_UI,
            "收到车道线数据",
            "len" to raw.length,
            "sample" to sample(raw),
        )
        lastLanes = raw
        listener.onLanes(raw)
    }

    /**
     * 引导数据。
     *
     * 无效（`icon <= 0` / 分段距离 < 0 / 当前与下一条道路名都空）就丢弃。
     */
    /**
     * 60021：高德车机版单独播的「当前道路名」。
     *
     * 巡航时引导帧可能只有 icon/道路/车道（没有路线剩余），
     * 这条广播可以补上更准确的当前道路名；它也算一次「巡航心跳」。
     */
    private fun handleCurRoad(road: String?) {
        val name = road?.trim().orEmpty()
        if (name.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        lastRoadName = name
        cruiseGuideAt = now
        if (navigating) return
        listener.onCruise()
        if (name != lastCurRoadLogged) {
            lastCurRoadLogged = name
            Logx.i(LogTags.NAV_UI, "收到巡航道路名", "road" to name)
        }
    }

    /**
     * 用引导帧里的 `TYPE` 判断出行模式（`0` 导航 / `1` 模拟导航 / `2` 巡航）。
     *
     * 为什么需要：高德 9.5 的红绿灯补丁对**巡航和导航**都会发
     * `NAVITOOL_CRUISE_TRAFFIC_LIGHTS`，广播本身不带模式，
     * 所以巡航卡/导航卡该显示哪张只能看这条 `TYPE`。
     *
     * 老版本高德不带 `TYPE` 时保持原判据（`ROUTE_REMAIN_*` 有无），不强行改。
     */
    private fun applyGuideMode(intent: Intent) {
        if (!intent.hasExtra(EXTRA_GUIDE_MODE)) return
        val mode = intent.getIntExtra(EXTRA_GUIDE_MODE, -1)
        val cruise = mode == GUIDE_MODE_CRUISE
        if (cruise && navigating) {
            navigating = false
            Logx.i(LogTags.NAV_UI, "高德进入巡航态", "mode" to mode)
            listener.onCruise()
        } else if (!cruise && (mode == GUIDE_MODE_NAV || mode == GUIDE_MODE_NAV_SIM) && !navigating) {
            navigating = true
            Logx.i(LogTags.NAV_UI, "高德进入导航态", "mode" to mode)
        }
    }

    private fun handleGuide(intent: Intent, type: Int) {
        applyGuideMode(intent)
        // 巡航红绿灯：本车高德不一定另发 `NAVITOOL_CRUISE_TRAFFIC_LIGHTS`，
        // 有时把灯态塞在每秒一帧的引导广播里（实测 12205/10001 常无效但 extras 有东西）。
        // 只要 extras 里同时有灯态和读秒字段，就按官方 60073 的口径解析一次。
        maybeStandardLight(intent, type)
        val guide = Guide(
            icon = intent.getIntExtra(EXTRA_ICON, -1),
            segmentMeters = intent.getIntExtra(EXTRA_SEG_REMAIN_DIS, -1),
            currentRoad = intent.getStringExtra(EXTRA_CUR_ROAD_NAME).orEmpty(),
            nextRoad = intent.getStringExtra(EXTRA_NEXT_ROAD_NAME).orEmpty(),
            remainSeconds = intent.getIntExtra(EXTRA_ROUTE_REMAIN_TIME, 0),
            remainMeters = intent.getIntExtra(EXTRA_ROUTE_REMAIN_DIS, 0),
            lanes = intent.getStringExtra(EXTRA_DRIVE_WAY).orEmpty(),
        )
        if (!NavGuideText.isValidGuide(guide.icon, guide.segmentMeters, guide.currentRoad, guide.nextRoad)) {
            // 高德空闲时**每秒**推一帧无效引导（icon=-1 seg=-1），
            // 每次都记 INFO 会把落盘日志刷爆（实测 35 分钟 1600+ 行）。
            // 指纹变了 / 隔了 30 秒才记 INFO，重复的降 DEBUG。
            val key = "$type|${guide.icon}|${guide.segmentMeters}"
            val now = System.currentTimeMillis()
            if (key != lastInvalidKey || now - lastInvalidAt > INVALID_LOG_WINDOW_MS) {
                lastInvalidKey = key
                lastInvalidAt = now
                val keys = intent.extras?.keySet()?.sorted()?.joinToString(",").orEmpty()
                Logx.i(
                    LogTags.NAV_UI,
                    "丢弃无效的导航引导数据",
                    "keyType" to type,
                    "icon" to guide.icon,
                    "seg" to guide.segmentMeters,
                    "keys" to keys,
                )
            } else {
                Logx.d(
                    LogTags.NAV_UI,
                    "丢弃无效的导航引导数据（重复）",
                    "keyType" to type,
                    "icon" to guide.icon,
                    "seg" to guide.segmentMeters,
                )
            }
            return
        }
        // 第 100 轮修正：**不再用 KEY_STATE 枚举猜导航/巡航**。
        // 本车高德版本导航时不会发 8/10（实测全是 13–16、40、50、51…），
        // 只靠 state 会把导航帧判成巡航帧，导致「导航时过一会儿变成巡航卡」。
        // 改用引导帧内容：只有导航帧才带路线级剩余里程 / 时间（ROUTE_REMAIN_*），
        // 巡航帧只有「到下一路口的距离」（SEG_REMAIN_DIS）和当前道路。
        val navFrame = guide.remainMeters > 0 || guide.remainSeconds > 0
        if (!navFrame) {
            // 导航刚有帧时，高德偶尔会夹一帧没有路线剩余信息的补充帧；
            // 5 秒内不让它把导航卡降级，超过 5 秒说明导航确实结束了，先收掉导航卡。
            val nowMs = System.currentTimeMillis()
            if (navigating && nowMs - lastGuideAt < STALE_MS) {
                Logx.d(
                    LogTags.NAV_UI,
                    "导航中收到无路线剩余的引导帧，忽略",
                    "keyType" to type,
                    "icon" to guide.icon,
                    "seg" to guide.segmentMeters,
                )
                return
            }
            if (navigating) stopGuide()
            val cruiseRoad = guide.currentRoad.ifBlank { guide.nextRoad }
            if (cruiseRoad.isNotBlank()) lastRoadName = cruiseRoad
            if (guide.lanes.isNotEmpty()) lastLanes = guide.lanes
            if (guide.icon > 0) lastGuideIcon = guide.icon
            cruiseGuideAt = SystemClock.elapsedRealtime()
            Logx.d(
                LogTags.NAV_UI,
                "收到巡航引导数据",
                "icon" to guide.icon,
                "road" to cruiseRoad,
                "lanesLen" to guide.lanes.length,
                "seg" to guide.segmentMeters,
                "remainM" to guide.remainMeters,
                "remainS" to guide.remainSeconds,
            )
            listener.onCruise()
            return
        }
        navigating = true
        lastGuideAt = System.currentTimeMillis()
        // 巡航卡展示「当前道路」：优先当前道路，其次下一条路（转弯进入的路）。
        val roadName = guide.currentRoad.ifBlank { guide.nextRoad }
        if (roadName.isNotBlank()) lastRoadName = roadName
        // 记下转向图标 —— 巡航协议一次带多个方向时，用它挑出我们该看的那条。
        if (guide.icon > 0) lastGuideIcon = guide.icon
        main.removeCallbacks(staleCheck)
        main.postDelayed(staleCheck, STALE_MS)
        if (guide.lanes.isNotEmpty()) lastLanes = guide.lanes
        // 导航中每秒一帧，INFO 按心跳节流（每 10 秒一条），中间的降 DEBUG。
        val now = System.currentTimeMillis()
        val fields = arrayOf(
            "keyType" to type,
            "icon" to guide.icon,
            "seg" to guide.segmentMeters,
            "remainM" to guide.remainMeters,
            "remainS" to guide.remainSeconds,
            "road" to guide.nextRoad.ifEmpty { guide.currentRoad },
            "lanesLen" to guide.lanes.length,
        )
        if (now - lastValidAt >= VALID_HEARTBEAT_MS) {
            lastValidAt = now
            Logx.i(LogTags.NAV_UI, "收到导航引导数据", *fields)
        } else {
            Logx.d(LogTags.NAV_UI, "收到导航引导数据（心跳内）", *fields)
        }
        listener.onGuide(guide)
    }

    /**
     * 官方标准协议的红绿灯帧（`KEY_TYPE = 60073`）。
     *
     * 只取**数值型** extra —— 字符串 / 布尔一律当没有
     * （协议里这些字段本来就是数值，混进字符串说明不是这一类广播）。
     */
    /**
     * 从任意引导帧里尝试提取红绿灯（官方 60073 口径的 extras）。
     *
     * 只认「灯态 + 至少一个读秒字段」都在的情况，避免把无关帧里的 `dir` 当灯态。
     */
    private fun maybeStandardLight(intent: Intent, type: Int) {
        val extras = intent.extras ?: return
        if (extras.get(AmapTrafficLight.EXTRA_STATUS) !is Number) return
        val hasCountdown = extras.get(AmapTrafficLight.EXTRA_RED_COUNTDOWN) is Number ||
            extras.get(AmapTrafficLight.EXTRA_GREEN_LAST_SECOND) is Number
        if (!hasCountdown) return
        val map = numericExtras(extras)
        // 引导帧的 KEY_TYPE 不是 60073，解析器只认 60073；这里替换成灯态帧的 keyType，
        // 其余字段保持原样（dir/status/读秒）。
        map[AmapTrafficLight.EXTRA_KEY_TYPE] = AmapTrafficLight.KEY_TYPE_TRAFFIC_LIGHT
        val signal = AmapTrafficLight.standard(map)
        if (signal == null) {
            Logx.d(LogTags.NAV_UI, "引导帧里带灯态字段但解析失败", "keyType" to type)
            return
        }
        Logx.d(LogTags.NAV_UI, "引导帧里发现灯态字段", "keyType" to type)
        applyStandardSignal(signal, map, "引导帧($type)")
    }

    private fun handleStandardTrafficLight(intent: Intent) {
        AmapGuideStats.onLightFrame()
        val extras = intent.extras ?: return
        // AMap Companion 风格扩展：同一帧带 lightsData（多方向数组）或 clearLights（清空）。
        val clear = extras.getBoolean(AmapTrafficLight.EXTRA_CLEAR_LIGHTS, false) ||
            extras.getBoolean(AmapTrafficLight.EXTRA_CLEAR_LIGHTS_ALT, false)
        if (clear) {
            cruiseLights = emptyList()
            cruiseAt = 0L
            lightStandard = null
            lightStandardAt = 0L
            standardByDir.clear()
            Logx.i(LogTags.NAV_UI, "高德清空巡航红绿灯")
            listener.onCruise()
            return
        }
        val lightsData = extras.getString(AmapTrafficLight.EXTRA_LIGHTS_DATA)
        val multi = AmapTrafficLight.standardArray(lightsData)
        if (multi.isNotEmpty()) {
            cruiseLights = multi
            cruiseAt = SystemClock.elapsedRealtime()
            AmapGuideStats.onLightFrame()
            Logx.i(
                LogTags.NAV_UI,
                "收到巡航多方向红绿灯（lightsData）",
                "count" to multi.size,
                "dirs" to multi.joinToString(",") { it.direction.toString() },
            )
            listener.onCruise()
            return
        }
        val map = numericExtras(extras)
        val signal = AmapTrafficLight.standard(map)
        if (signal == null) {
            Logx.d(LogTags.NAV_UI, "红绿灯帧解析失败（官方协议）")
            return
        }
        applyStandardSignal(signal, map, "官方协议")
    }

    private fun numericExtras(extras: android.os.Bundle): HashMap<String, Any?> {
        val map = HashMap<String, Any?>(AmapTrafficLight.STANDARD_EXTRAS.size + 1)
        for (key in AmapTrafficLight.STANDARD_EXTRAS) {
            val v = extras.get(key)
            if (v is Number) map[key] = v
        }
        return map
    }

    private fun applyStandardSignal(
        signal: AmapTrafficLight.Signal,
        map: Map<String, Any?>,
        source: String,
    ) {
        lightStandard = signal
        val now = SystemClock.elapsedRealtime()
        lightStandardAt = now
        // 断档超过 TTL → 判成「这一轮结束了」，重新起一轮读秒（不接着上一轮减）。
        if (now - standardCountdown.lastAnchorAt() >= TRAFFIC_LIGHT_TTL_MS) {
            standardCountdown.reset()
        }
        standardCountdown.accept(signal.lamp, signal.countdownSeconds, now)
        Logx.i(
            LogTags.NAV_UI,
            "收到红绿灯数据（$source）",
            "lamp" to signal.lamp,
            "countdown" to signal.countdownSeconds,
            "rawRed" to map[AmapTrafficLight.EXTRA_RED_COUNTDOWN],
            "rawGreen" to map[AmapTrafficLight.EXTRA_GREEN_LAST_SECOND],
            "rawStatus" to signal.rawStatus,
            "rawDir" to signal.rawDirection,
            "dir" to AmapTrafficLight.standardDirectionLabel(signal.rawDirection),
        )
        if (!navigating) {
            val cruiseDir = when (signal.rawDirection) {
                1 -> AmapTrafficLight.DIR_LEFT
                4 -> AmapTrafficLight.DIR_STRAIGHT
                2 -> AmapTrafficLight.DIR_RIGHT
                else -> null
            }
            if (cruiseDir != null) {
                standardByDir[signal.rawDirection!!] =
                    AmapTrafficLight.DirectionLight(
                        direction = cruiseDir,
                        lamp = signal.lamp,
                        countdownSeconds = signal.countdownSeconds,
                        rawStatus = signal.rawStatus,
                    ) to now
                listener.onCruise()
            }
        }
        listener.onTrafficLight(signal)
    }

    /**
     * 修改版（YH）巡航协议的红绿灯帧。
     *
     * JSON 在 extra `data` 里；一次可能带**同一个路口的多个方向**，
     * 靠当前转向方向挑出我们该看的那条（挑不出就不画，见 [AmapTrafficLight.cruise]）。
     */
    private fun handleCruiseTrafficLight(intent: Intent) {
        val json = intent.getStringExtra(AmapTrafficLight.EXTRA_CRUISE_DATA)
        AmapGuideStats.onCruiseFrame(json?.length ?: -1)
        if (json.isNullOrEmpty()) {
            Logx.d(LogTags.NAV_UI, "红绿灯巡航广播没有 data")
            return
        }
        // 多方向：巡航卡要并排展示（左/直/右），先整帧存下来。
        val multi = AmapTrafficLight.cruiseAll(json)
        if (multi.isNotEmpty()) {
            cruiseLights = multi
            cruiseAt = SystemClock.elapsedRealtime()
            AmapGuideStats.onLightFrame()
            Logx.i(
                LogTags.NAV_UI,
                "收到巡航多方向红绿灯",
                "count" to multi.size,
                "dirs" to multi.joinToString(",") { it.direction.toString() },
            )
            listener.onCruise()
        }
        val signal = AmapTrafficLight.cruise(json, preferredDirection())
        if (signal == null) {
            Logx.d(LogTags.NAV_UI, "红绿灯巡航帧解析失败", "len" to json.length)
            return
        }
        lightCruise = signal
        val now = SystemClock.elapsedRealtime()
        lightCruiseAt = now
        if (now - cruiseCountdown.lastAnchorAt() >= TRAFFIC_LIGHT_TTL_MS) {
            cruiseCountdown.reset()
        }
        cruiseCountdown.accept(signal.lamp, signal.countdownSeconds, now)
        Logx.i(
            LogTags.NAV_UI,
            "收到红绿灯数据（巡航协议）",
            "lamp" to signal.lamp,
            "countdown" to signal.countdownSeconds,
            "rawStatus" to signal.rawStatus,
            "rawDir" to signal.rawDirection,
        )
        listener.onTrafficLight(signal)
    }

    /**
     * 当前导航转向 → 巡航协议的方向码。
     *
     * 巡航方向 `1` 左 / `2` 直 / `3` 右（YH 包里已验证），
     * 与我们自己的转向图标分类一一对应（掉头没有对应方向 → null）。
     */
    private fun preferredDirection(): Int? = when (NavGuideText.guideIcon(lastGuideIcon)) {
        NavGuideText.GuideIcon.LEFT -> AmapTrafficLight.DIR_LEFT
        NavGuideText.GuideIcon.STRAIGHT -> AmapTrafficLight.DIR_STRAIGHT
        NavGuideText.GuideIcon.RIGHT -> AmapTrafficLight.DIR_RIGHT
        NavGuideText.GuideIcon.UTURN -> null
    }

    /**
     * 当前有效的红绿灯信号（**最近路口**）；null = 没有可用信号。
     *
     * ## 有效期
     *
     * 高德实际多久推一帧还没实测（路口才有信号，间隔不固定），
     * 所以取一个保守的 [TRAFFIC_LIGHT_TTL_MS]：超过这个时长没收到新帧就当失效。
     *
     * ## 读秒怎么走
     *
     * 读秒按**本机单调时钟**往下减（不依赖两端墙钟一致）。
     * 减到 0 之后**不再显示数字**，但**不自动换灯态** ——
     * 「红灯读秒走完」不等于「变绿灯」，那是猜。
     */
    fun trafficLight(): AmapTrafficLight.Signal? {
        val now = SystemClock.elapsedRealtime()
        // 巡航那份的枚举已验证，优先。
        val cruise = lightCruise
        if (cruise != null && now - lightCruiseAt < TRAFFIC_LIGHT_TTL_MS) {
            val shown = cruiseCountdown.current(now)
            logShown(cruise, shown)
            return cruise.copy(countdownSeconds = shown)
        }
        val standard = lightStandard
        if (standard != null && now - lightStandardAt < TRAFFIC_LIGHT_TTL_MS) {
            val shown = standardCountdown.current(now)
            logShown(standard, shown)
            return standard.copy(countdownSeconds = shown)
        }
        return null
    }

    /**
     * 读秒的显示值（**DEBUG 级，不落盘**）。
     *
     * 真车上「绿灯读秒来回跳」这种问题，光看原始帧看不出来 ——
     * 得看**显示值**是不是单调递减。这行日志就是给逐秒核对用的。
     */
    private fun logShown(signal: AmapTrafficLight.Signal, shown: Int?) {
        Logx.d(
            LogTags.NAV_UI,
            "红绿灯读秒显示",
            "lamp" to signal.lamp,
            "raw" to signal.countdownSeconds,
            "shown" to shown,
        )
    }

    /** 收起卡片。 */
    private fun stopGuide() {
        main.removeCallbacks(staleCheck)
        if (!navigating) return
        navigating = false
        lastLanes = null
        lightStandard = null
        lightCruise = null
        lightStandardAt = 0L
        lightCruiseAt = 0L
        standardCountdown.reset()
        cruiseCountdown.reset()
        // 下一段导航的状态要重新记 INFO（状态值可能和上次一样）
        lastLoggedState = null
        Logx.i(LogTags.NAV_UI, "收起导航引导卡片")
        listener.onStopped()
    }

    // ------------------------------------------------------------------ 索要数据

    /**
     * 向高德索要引导数据。
     *
     * （`KEY_REQUEST_HUD`），收件人是高德自己的
     * `AmapAutoBroadcastReceiver`。
     */
    fun requestGuideData() {
        val targets = wakeTargets()
        Logx.i(LogTags.NAV_UI, "请求高德引导数据", "targets" to targets.joinToString(","))
        for (pkg in targets) {
            val intent = Intent(ACTION_RECV)
            intent.setPackage(pkg)
            intent.setClassName(pkg, AMAP_RECEIVER)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.putExtra(EXTRA_KEY_TYPE, KEY_REQUEST_HUD)
            val ok = runCatching { sendAsUser(intent) }
                .onFailure { Logx.w(LogTags.NAV_UI, "请求高德引导数据失败", it, "pkg" to pkg) }
                .isSuccess
            if (!ok) return
        }
    }

    /**
     * 把桌面的日夜状态推给高德（`10048` + `EXTRA_DAY_NIGHT_MODE`）。
     *
     * 高德收到后由 `nativeDayNightMode()` 切自己的地图主题，
     * 这样「桌面切了、地图也跟着切」。
     *
     * **只在桌面不是跟着高德走的时候才调**（见 `ui/LauncherView.kt` 的
     * `pushDayNightToAmap`）：跟随高德时桌面就是高德的状态，
     * 这时候回写等于把高德的「自动」锁死成固定白天/黑夜，
     * 高德以后自己就不切了，桌面也就永远停在旧值上。
     */
    fun sendDayNight(nightUi: Boolean) {
        val mode = AmapDayNight.dayNightModeFor(nightUi)
        val targets = wakeTargets()
        Logx.i(LogTags.THEME, "推送日夜状态给高德", "night" to nightUi, "mode" to mode, "targets" to targets.joinToString(","))
        for (pkg in targets) {
            val intent = Intent(ACTION_RECV)
            intent.setPackage(pkg)
            intent.setClassName(pkg, AMAP_RECEIVER)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.putExtra(AmapDayNight.KEY_TYPE, AmapDayNight.KEY_TYPE_SET_DAY_NIGHT)
            intent.putExtra(AmapDayNight.EXTRA_DAY_NIGHT_MODE, mode)
            val ok = runCatching { sendAsUser(intent) }
                .onFailure { Logx.w(LogTags.THEME, "推送日夜状态给高德失败", it, "pkg" to pkg) }
                .isSuccess
            if (!ok) return
        }
    }

    /**
     * 问高德当前是白天还是黑夜（`13030`）。
     *
     * 高德回一条 `10019` + `EXTRA_STATE=37/38`，走 [handle] 进来。
     * 开机时高德已经在夜间了、而我们还没收到过任何信号时，靠这一条把状态补齐。
     */
    fun requestDayNightMode() {
        val targets = wakeTargets()
        Logx.i(LogTags.THEME, "查询高德当前日夜", "targets" to targets.joinToString(","))
        for (pkg in targets) {
            val intent = Intent(ACTION_RECV)
            intent.setPackage(pkg)
            intent.setClassName(pkg, AMAP_RECEIVER)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.putExtra(AmapDayNight.KEY_TYPE, AmapDayNight.KEY_TYPE_QUERY_DAY_NIGHT)
            val ok = runCatching { sendAsUser(intent) }
                .onFailure { Logx.w(LogTags.THEME, "查询高德当前日夜失败", it, "pkg" to pkg) }
                .isSuccess
            if (!ok) return
        }
    }

    /**
     * 尽量用 `sendBroadcastAsUser` 发（车机多用户场景下高德在当前用户下）。
     *
     * 是反射调用，拿不到就退回普通 `sendBroadcast`。
     */
    private fun sendAsUser(intent: Intent): Boolean {
        val user = runCatching { Process.myUserHandle() }.getOrNull()
        if (user != null) {
            val sent = runCatching {
                Context::class.java
                    .getMethod("sendBroadcastAsUser", Intent::class.java, UserHandle::class.java)
                    .invoke(app, intent, user)
                true
            }.isSuccess
            if (sent) return true
        }
        app.sendBroadcast(intent)
        return true
    }

    /**
     * 要唤醒的高德包名。
     *
     * 逻辑：候选 = [高德主包, 高德 YH 包, 设置里配的额外高德包]；
     * 若画中画当前承载的应用是其中之一，就只唤醒它；否则唤醒第一个。
     */
    fun wakeTargets(): List<String> {
        val candidates = ArrayList<String>(3)
        addPackage(candidates, AMAP_PKG)
        addPackage(candidates, AMAP_PKG_EXTRA)
        addPackage(candidates, prefs.extraAmapPackage)
        if (candidates.size <= 1) return candidates
        for (p in listOf(prefs.pipApp, prefs.pip2App)) {
            if (p.isNotEmpty() && candidates.contains(p)) return listOf(p)
        }
        return listOf(candidates[0])
    }

    private fun addPackage(list: MutableList<String>, pkg: String?) {
        if (pkg == null) return
        val trimmed = pkg.trim()
        if (trimmed.isEmpty() || list.contains(trimmed)) return
        list.add(trimmed)
    }

    /** 最近一次的车道线原文（引导数据没带时用它兜底）。 */
    fun lastLanes(): String? = lastLanes

    /** 当前是否处于「导航中」。 */
    fun isNavigating(): Boolean = navigating

    /**
     * 当前巡航卡数据；null = 没有可展示的巡航信息（没收到巡航帧 / 超时）。
     *
     * 巡航帧只在高德巡航时发，TTL 比导航长一点（[CRUISE_TTL_MS]）；
     * 用车机单调钟，避免用户改系统时间后卡死。
     */
    fun cruise(): Cruise? {
        val now = SystemClock.elapsedRealtime()
        val guideFresh = cruiseGuideAt > 0L && now - cruiseGuideAt <= CRUISE_TTL_MS

        // 多方向来源 1：YH 巡航 JSON（一帧带全部方向）。
        val merged = LinkedHashMap<Int, AmapTrafficLight.DirectionLight>()
        if (cruiseAt > 0L && now - cruiseAt <= CRUISE_TTL_MS) {
            for (light in cruiseLights) {
                merged[light.direction ?: UNKNOWN_CRUISE_DIR] = light
            }
        }
        // 多方向来源 2：官方协议按 dir 累积（一帧一个方向，各自 TTL）。
        standardByDir.entries.removeAll { now - it.value.second > TRAFFIC_LIGHT_TTL_MS }
        for (pair in standardByDir.values) {
            val key = pair.first.direction ?: UNKNOWN_CRUISE_DIR
            if (!merged.containsKey(key)) merged[key] = pair.first
        }
        val lights = merged.values.sortedBy {
            when (it.direction) {
                AmapTrafficLight.DIR_UTURN -> 0
                AmapTrafficLight.DIR_LEFT -> 1
                AmapTrafficLight.DIR_STRAIGHT -> 2
                AmapTrafficLight.DIR_RIGHT -> 3
                else -> 4
            }
        }
        if (!guideFresh && lights.isEmpty()) return null
        return Cruise(
            road = lastRoadName,
            lanes = lastLanes,
            icon = lastGuideIcon,
            lights = lights,
        )
    }

    private fun sample(text: String): String {
        val flat = text.replace('\n', ' ')
        return if (flat.length <= 160) flat else flat.substring(0, 160) + "…"
    }

    companion object {
        /** 高德发出来的广播 action（`AmapDesktopGuide.ACTION_SEND`）。 */
        const val ACTION_SEND = AmapDayNight.ACTION_SEND

        /** 我们发给高德的 action（`AmapDesktopGuide.ACTION_RECV`）。 */
        const val ACTION_RECV = AmapDayNight.ACTION_RECV

        /** 高德广播接收组件（`AmapDesktopGuide.AMAP_RECEIVER`）。 */
        const val AMAP_RECEIVER = AmapDayNight.AMAP_RECEIVER

        /** 高德主包。 */
        const val AMAP_PKG = "com.autonavi.amapauto"

        /** 高德 YH 包。 */
        const val AMAP_PKG_EXTRA = "com.autonavi.amapautp.yh"

        /** 消息类型键（`AmapDesktopGuide.KEY_TYPE`）。 */
        const val EXTRA_KEY_TYPE = "KEY_TYPE"

        /** 导航状态键。 */
        const val EXTRA_STATE = "EXTRA_STATE"

        /**
         * 引导帧里的**出行模式**（`TYPE`）：`0` 导航 / `1` 模拟导航 / `2` 巡航。
         *
         * 高德官方的 `NAVITOOL_CRUISE_TRAFFIC_LIGHTS` 灯态广播**不区分模式**
         * （巡航、导航同一个回调都发），只能靠这个字段判断当前该显示导航卡还是巡航卡。
         */
        const val EXTRA_GUIDE_MODE = "TYPE"
        const val GUIDE_MODE_NAV = 0
        const val GUIDE_MODE_NAV_SIM = 1
        const val GUIDE_MODE_CRUISE = 2

        /** 车道线数据键（`AmapDesktopGuide.EXTRA_DRIVE_WAY`）。 */
        const val EXTRA_DRIVE_WAY = "EXTRA_DRIVE_WAY"

        /** 引导数据里的转向图标键。 */
        const val EXTRA_ICON = "ICON"

        /** 引导数据里的分段剩余距离键。 */
        const val EXTRA_SEG_REMAIN_DIS = "SEG_REMAIN_DIS"

        /** 引导数据里的当前道路名键。 */
        const val EXTRA_CUR_ROAD_NAME = "CUR_ROAD_NAME"

        /** 引导数据里的下一条道路名键。 */
        const val EXTRA_NEXT_ROAD_NAME = "NEXT_ROAD_NAME"

        /** 引导数据里的全程剩余时间键。 */
        const val EXTRA_ROUTE_REMAIN_TIME = "ROUTE_REMAIN_TIME"

        /** 引导数据里的全程剩余距离键。 */
        const val EXTRA_ROUTE_REMAIN_DIS = "ROUTE_REMAIN_DIS"

        /** 导航状态：导航中。 */
        const val STATE_NAVIGATING = 8

        /** 导航状态：模拟导航。 */
        const val STATE_SIMULATING = 10

        /** 导航状态：空闲（2）。 */
        const val STATE_IDLE_1 = 2

        /** 导航状态：空闲（9）。 */
        const val STATE_IDLE_2 = 9

        /** 导航状态：空闲（12）。 */
        const val STATE_IDLE_3 = 12

        /** 导航状态：空闲（19）。 */
        const val STATE_IDLE_4 = 19

        /** 引导数据（`AmapDesktopGuide.KEY_GUIDE`）。 */
        const val KEY_GUIDE = 10001

        /** 引导数据扩展（`AmapDesktopGuide.KEY_GUIDE_EXT`）。 */
        const val KEY_GUIDE_EXT = 10003

        /** 引导数据 YH 版（`AmapDesktopGuide.KEY_GUIDE_YH`）。 */
        const val KEY_GUIDE_YH = 12205

        /** 当前道路名（高德巡航/导航都会发，字段名按高德原样）。 */
        const val KEY_CUR_ROAD = 60021
        const val EXTRA_CUR_ROAD = "curRoadName"

        /**
         * 区域信息（高德把自己的当前城市广播出来）。
         *
         * 高德车机版用它做城市兜底，
         * 我们收下来给天气链路用（见 `core/AmapCitySource`）。
         */
        const val KEY_AREA_INFO = 10030

        /**
         * 区域信息（另一种回包形态，多带区县与国家）。
         *
         * 高德 的 `case 10077` → `new v5(intent)`，
         * 回包 带 `EXTRA_PROVICE` / `EXTRA_CITY` /
         * `EXTRA_DISTRICT` / `EXTRA_AREA_CODE` /。
         */
        const val KEY_AREA_INFO_ALT = 10077

        /** 导航状态（`AmapDesktopGuide.KEY_STATE`）。 */
        const val KEY_STATE = 10019

        /** 车道线（`AmapDesktopGuide.KEY_DRIVE_WAY`）。 */
        const val KEY_DRIVE_WAY = 13012

        /** 车道线 YH A（`AmapDesktopGuide.KEY_DRIVE_WAY_YH_A`）。 */
        const val KEY_DRIVE_WAY_YH_A = 13021

        /** 车道线 YH B（`AmapDesktopGuide.KEY_DRIVE_WAY_YH_B`）。 */
        const val KEY_DRIVE_WAY_YH_B = 13022

        /**
         * 红绿灯（官方标准协议，`AmapDesktopGuide.KEY_TRAFFIC_LIGHT`）。
         *
         * 与引导数据同一个 action，靠 `KEY_TYPE` 区分。
         */
        const val KEY_TRAFFIC_LIGHT = AmapTrafficLight.KEY_TYPE_TRAFFIC_LIGHT

        /**
         * 红绿灯信号的有效期（毫秒）。
         *
         * 高德实际多久推一帧还没实测（只有路口才有信号，间隔不固定），
         * 这里取一个保守值：超过 5 秒没收到新帧就当信号失效（不再显示）。
         */
        const val TRAFFIC_LIGHT_TTL_MS = 5000L

        /** 巡航红绿灯帧的有效期：高德巡航时约 1-2 秒一帧，给 20 秒余量。 */
        const val CRUISE_TTL_MS = 20_000L

        /** 方向识别不出时的合并槽位。 */
        private const val UNKNOWN_CRUISE_DIR = -1

        /** 索要引导数据（`AmapDesktopGuide.KEY_REQUEST_HUD`）。 */
        const val KEY_REQUEST_HUD = 10031

        /** 多久没有新数据就收起卡片（`AmapDesktopGuide.STALE_MS = 12000`）。 */
        const val STALE_MS = 12000L

        /**
         * 启动后再问一次高德日夜的间隔（毫秒）。
         *
         * 高德刚起来时可能还没准备好回应查询，10 秒后再问一次兜底
         * （对标 App 也是启动问一次、10 秒后再问一次）。
         */
        const val DAY_NIGHT_QUERY_DELAY_MS = 10_000L

        /**
         * 「无效引导」记 INFO 的最小间隔（毫秒）。
         *
         * 高德空闲时每秒推一帧无效引导；把它打进 logcat（不落盘）
         * 我们落盘就必须节流，否则车机存储会被刷满。
         */
        const val INVALID_LOG_WINDOW_MS = 30_000L

        /** 「有效引导」记 INFO 的心跳间隔（毫秒）。 */
        const val VALID_HEARTBEAT_MS = 10_000L
    }
}
