package com.cardesk.launcher.core.log

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.cardesk.launcher.core.media.MediaKeyRuntime
import com.cardesk.launcher.core.media.MusicController
import com.cardesk.launcher.vehicle.VehicleController
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 诊断包导出：把日志 + 运行快照打成一个 zip，落到公共目录，用户在车上直接取走。
 *
 * ## 产物
 *
 * `
 * Download/CarDesk/cardesk-logs-20261023-085412.zip
 *   ├── summary.txt 环境 / 版本 / 权限 / 车控通道 / 设置全量键值
 *   └── logs/ 全部日志文件（cardesk-yyyyMMdd-N.txt）
 * `
 *
 * ## 为什么不用 FileProvider
 *
 * 本项目**刻意不引入任何运行时依赖**（纯 framework API，便于直接丢进 AOSP 源码树），
 * 所以分享走 `MediaStore` 的 `content://` URI + `ACTION_SEND`，
 * 不需要 androidx 的 FileProvider。
 */
object Diagnostics {

    /** 导出结果。 */
    sealed class Result {
        /** 成功。[uri] 为 null 表示写到了公共目录的普通路径（Android 9 及以下）。 */
        data class Ok(
            val uri: Uri?,
            val displayPath: String,
            val fileCount: Int,
            val bytes: Long,
        ) : Result()

        /** 失败。[reason] 是可直接给用户看的原因。 */
        data class Fail(val reason: String) : Result()
    }

    private const val TAG = LogTags.LOG
    private const val PUBLIC_DIR_NAME = "CarDesk"
    private const val STAMP_FMT = "yyyyMMdd-HHmmss"

    /**
     * 打进诊断包的日志总字节上限（2MB）。
     *
     * 日志文件本身有 4MB 上限，压缩后一般远小于此，
     * 但保险起见还是限一下 —— 诊断包要写到公共目录，车机存储紧张。
     * 超了只带**最新**的那部分，并在 summary 里注明截断了。
     */
    private const val PACK_LOG_BYTES = 2L * 1024 * 1024

    /** 诊断包文件名前缀（用于识别并清理旧包）。 */
    private const val PACK_NAME_PREFIX = "cardesk-logs-"

    /** 公共目录里最多保留几份诊断包。 */
    private const val KEEP_PACKS = 3

    /** 需要在快照里核对的权限。 */
    private val PERMISSIONS = listOf(
        android.Manifest.permission.INTERNET,
        android.Manifest.permission.ACCESS_NETWORK_STATE,
        android.Manifest.permission.ACCESS_WIFI_STATE,
        android.Manifest.permission.CHANGE_WIFI_STATE,
        android.Manifest.permission.WAKE_LOCK,
        android.Manifest.permission.ACCESS_COARSE_LOCATION,
        android.Manifest.permission.ACCESS_FINE_LOCATION,
        android.Manifest.permission.RECEIVE_BOOT_COMPLETED,
        // `Manifest.permission.QUERY_ALL_PACKAGES` 是 API 30 起公开的常量，
        // 本项目 compileSdk 29（一致）编不到 —— 这里用权限名字符串。
        "android.permission.QUERY_ALL_PACKAGES",
        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
        // 频谱采集（氛围灯）：这两个之前**根本没在快照里**，
        // 于是「频谱没起来」在诊断包里无法自证 —— 只能翻几百行日志猜。
        android.Manifest.permission.RECORD_AUDIO,
        android.Manifest.permission.MODIFY_AUDIO_SETTINGS,
    )

    /**
     * 氛围灯自检要列的关键常量（**按名解析**，不硬编码十进制）。
     *
     * 真机上「灯不亮」有几种原因：功能号按名解析不到 /
     * 通道没就绪 / 权限没批 / 频谱没数据。
     * 这一段把这几件事一次性列清，不用再翻日志。
     */
    private val AMBIENT_CONSTANTS = listOf(
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_INTERACTIVE_EFFECT,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_MAIN_COLOR,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_EXPERIENCE,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_COLOR_SET,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_BRIGHTNESS_DRIVING,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_BRIGHTNESS_STATIONARY,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_MAIN_ZONES,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_TOP_ZONES,
        com.cardesk.launcher.vehicle.AdaptapiConstants.FUNC_AMBIENT_BOT_ZONES,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_MAIN_COLOR_SET_COLOR,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_BRIGHTNESS_HIGH,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_BRIGHTNESS_LOW,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_BRIGHTNESS_STATIONARY_HIGH,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_BRIGHTNESS_STATIONARY_LOW,
        com.cardesk.launcher.vehicle.AdaptapiConstants.AMBIENT_EXPERIENCE_CUSTOM,
    )

    /**
     * 导出诊断包。
     *
     * 必须在**后台线程**调用（会读文件、写 zip、拷到公共目录）。
     */
    fun export(context: Context): Result {
        val app = context.applicationContext
        val stamp = SimpleDateFormat(STAMP_FMT, Locale.CHINA).format(Date())
        val name = "cardesk-logs-$stamp.zip"
        return try {
            // 落盘是后台线程做的（第220轮）—— 先等队列排空，
            // 否则包里会少最后几行（尤其是刚刚触发的异常）。
            Logx.flush(2000L)
            // 从**最新**的文件往回装，装满 PACK_LOG_BYTES 就停。
            //
            // 第221轮（验收 P1-1）：**最新的文件永远要进包**。
            //
            // 旧逻辑是「装不下就 `continue` 跳过这个文件」——
            // 于是当当前会话的日志文件本身超过 PACK_LOG_BYTES（2MB）时，
            // 它被跳过，包里只剩**更老的**小文件：
            // 实车排障最需要的「刚刚发生了什么」反而不在包里。
            // （第220轮的单文件轮换失效把当前文件撑到 2.8MB，才把这个老问题顶出来。）
            //
            // 现在：装不下时**取该文件的尾部**（保留最近的内容），
            // 而不是跳过它 —— 「最近的日志」永远拿得到。
            val all = Logx.logDirectory()?.listFiles().orEmpty().sortedBy { it.lastModified() }
            val picked = ArrayList<Picked>()
            var pickedBytes = 0L
            var tailCutBytes = 0L
            for (f in all.asReversed()) {
                val remain = PACK_LOG_BYTES - pickedBytes
                if (remain <= 0L) break
                val len = f.length()
                if (len <= remain) {
                    picked.add(Picked(f, -1L))
                    pickedBytes += len
                } else {
                    // 装不下 ⇒ 取**尾部** remain 字节（最新的一段），并就此停下
                    picked.add(Picked(f, remain))
                    tailCutBytes = remain
                    pickedBytes += remain
                    break
                }
            }
            val logs = picked.map { it.file }
            val droppedFiles = all.size - picked.size
            val summary = summary(app, droppedFiles > 0, droppedFiles, tailCutBytes)
            val cacheZip = File(app.cacheDir, name)
            var bytes = 0L
            ZipOutputStream(FileOutputStream(cacheZip)).use { zos ->
                zos.putNextEntry(ZipEntry("summary.txt"))
                zos.write(summary.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                for (item in picked) {
                    val entryName = "logs/${item.file.name}"
                    zos.putNextEntry(ZipEntry(entryName))
                    if (item.bytes < 0L || item.file.length() <= item.bytes) {
                        item.file.inputStream().use { it.copyTo(zos) }
                    } else {
                        copyTail(zos, item.file, item.bytes)
                    }
                    zos.closeEntry()
                }
            }
            bytes = cacheZip.length()

            val target = publish(app, cacheZip, name)
            // 公共目录已经有副本了，cache 里的临时 zip 用完就删（车机存储紧张）
            runCatching { cacheZip.delete() }
            // 公共目录里的旧诊断包只留最近几份
            pruneOldPacks(app)
            when (target) {
                is PublishResult.PublishedUri -> {
                    Logx.i(TAG, "诊断包已导出", "uri" to target.contentUri, "bytes" to bytes, "files" to logs.size)
                    Result.Ok(target.contentUri, target.display, logs.size, bytes)
                }
                is PublishResult.Path -> {
                    Logx.i(TAG, "诊断包已导出", "path" to target.path, "bytes" to bytes, "files" to logs.size)
                    Result.Ok(null, target.path, logs.size, bytes)
                }
                is PublishResult.Fail -> {
                    Logx.w(TAG, "诊断包导出失败", "reason" to target.reason)
                    Result.Fail(target.reason)
                }
            }
        } catch (t: Throwable) {
            Logx.e(TAG, "诊断包导出异常", t)
            Result.Fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * 装进诊断包的一个日志文件。
     *
     * @param file 文件
     * @param bytes 要装多少字节；`-1` = 整份装
     *   （第221轮：装不下时取**尾部**，而不是把整个文件跳过）
     */
    private data class Picked(val file: File, val bytes: Long)

    /**
     * 把一个文件的**尾部** [maxBytes] 字节写进 zip（纯逻辑，好单测）。
     *
     * ## 为什么需要
     *
     * 当前会话的日志文件可能比整个包体上限还大（车机上一次诊断包就能到 3MB+）。
     * 旧逻辑是「装不下就跳过这个文件」⇒ **当前会话整个不在包里**，
     * 实车排障最需要的那段反而没有。
     *
     * 现在取尾部 ⇒ 「最近的日志」永远拿得到。
     *
     * ## 为什么还要对齐行边界
     *
     * 切点大概率落在某一行中间 ⇒ 写进包里的第一行是**半行**，
     * grep 时会很别扭。所以先丢掉被切断的那半行，从下一个换行开始写。
     */
    private fun copyTail(out: OutputStream, file: File, maxBytes: Long) {
        val len = file.length()
        if (len <= maxBytes) {
            file.inputStream().use { it.copyTo(out) }
            return
        }
        val start = (len - maxBytes).coerceAtLeast(0L)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(16 * 1024)
            var written = 0L
            var skipping = true // 还在丢弃被切断的那半行
            while (written < maxBytes) {
                val n = raf.read(buf)
                if (n <= 0) break
                if (skipping) {
                    val idx = buf.indexOf('\n'.code.toByte())
                    if (idx < 0) continue
                    skipping = false
                    val from = idx + 1
                    if (from >= n) continue
                    val can = minOf((n - from).toLong(), maxBytes - written)
                    out.write(buf, from, can.toInt())
                    written += can
                } else {
                    val can = minOf(n.toLong(), maxBytes - written)
                    out.write(buf, 0, can.toInt())
                    written += can
                }
            }
        }
    }

    /**
     * 测试入口：把文件尾部 [maxBytes] 字节写进 [out]（[copyTail] 的对外壳）。
     *
     * 纯逻辑（不碰 Android），可以直接在 JVM 单测里验。
     */
    internal fun copyTailForTest(out: OutputStream, file: File, maxBytes: Long) =
        copyTail(out, file, maxBytes)

    /** 分享诊断包（需要先 [export] 拿到 Uri）。 */
    fun shareIntent(uri: Uri, subject: String = "CarDesk 诊断日志"): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    // ------------------------------------------------------------------ 清理旧诊断包

    /**
     * 公共目录里只保留最近 [KEEP_PACKS] 份诊断包，多余的删掉。
     *
     * 每次导出都会在 `Download/CarDesk/` 留一个 zip，车机存储紧张，
     * 不清理的话导个十几次就把公共目录塞满了。
     *
     * ## 安全要求
     *
     * 这里**绝对不能**用 `delete(uri.buildUpon().appendQueryParameter(_ID, id))`
     * 这种「把条件塞进 query param」的写法 —— MediaProvider 不一定按 过滤，
     * 实测会把 `Downloads` 集合里**所有**文件删掉（连用户的下载文件一起没）。
     *
     * 必须用标准 selection 形式，并且条件里同时带上**文件名**和**相对路径**，
     * 保证只可能删到「我们自己生成的、放在 CarDesk 目录里的」诊断包。
     */
    private fun pruneOldPacks(context: Context) {
        runCatching {
            val resolver = context.contentResolver
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // Android 10+：走 MediaStore
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                )
                // 条件要够窄：只看我们自己前缀的 zip，且只在我们自己的目录下
                val selection =
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                val args = arrayOf("$PACK_NAME_PREFIX%", "%$PUBLIC_DIR_NAME%")
                val rows = ArrayList<Pair<Long, String>>()
                resolver.query(collection, projection, selection, args, null)?.use { c ->
                    val idIdx = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    while (c.moveToNext()) {
                        val name = c.getString(nameIdx)
                        // 二次确认名字，别只信 query 的 LIKE
                        if (!name.startsWith(PACK_NAME_PREFIX)) continue
                        rows.add(c.getLong(idIdx) to name)
                    }
                }
                if (rows.size <= KEEP_PACKS) return
                // 按文件名里的时间戳排序（cardesk-logs-yyyyMMdd-HHmmss.zip）
                rows.sortBy { it.second }
                rows.take(rows.size - KEEP_PACKS).forEach { (id, name) ->
                    // 精确删除：selection 里同时带 _id / 文件名 / 目录，三重约束
                    val delSelection =
                        "${MediaStore.Downloads._ID} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ? " +
                            "AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                    val delArgs = arrayOf(id.toString(), name, "%$PUBLIC_DIR_NAME%")
                    val deleted = resolver.delete(collection, delSelection, delArgs)
                    Logx.d(LogTags.LOG, "清理旧诊断包", "name" to name, "deleted" to deleted)
                }
            } else {
                // Android 9 及以下：直接删文件（目录本身就是我们自己写的）
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    PUBLIC_DIR_NAME,
                )
                val packs = dir.listFiles { f -> f.name.startsWith(PACK_NAME_PREFIX) && f.name.endsWith(".zip") }
                    ?.sortedBy { it.name }
                    ?: return
                if (packs.size <= KEEP_PACKS) return
                packs.take(packs.size - KEEP_PACKS).forEach { f ->
                    runCatching { f.delete() }
                    Logx.d(LogTags.LOG, "清理旧诊断包", "name" to f.name)
                }
            }
        }.onFailure { Logx.d(LogTags.LOG, "清理旧诊断包失败", "reason" to "${it.javaClass.simpleName}: ${it.message}") }
    }

    // ------------------------------------------------------------------ 快照

    /**
     * 运行快照：环境 / 版本 / 权限 / 车控通道 / 设置全量键值 / 日志占用。
     *
     * 用的就是 `Prefs` 那个 SharedPreferences 文件，所以**任何**设置项都会出现在里面，
     * 不需要为了打日志去改 `Prefs`。
     *
     * @param truncated 是否因为超出包体上限而截断了日志
     * @param droppedCount **最老的**、没能进包的文件数（第221轮：方向纠正）
     * @param tailCutBytes 当前日志被裁成尾部时保留的字节数（0 = 没裁）
     */
    fun summary(
        context: Context,
        truncated: Boolean = false,
        droppedCount: Int = 0,
        tailCutBytes: Long = 0L,
    ): String {
        val app = context.applicationContext
        val sb = StringBuilder()
        sb.append("==== CarDesk 诊断快照 ====\n")
        sb.append("生成时间: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())).append('\n')
        sb.append("包名: ").append(app.packageName).append('\n')
        sb.append("版本: ").append(versionName(app)).append(" (code ").append(versionCode(app)).append(")\n")
        sb.append("安装时间: ").append(installTime(app)).append('\n')
        sb.append("系统: Android ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("指纹: ").append(Build.FINGERPRINT).append('\n')
        sb.append("分辨率: ").append(display(app)).append('\n')
        sb.append("日志级别: ").append(Logx.level().label).append('\n')

        // 冷启动（第九十三轮）：车机经常连不上 adb，「开机黑屏」到底慢在哪只能靠诊断包看。
        // 这里读 StartupTrace：本次进程的分段 + 上一次冷启动的持久化汇总
        //（持久化是因为日志会被轮转，开机最早那几行最容易丢）。
        sb.append("\n---- 冷启动 ----\n")
        runCatching { sb.append(com.cardesk.launcher.core.StartupTrace.describe()) }
            .onFailure { sb.append("启动信息读取失败: ").append(it.message).append('\n') }

        sb.append("\n---- 权限 ----\n")
        for (perm in PERMISSIONS) {
            sb.append(perm.substringAfterLast('.'))
                .append(": ")
                .append(if (hasPermission(app, perm)) "已授予" else "未授予")
                .append('\n')
        }

        sb.append("\n---- 车控通道 ----\n")
        runCatching {
            sb.append("已初始化: ").append(VehicleController.initialized).append('\n')
            sb.append("当前通道: ").append(VehicleController.sourceLabel).append('\n')
            sb.append("是否回退模拟车: ").append(VehicleController.isMockFallback).append('\n')
            sb.append("启动期排队写入: ").append(VehicleController.pendingStartupWrites).append('\n')
            val supported = VehicleController.supportedDriveModes()
            sb.append("支持驾驶模式(").append(supported.size).append("): ")
                .append(supported.joinToString(",") { "${com.cardesk.launcher.vehicle.DriveMode.chipLabel(it)}($it)" })
                .append('\n')
            val apState = com.cardesk.launcher.core.HotspotController.getApState(app)
            val apSsid = com.cardesk.launcher.core.HotspotController.readSsid(app)
            sb.append("热点状态: ")
                .append(com.cardesk.launcher.core.HotspotController.stateLabel(apState))
                .append(" (state=").append(apState)
                .append(if (!apSsid.isNullOrBlank()) ", ssid=$apSsid" else "")
                .append(")\n")
            sb.append("语音键 Input 拦截: ").append(com.cardesk.launcher.ui.OemKeyRegistry.voiceInterceptorStatus()).append('\n')
            sb.append("最近一次写入成功: ").append(VehicleController.lastWriteOk).append('\n')
            sb.append("最近一次写入失败原因: ").append(VehicleController.lastWriteError ?: "无").append('\n')
            sb.append("最近一次写入时间戳: ").append(VehicleController.lastWriteAt).append('\n')
            runCatching { VehicleController.gateway.id }.onSuccess { sb.append("网关实现: ").append(it).append('\n') }
            runCatching { VehicleController.gateway.lastError() }
                .onSuccess { sb.append("网关最近错误: ").append(it ?: "无").append('\n') }
        }.onFailure { sb.append("车控状态读取失败: ").append(it.message).append('\n') }
        // 第220轮：车控信号采样在**后台线程**上做（主线程不再碰车控）。
        // 这一行让「卡顿是不是还在」一眼可见：采样耗时就是原来每轮主线程被堵的量。
        runCatching {
            sb.append("车控信号采样: ")
                .append(com.cardesk.launcher.vehicle.VehicleSignalSampler.stats())
                .append('\n')
        }.onFailure { sb.append("车控信号采样读取失败: ").append(it.message).append('\n') }
        // 第135轮：开机自动切换驾驶模式。
        //
        // 用户报「自动切换驾驶模式功能无效」时，光看「空调状态」看不出任何东西 ——
        // 这个开关以前只存不执行，得能看到：开关开没开、目标是谁、
        // 上次什么时候跑的、跑出来是什么结果。
        sb.append("\n---- 驾驶模式自动切换（第135轮）----\n")
        runCatching {
            val p = com.cardesk.launcher.core.Prefs(app)
            sb.append("enabled: ").append(p.startSwitchEnabled).append('\n')
            sb.append("target: ").append(p.startSwitchMode)
                .append(" (").append(com.cardesk.launcher.vehicle.DriveMode.fullLabel(p.startSwitchMode))
                .append(")\n")
            sb.append("lastAt: ").append(p.driveModeSwitchLastAt).append('\n')
            sb.append("lastResult: ").append(p.driveModeSwitchLastResult.ifEmpty { "无" }).append('\n')
        }.onFailure { sb.append("驾驶模式自动切换读取失败: ").append(it.message).append('\n') }
        sb.append("\n---- 发动机启停自动保持（BUG-20261130-01）----\n")
        runCatching {
            val p = com.cardesk.launcher.core.Prefs(app)
            sb.append("enabled: ").append(p.issKeepEnabled).append('\n')
            sb.append("lastAt: ").append(p.issAutoLastAt)
                .append(" (").append(timeText(p.issAutoLastAt)).append(")\n")
            // 开机内单调时钟：重启会归零。上一轮遗留的 lastAt 往往就在「上一次开机」里，
            // 不把这两个时间摆在一起，光看墙上时钟根本看不出「冷却跨了重启」。
            sb.append("lastUptimeMs: ").append(p.issAutoLastUptime)
                .append(" (本次开机已 ").append(android.os.SystemClock.elapsedRealtime()).append("ms)\n")
            sb.append("lastBootAt: ").append(timeText(p.issAutoLastBootAt))
                .append("  bootCount: ").append(p.issAutoLastBootCount)
                .append("  nowBootCount: ")
                .append(
                    runCatching {
                        android.provider.Settings.Global.getInt(
                            app.contentResolver,
                            android.provider.Settings.Global.BOOT_COUNT,
                            -1,
                        )
                    }.getOrDefault(-1),
                )
                .append('\n')
            sb.append("lastConfirmed: ").append(p.issAutoLastConfirmed).append('\n')
            sb.append("unconfirmedTries: ").append(p.issAutoUnconfirmed).append('\n')
            sb.append("lastResult: ").append(p.issAutoLastResult.ifEmpty { "无" }).append('\n')
            sb.append("current: ")
            runCatching {
                val state = com.cardesk.launcher.vehicle.VehicleController.readIssState()
                sb.append(state?.label() ?: "车控通道未就绪")
                if (state != null) {
                    sb.append(" (supported=").append(state.supported)
                        .append(", raw=").append(state.raw).append(')')
                }
            }.onFailure { sb.append("读取失败: ").append(it.message) }
            sb.append('\n')
        }.onFailure { sb.append("发动机启停自动保持读取失败: ").append(it.message).append('\n') }
        sb.append("空调状态: ")
        runCatching { sb.append(VehicleController.state.toString()) }
            .onFailure { sb.append("读取失败: ").append(it.message) }
        sb.append('\n')
        // 注意：这里**不**调用 VehicleController.selfTest()——它会真的写一次空调再写回，
        // 导出诊断包这种只读动作不该改变车况。
        // 但 是**纯读**的，可以放心用（第三十六轮新增）。
        sb.append("\n---- 车辆信号自检（只读）----\n")
        runCatching { sb.append(VehicleController.signalSelfTest()).append('\n') }
            .onFailure { sb.append("信号自检失败: ").append(it.message).append('\n') }

        sb.append("\n---- 媒体 ----\n")
        runCatching {
            val mc = MusicController.get()
            sb.append("歌名: ").append(mc.currentTitle).append('\n')
            sb.append("歌手: ").append(mc.currentArtist).append('\n')
            sb.append("时长(ms): ").append(mc.currentDurationMs).append('\n')
            sb.append("歌词状态: ").append(mc.lyricState).append('\n')
        }.onFailure { sb.append("媒体状态读取失败: ").append(it.message).append('\n') }

        // 第126轮：媒体诊断。
        //
        // 「QQ 音乐拿不到歌 / 方控控不到 QQ 音乐」这类问题，光看「歌名: 空」是没用的 ——
        // 要能看到：系统里**到底有哪些会话**、我们**锁了谁**、桥**注册上没有**、
        // QQ 的广播**来了没有、被谁挡掉的**。
        //
        // 上一版诊断包只有最后 100 秒的日志，启动段的「OEM 媒体桥启动 / 会话候选变化」
        // 全被截断掉了 —— 这一段就是来补这个洞的。
        sb.append("\n---- 媒体诊断（第126轮）----\n")
        runCatching {
            val snap = com.cardesk.launcher.core.media.MusicSessionTracker.get().snapshot()
            for ((k, v) in snap) {
                sb.append(k).append(": ").append(v).append('\n')
            }
            val mc = MusicController.get()
            sb.append("qqBroadcast: 收到=").append(mc.qqBroadcastCount)
                .append(" 采纳=").append(mc.qqBroadcastAccepted)
                .append(" 丢弃=").append(mc.qqBroadcastDropped).append('\n')
            // 第126轮：「允许对外发送」那扇门开了没有（没开 = QQ 音乐一个字节都不往外广播）。
            sb.append("qqDoor(允许对外发送): ").append(if (mc.qqDoorOpened) "已开" else "未开")
                .append(" 开门命令已发=").append(mc.qqDoorSentCount)
                .append('\n')
            // 第128轮：QQ 广播的 method 计数表。
            // 只看「最后一条原文」会被 update_app_foreground 误导（那条本来就不含歌名）。
            sb.append("qqBroadcastMethods: ").append(mc.qqBroadcastMethodSummary.ifEmpty { "无" })
                .append('\n')
            sb.append("qqControl(已发方控命令): ").append(mc.qqControlCount).append('\n')
            // 第127轮：会话歌词通道（网易云 `wt_music_lyric` / metadata 的 LYRIC key）
            sb.append("sessionLyric(会话歌词): 事件=").append(mc.sessionLyricEventCount)
                .append(" 行数=").append(mc.sessionLyricLines)
                .append(" 来源=").append(mc.sessionLyricSource.ifEmpty { "无" })
                .append('\n')
            if (mc.lastQqBroadcastRaw.isNotEmpty()) {
                sb.append("qqBroadcastRaw: ").append(mc.lastQqBroadcastRaw).append('\n')
            }
            runCatching {
                val p = com.cardesk.launcher.core.Prefs(app)
                sb.append("默认媒体源: ").append(p.defaultMusicSource).append('\n')
                sb.append("当前媒体源: ").append(p.musicSource).append('\n')
            }
        }.onFailure { sb.append("媒体诊断读取失败: ").append(it.message).append('\n') }

        // 第332轮：**媒体键接管**。
        //
        // 真车两个 bug（旋钮第一下拉起音乐 App / 旋钮不能暂停）都发生在
        // 「MediaSession 所有权」这一层：桌面有没有 active 会话、按键从哪条路来、
        // 决策是 HANDLE 还是 CONSUME、有没有真的下发成功。日志里一次按键有很多行，
        // 这里直接给计数与最后一条，排障时不用再翻日志。
        sb.append("\n---- 媒体键接管（第332轮）----\n")
        runCatching {
            for ((k, v) in MediaKeyRuntime.snapshot()) {
                sb.append(k).append(": ").append(v).append('\n')
            }
        }.onFailure { sb.append("媒体键接管读取失败: ").append(it.message).append('\n') }

        // 系统里的**全部**媒体会话（`dumpsys media_session`）。
        // 这一条能一击分清「QQ 音乐压根没会话」和「有会话但没发布播放态」。
        sb.append("\n---- 系统媒体会话（dumpsys media_session）----\n")
        runCatching {
            val d = com.cardesk.launcher.core.media.MediaSessionDump.dump()
            sb.append("有会话的包: ")
                .append(com.cardesk.launcher.core.media.MediaSessionDump.summarizePackages(d))
                .append('\n')
            sb.append(d).append('\n')
        }.onFailure { sb.append("dumpsys media_session 失败: ").append(it.message).append('\n') }

        // 各音乐 App **注册了哪些广播接收器**。
        // 方控命令要送到 QQ音乐，必须知道它收哪些 action ——
        // 这个信息不用拿到 APK，问 PackageManager 就行。
        sb.append("\n---- 音乐 App 注册的广播接收器（第126轮）----\n")
        for (pkg in listOf("com.tencent.qqmusiccar", "com.tencent.wecarflow", "com.netease.cloudmusic.iot")) {
            runCatching {
                sb.append(com.cardesk.launcher.core.media.PackageBroadcastProbe.describeReceivers(app, pkg))
                    .append('\n')
            }.onFailure { sb.append(pkg).append(" 读取失败: ").append(it.message).append('\n') }
            // 第128轮：把**版本号**也写出来。
            // 车上的 QQ 音乐车机版与我们在模拟器上逆向的版本未必一致，
            // 协议对不对得上全靠版本号对齐 —— 不写出来每次都得重新问用户。
            runCatching {
                sb.append(pkg).append(" 版本: ")
                    .append(com.cardesk.launcher.core.media.PackageBroadcastProbe.versionOf(app, pkg))
                    .append('\n')
            }
        }

        // 车辆信号 / 通知使用权：这两项之前只在设置页里看得到，
        // 诊断包里没有 → 每次都要翻几百行日志才能确认「续航到底读没读到」。
        sb.append("\n---- 车辆信号 ----\n")
        runCatching { sb.append(StatusSnapshot.signalLine()).append('\n') }
            .onFailure { sb.append("车辆信号读取失败: ").append(it.message).append('\n') }
        sb.append("\n---- 通知使用权 ----\n")
        runCatching { sb.append(StatusSnapshot.notificationLine(app)).append('\n') }
            .onFailure { sb.append("通知使用权读取失败: ").append(it.message).append('\n') }

        // 全局 Dock 与底部遮挡（第159轮）：
        // 「网易云/汽水音乐打开后底部被 Dock 盖住」这件事以前说不清 ——
        // 覆盖包 enabled 不等于 framework-res 真改了导航栏高度（假阳性），
        // 诊断页也没有任何 Dock 占位信息。这一段把两件事都测出来：
        // ① 系统导航栏**实测**高度（预留区通没通的真值）；
        // ② dumpsys window 的窗口帧（前台 App 是不是铺满到了底）。
        sb.append("\n---- 全局 Dock 与底部遮挡（第159轮）----\n")
        runCatching {
            sb.append(com.cardesk.launcher.core.dock.DockBottomProbe.diagnosticsText(app)).append('\n')
        }.onFailure { sb.append("底部遮挡探测失败: ").append(it.message).append('\n') }

        // 定位状态：真机上「天气一直获取中」的原因有好几种
        // （AppOps 没打开 / 全局位置开关关着 / provider 没数据 / 不是 system app），
        // 之前只能翻几百行日志猜。这里直接给一行结论。
        // 导航数据源（第 107 轮）：巡航红绿灯收不到时，先分清「高德没发」还是「我们没解」。
        sb.append("\n---- 导航数据源 ----\n")
        runCatching {
            sb.append(com.cardesk.launcher.core.nav.AmapGuideStats.describe(app)).append('\n')
        }.onFailure { sb.append("导航数据源状态读取失败: ").append(it.message).append('\n') }

        sb.append("\n---- 定位状态 ----\n")
        runCatching { sb.append(com.cardesk.launcher.core.Permissions.describeLocationState(app)).append('\n') }
            .onFailure { sb.append("定位状态读取失败: ").append(it.message).append('\n') }

        // 天气状态：真机上「天气拿不到」的原因有几种（车机天气 SDK 在不在 /
        // 高德的位置缓存有没有 / 城市名是什么 / 上次天气缓存是什么，
        // 这一段能把它们一次性列清，不用再翻几百行日志。
        sb.append("\n---- 天气 ----\n")
        runCatching {
            sb.append("车机天气 SDK: ")
                .append(if (com.cardesk.launcher.core.CarWeatherApi.isAvailable()) "存在" else "不存在").append('\n')
            // 车机上一定能看到「这台车的天气 SDK 有哪些入口」——
            // `Class.getMethods()` 不受隐藏 API 限制，即使 invoke 调不通也拿得到。
            runCatching {
                val cls = Class.forName(com.cardesk.launcher.core.CarWeatherApi.WEATHER_API_CLASS)
                sb.append("车机天气 SDK 方法: ")
                    .append(com.cardesk.launcher.core.CarWeatherApi.describeMethods(cls)).append('\n')
            }.onFailure {
                sb.append("车机天气 SDK 方法: (类不存在 ").append(it.javaClass.simpleName).append(")\n")
            }
            sb.append("高德包名: ")
                .append(com.cardesk.launcher.core.AmapCitySource.findAmapPackage(app) ?: "(未安装)").append('\n')
            sb.append("高德位置缓存: ")
                .append(
                    com.cardesk.launcher.core.AmapCitySource.readPositionFromFile(app)?.let { "${it.first},${it.second}" }
                        ?: "(读不到)",
                ).append('\n')
            sb.append("高德城市文件: ")
                .append(com.cardesk.launcher.core.AmapCitySource.readCityFromFile(app) ?: "(读不到)").append('\n')
            sb.append("高德区域广播城市: ")
                .append(com.cardesk.launcher.core.AmapCitySource.broadcastCity ?: "(本进程还没收到)").append('\n')
            // 区县（第三三〇轮）：只到市级时，先看这一行有没有值。
            sb.append("高德区域广播区县: ")
                .append(com.cardesk.launcher.core.AmapCitySource.broadcastDistrict ?: "(本进程还没收到)").append('\n')
            sb.append("高德城市文件区县: ")
                .append(com.cardesk.launcher.core.AmapCitySource.readDistrictFromFile(app) ?: "(读不到)").append('\n')
            val wprefs = com.cardesk.launcher.core.Prefs(app)
            sb.append("持久化城市: ")
                .append(wprefs.weatherCity.ifBlank { "(空)" })
                .append(" 省份=").append(wprefs.weatherProvince.ifBlank { "-" })
                .append(" 区划码=").append(wprefs.weatherAreaCode.ifBlank { "-" })
                .append(" 区县=").append(wprefs.weatherDistrict.ifBlank { "-" }).append('\n')
            val fixLat = wprefs.weatherFixLat
            val fixLon = wprefs.weatherFixLon
            sb.append("持久化坐标: ")
                .append(
                    if (fixLat.isNaN() || fixLon.isNaN()) "(空)"
                    else "$fixLat,$fixLon @${wprefs.weatherFixTime}",
                ).append('\n')
            val wsp = app.getSharedPreferences("cardesk", Context.MODE_PRIVATE)
            sb.append("天气缓存 城市: ").append(wsp.getString("weather_last_city", "") ?: "").append('\n')
            sb.append("天气缓存 天气: ").append(wsp.getString("weather_last_sky", "") ?: "").append('\n')
            sb.append("天气缓存 温度: ").append(wsp.getInt("weather_last_temp", Integer.MIN_VALUE)).append('\n')
            sb.append("天气缓存 区县: ").append(wsp.getString("weather_last_district", "") ?: "").append('\n')
        }.onFailure { sb.append("天气状态读取失败: ").append(it.message).append('\n') }

        // 车机定位/天气能力探测（第三十一轮新增）：
        // 把这台车 AdaptAPI 的 TBox 方法、系统服务名、ContentProvider authority 全列出来。
        // 真机上「天气拿不到」时，这一行能直接告诉我们**这台车到底有什么接口**，
        // 下一轮就能按真实接口接，而不是继续猜方法名。
        sb.append("\n---- 车机定位能力探测 ----\n")
        runCatching {
            sb.append("隐藏 API 豁免: ")
                .append(com.cardesk.launcher.core.HiddenApiCompat.tryExempt()).append('\n')
            sb.append(com.cardesk.launcher.core.CarCapabilityProbe.probe(app)).append('\n')
        }.onFailure { sb.append("能力探测失败: ").append(it.message).append('\n') }

        // 氛围灯自检（这一轮新增）：
        // 「灯不亮」有好几种原因（频谱没权限 / 频谱没数据 / 车控通道没就绪 /
        // 厂商功能号按名解析不到），以前诊断包里**一件都看不到**，
        // 只能翻几百行日志猜。这里一次性列清。
        sb.append("\n---- 氛围灯 ----\n")
        runCatching {
            val analyzer = com.cardesk.launcher.core.audio.SpectrumAnalyzer.get()
            sb.append("录音权限: ")
                .append(com.cardesk.launcher.core.Permissions.describeRecordAudioState(app)).append('\n')
            sb.append("频谱状态: ").append(analyzer.state.label)
            if (analyzer.stateReason.isNotBlank()) {
                sb.append("（").append(analyzer.stateReason).append("）")
            }
            sb.append(" 来源=").append(analyzer.sourceLabel).append('\n')
            sb.append("灯珠通道: ")
                .append(com.cardesk.launcher.core.ambient.AmbientLightController.api().backendName)
                .append('\n')
            // 第七十九轮：频谱的**口径**也列出来 ——
            // 「频谱有没有起来」只看状态不够，还要看我们按什么口径在算。
            sb.append("频谱口径: 分段=")
                .append(com.cardesk.launcher.core.audio.SpectrumBands.DEFAULT_BAND_COUNT)
                .append(" 采集点数=")
                .append(
                    // 报**实际**用上的点数（期望值会被设备范围夹小 / 被拒时退回兜底），
                    // 没挂上采集器时（0）就报期望值。
                    com.cardesk.launcher.core.audio.SpectrumAnalyzer.get().captureSize
                        .takeIf { it > 0 }
                        ?: com.cardesk.launcher.core.audio.SpectrumAnalyzer.CAPTURE_SIZE,
                )
                .append(" 轮询=").append(com.cardesk.launcher.core.audio.SpectrumCapture.POLL_INTERVAL_MS)
                .append("ms 回落=").append(com.cardesk.launcher.core.audio.SpectrumAnalyzer.SMOOTH_DECAY)
                .append('\n')
            sb.append("当前颜色: ")
                .append(com.cardesk.launcher.core.ambient.AmbientLightController.color?.toHex() ?: "(无)")
                .append('\n')
            sb.append("关键常量按名解析:\n")
            for (name in AMBIENT_CONSTANTS) {
                val value = com.cardesk.launcher.vehicle.AdaptapiConstants.resolve(name)
                sb.append("  ").append(name).append(" = ")
                    .append(value?.toString() ?: "(解析不到)").append('\n')
            }
        }.onFailure { sb.append("氛围灯状态读取失败: ").append(it.message).append('\n') }

        // 自动 ADB（修复 2.0.16-preview「自动 ADB 无效，需手动开启」）：
        // 这一段是下一次真车诊断包判断「到底有没有执行、卡在哪一段」的依据。
        // 旧包里一条 ADB 记录都没有 —— 用户是去原生开发者选项里手动开的，CarDesk 全程不知情。
        sb.append("\n---- 自动 ADB ----\n")
        runCatching {
            sb.append(com.cardesk.launcher.core.AdbAutoStart.describe(app))
        }.onFailure { sb.append("自动 ADB 状态读取失败: ").append(it.message).append('\n') }

        sb.append("\n---- 设置全量键值（SharedPreferences: cardesk）----\n")
        runCatching {
            val sp = app.getSharedPreferences("cardesk", Context.MODE_PRIVATE)
            val keys = sp.all.keys.sorted()
            if (keys.isEmpty()) sb.append("(空)\n")
            for (k in keys) {
                val v = sp.all[k]
                // 第七十九轮：连**类型**一起列出来。
                //
                // `SharedPreferences.getInt()` 在键值被存成别的类型时会**直接抛 ClassCastException** ——
                // 氛围灯设置页一进来就要读 4 个整型设置键（ambient_mode / ambient_sensitivity /
                // ambient_min_brightness / ambient_max_brightness），
                // 任何一个类型不对整页就崩，而旧格式只印 `toString()`，看不出类型。
                sb.append(k).append(" = ").append(truncate(v?.toString()))
                    .append(" [").append(v?.javaClass?.simpleName ?: "null").append(']')
                    .append('\n')
            }
        }.onFailure { sb.append("读取设置失败: ").append(it.message).append('\n') }

        sb.append("\n---- 日志文件 ----\n")
        val dir = Logx.logDirectory()
        if (dir == null || !dir.exists()) {
            sb.append("(无)\n")
        } else {
            val files = dir.listFiles().orEmpty().sortedBy { it.name }
            if (files.isEmpty()) sb.append("(无)\n")
            var total = 0L
            for (f in files) {
                sb.append(f.name).append("  ").append(f.length()).append(" bytes\n")
                total += f.length()
            }
            sb.append("合计: ").append(total).append(" bytes（上限 ")
                .append(FileLogSink.MAX_TOTAL_BYTES).append(" bytes / ")
                .append(FileLogSink.MAX_FILES).append(" 份）\n")
            // 第220轮：落盘耗时与行数 ——
            // 旧写法每行都要「开文件→lseek→write→关文件」，实车上一次 2~5ms；
            // 现在是常驻句柄 + 一次 write()，这个数字能直接看出差多少。
            sb.append("落盘: 已写 ").append(Logx.writtenLines()).append(" 行，平均 ")
                .append(Logx.avgWriteMicros()).append(" µs/行\n")
            // 落盘降级 = 车机存储不够了，日志只剩 Logcat —— 这时要明确写出来，
            // 否则用户看到「日志很少」会以为是 App 的问题。
            if (Logx.degraded()) {
                sb.append("⚠ 日志落盘已降级：磁盘剩余空间不足，只写 Logcat 不写文件\n")
            }
            if (truncated) {
                // 第221轮：**文案必须与实际行为一致**。
                //
                // 旧文案写「丢弃了最老的 N 个文件」，但实际丢的可能是**最新**的文件
                // （旧逻辑装不下就 `continue` 跳过 ⇒ 当前会话整个不在包里），
                // 方向是反的，看的人会以为「包里的是最新的」。
                sb.append("⚠ 诊断包内日志已截断（超出包体上限 ").append(humanBytes(PACK_LOG_BYTES))
                    .append("）：最老的 ").append(droppedCount).append(" 个文件未包含\n")
            }
            if (tailCutBytes > 0L) {
                sb.append("⚠ 当前日志文件过大，已只保留**最后 ")
                    .append(humanBytes(tailCutBytes)).append("**（最近的内容都在里面）\n")
            }
        }
        return sb.toString()
    }

    /**
     * 截断文案里的字节数（人看得懂的单位）。
     *
     * 第221轮**设备实测**踩到的坑：尾部保留量常常**小于 1MB** ——
     * 包体上限 2MB 会被前面几个整文件先占掉大半，
     * 留给最老那个文件的尾部只剩几百 KB。
     * 这时如果照抄 `bytes / 1024 / 1024` 就会打印成「已只保留**最后 0 MB**」，
     * 看的人只会以为「什么都没保留」—— 比不写还糟。
     *
     * 所以：**小于 1MB 按 KB 打印**，再小按 B。
     */
    internal fun humanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "${bytes / (1024L * 1024L)} MB"
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }

    private fun truncate(s: String?): String {
        if (s == null) return "null"
        return if (s.length > 300) s.take(300) + "…" else s
    }

    private fun versionName(context: Context): String = runCatching {
        val pm = context.packageManager
        pm.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    private fun versionCode(context: Context): Long = runCatching {
        val pm = context.packageManager
        val pi = pm.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }.getOrDefault(0L)

    /**
     * 毫秒时间戳 → 本地时间文案（诊断包用）。
     *
     * 0 / 负数表示「没记过」，直接写「无」——比显示 1970 年好读得多。
     */
    private fun timeText(millis: Long): String = if (millis <= 0L) {
        "无"
    } else {
        runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(millis))
        }.getOrDefault("?")
    }

    private fun installTime(context: Context): String = runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
            .format(Date(context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime))
    }.getOrDefault("?")

    private fun display(context: Context): String = runCatching {
        val dm = context.resources.displayMetrics
        "${dm.widthPixels}x${dm.heightPixels} @${dm.densityDpi}dpi"
    }.getOrDefault("?")

    private fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ 发布到公共目录

    private sealed class PublishResult {
        data class PublishedUri(val contentUri: Uri, val display: String) : PublishResult()
        data class Path(val path: String) : PublishResult()
        data class Fail(val reason: String) : PublishResult()
    }

    /**
     * 把 zip 放进公共目录。
     *
     * - Android 10+：走 `MediaStore.Downloads`，拿得到 `content://` Uri，可以直接分享；
     * - Android 9 及以下：直接写 `Download/CarDesk/`（需要 `WRITE_EXTERNAL_STORAGE`）。
     */
    private fun publish(context: Context, zip: File, name: String): PublishResult {
        return if (android.os.Build.VERSION.SDK_INT >= 29) {
            publishViaMediaStore(context, zip, name)
        } else {
            publishViaFile(context, zip, name)
        }
    }

    private fun publishViaMediaStore(context: Context, zip: File, name: String): PublishResult = try {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_DIR_NAME")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            PublishResult.Fail("公共目录写入失败（MediaStore 返回空 Uri）")
        } else {
            resolver.openOutputStream(uri)?.use { out: OutputStream -> zip.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            PublishResult.PublishedUri(uri, "Download/$PUBLIC_DIR_NAME/$name")
        }
    } catch (t: Throwable) {
        PublishResult.Fail(t.message ?: "公共目录写入异常")
    }

    private fun publishViaFile(context: Context, zip: File, name: String): PublishResult {
        if (!hasPermission(context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            return PublishResult.Fail("没有存储写入权限（Android 9 及以下需要 WRITE_EXTERNAL_STORAGE）")
        }
        return try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                PUBLIC_DIR_NAME,
            )
            if (!dir.exists() && !dir.mkdirs()) {
                return PublishResult.Fail("无法创建目录 ${dir.absolutePath}")
            }
            val out = File(dir, name)
            zip.inputStream().use { input -> FileOutputStream(out).use { output -> input.copyTo(output) } }
            PublishResult.Path(out.absolutePath)
        } catch (t: Throwable) {
            PublishResult.Fail(t.message ?: "公共目录写入异常")
        }
    }
}
