package com.cardesk.launcher.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * **视频壁纸**（第207轮）。
 *
 * ## 与「自定义壁纸」的关系
 *
 * [CustomWallpaper] 导入的是**一张照片**（解码 → 裁到 1920×1080 → 存 JPEG）；
 * 视频壁纸导入的是**一段视频**（原文件直接存下来，播放时再解流）。
 *
 * ## 文件
 *
 * `filesDir/video_wallpaper/wallpaper.mp4`
 *
 * ## 为什么原样存盘、不转码
 *
 * 转码要引 ffmpeg（车机上没有），而且 1080p 视频转一次要几十秒。
 * 原文件直存 → 播放时交给系统的 `MediaPlayer` 解，
 * 车机的编解码器本来就是硬件加速的。
 *
 * ## 体积上限
 *
 * 单个视频最大 [MAX_BYTES]（64 MB）—— 再大就没必要了，
 * 而且车机 `/data` 分区也放不下太多。
 */
object VideoWallpaper {

    /** 视频的最大字节数（64 MB）。 */
    const val MAX_BYTES: Long = 64L * 1024 * 1024

    private const val DIR = "video_wallpaper"

    /** 日间版（也就是老版本唯一的那个文件，文件名保持不变，存量用户不用迁移）。 */
    private const val FILE_DAY = "wallpaper.mp4"

    /**
     * 夜间版（第三百一十八轮）。
     *
     * 「日夜各一段视频」是**可选**的：没导入夜间版时，夜间继续用日间版，
     * 不会黑屏（见 [VideoSpec.chooseFile]）。
     */
    private const val FILE_NIGHT = "wallpaper_night.mp4"

    private const val THUMB_DIR = "video_wallpaper_thumbs"
    // v2：切到系统 MediaMetadataRetriever 优先 + 修正兜底 YUV 缩放/色度后升版本，
    // 让升级用户在磁盘上残留的旧花屏 thumb_day.jpg 自动失效并重抽。
    private const val THUMB_DAY = "thumb_day_v2.jpg"
    private const val THUMB_NIGHT = "thumb_night_v2.jpg"
    private const val LEGACY_THUMB_DAY = "thumb_day.jpg"
    private const val LEGACY_THUMB_NIGHT = "thumb_night.jpg"
    private const val THUMB_MAX_W = 640
    private const val THUMB_MAX_H = 360
    private const val THUMB_QUALITY = 85

    @Volatile
    private var cachedDayThumb: Bitmap? = null

    @Volatile
    private var cachedNightThumb: Bitmap? = null

    /**
     * 视频文件所在目录。
     *
     * ## 为什么放在「外部应用目录」而不是 `filesDir`
     *
     * 真正解码视频的是**媒体服务**（`mediaserver` / `media.extractor`），
     * 它要**自己按路径去打开这个文件** ——
     * 哪怕我们把 fd 递给 `MediaPlayer`，AOSP 也会把 fd 换算回真实路径再交给媒体服务
     * （实测：传 fd 之后 SELinux 拒绝日志里出现的仍然是**路径**）。
     *
     * 而平台签名包（`com.ecarx.cardesk`，uid 1000 / `system_app` 域）的私有目录
     * 被标成 `system_app_data_file`，AOSP 的 SELinux 策略**不允许媒体服务读它**：
     * ```
     * avc: denied { read } ... scontext=u:r:mediaserver:s0
     *   path="/data/data/com.ecarx.cardesk/files/video_wallpaper/wallpaper.mp4"
     *   tcontext=u:object_r:system_app_data_file:s0
     * ```
     * 表现就是 `prepareAsync()` 抛
     * `java.io.IOException: Prepare Async failed.: status=0x80000000`
     * （读不到文件 → 解封装失败 → prepare 直接失败）。
     *
     * 外部应用目录（`/sdcard/Android/data/<包名>/files/`）标签是 `sdcardfs`，
     * 媒体服务读得到 —— 所以视频壁纸放这儿。
     * 外部存储不可用时（比如车机没挂 SD 卡）回退到 `filesDir`。
     */
    fun dir(context: Context): File {
        val ext = context.getExternalFilesDir(null)
        val base = if (ext != null) File(ext, DIR) else File(context.filesDir, DIR)
        return base
    }

    /** 落盘的**日间版**视频文件（老调用方一直用的是这一个）。 */
    fun file(context: Context): File = dayFile(context)

    /** 日间版文件。 */
    fun dayFile(context: Context): File = File(dir(context), FILE_DAY)

    /** 夜间版文件（第三百一十八轮）。 */
    fun nightFile(context: Context): File = File(dir(context), FILE_NIGHT)

    /** 封面缩略图目录（保存在私有 filesDir，小图不经过 mediaserver，避免污染共享目录）。 */
    private fun thumbDir(context: Context): File = File(context.filesDir, THUMB_DIR)

    /** 日间/夜间视频封面缩略图落盘文件。 */
    fun thumbFile(context: Context, night: Boolean): File =
        File(thumbDir(context), if (night) THUMB_NIGHT else THUMB_DAY)

    /** 当前日夜模式下实际命中的是不是夜间视频槽位。 */
    fun activeSlotIsNight(context: Context, night: Boolean): Boolean = when {
        night && hasNight(context) -> true
        hasDay(context) -> false
        else -> true
    }

    /** 读取内存缓存里的视频封面缩略图（无缓存或已回收返回 null）。 */
    fun cachedThumbnail(night: Boolean): Bitmap? =
        (if (night) cachedNightThumb else cachedDayThumb)?.takeIf { !it.isRecycled }

    /** 清理内存里的视频封面缩略图缓存（传 null 清两槽；传 true/false 只清对应槽位）。 */
    fun invalidateThumbnail(night: Boolean? = null) {
        if (night == null || !night) {
            cachedDayThumb = null
        }
        if (night == null || night) {
            cachedNightThumb = null
        }
    }

    /**
     * 加载指定槽位的视频封面缩略图（建议在后台线程调用）。
     *
     * 优先读内存缓存 → 其次读落盘的 JPEG 缩略图（修改时间不早于视频文件）→
     * 最后用 `MediaMetadataRetriever` 抽帧并等比缩放到 640×360 落盘缓存。
     */
    fun loadThumbnail(context: Context, night: Boolean): Bitmap? {
        val video = if (night) nightFile(context) else dayFile(context)
        if (!video.isFile || video.length() <= 0L) {
            invalidateThumbnail(night)
            deleteFile(thumbFile(context, night))
            return null
        }
        cachedThumbnail(night)?.let { return it }
        val thumb = thumbFile(context, night)
        if (thumb.isFile && thumb.length() > 0L && thumb.lastModified() >= video.lastModified()) {
            val decoded = runCatching { BitmapFactory.decodeFile(thumb.absolutePath) }.getOrNull()
            if (decoded != null && decoded.width > 0 && decoded.height > 0 && !isBlankFrame(decoded)) {
                if (night) cachedNightThumb = decoded else cachedDayThumb = decoded
                return decoded
            }
            if (decoded != null && !decoded.isRecycled) decoded.recycle()
        }
        val extracted = extractVideoFrame(video) ?: return null
        val fitted = scaleThumbnail(extracted)
        if (fitted !== extracted) extracted.recycle()
        saveThumbnailToDisk(thumb, fitted)
        deleteFile(File(thumbDir(context), if (night) LEGACY_THUMB_NIGHT else LEGACY_THUMB_DAY))
        if (night) cachedNightThumb = fitted else cachedDayThumb = fitted
        return fitted
    }

    private fun extractVideoFrame(video: File): Bitmap? {
        // 优先走系统 MediaMetadataRetriever：高通 820A 实车硬解会由厂商 ColorConverter
        // 正确处理 Venus 切片对齐/色域/旋转，直接出干净 RGB 位图，避免手读 YUV_420_888
        // Surface 缓冲导致的花屏。若软解模拟器返回全黑帧，由 isAllBlack() 拦截后走下方兜底。
        val mmr = MediaMetadataRetriever()
        val fromMmr = try {
            mmr.setDataSource(video.absolutePath)
            val candidate = mmr.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(-1L)
            if (candidate != null && !isBlankFrame(candidate)) {
                candidate
            } else {
                candidate?.recycle()
                null
            }
        } catch (e: Throwable) {
            Logx.w(LogTags.SETTING, "视频壁纸 MMR 抽帧失败，回退 Surface 解码", e, "file" to video.name)
            null
        } finally {
            runCatching { mmr.release() }
        }
        if (fromMmr != null) return fromMmr

        // 兜底：部分 AOSP 软件解码器（如模拟器）下 MMR 返回全黑/纯色帧，改走 MediaCodec -> ImageReader Surface。
        for (posMs in intArrayOf(500, 1500, 0)) {
            val bmp = com.cardesk.launcher.ui.widget.VideoFrameLuma.colorFrame(
                video, posMs, THUMB_MAX_W, THUMB_MAX_H,
            )
            if (bmp != null) {
                if (!isBlankFrame(bmp)) return bmp
                bmp.recycle()
            }
        }
        return null
    }

    /**
     * 抽样 6×6 网格判断是否为纯黑或限幅黑灰无效帧（如 API 28 MMR 软解返回的全 0xFF000000
     * 或 limited-range Y=16 全灰帧）。
     */
    private fun isBlankFrame(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        for (gy in 1..6) {
            val y = (h * gy / 7).coerceIn(0, h - 1)
            for (gx in 1..6) {
                val x = (w * gx / 7).coerceIn(0, w - 1)
                val px = bmp.getPixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r > 24 || g > 24 || b > 24) return false
            }
        }
        return true
    }

    private fun scaleThumbnail(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val ratio = min(THUMB_MAX_W.toFloat() / w, THUMB_MAX_H.toFloat() / h)
        if (ratio >= 1f) return src
        val tw = (w * ratio).roundToInt().coerceAtLeast(1)
        val th = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, tw, th, true)
    }

    private fun saveThumbnailToDisk(target: File, bmp: Bitmap) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)
            }
            if (!tmp.renameTo(target)) tmp.delete()
        }
    }

    /**
     * 当前该播的那个文件：夜间且有夜间版 ⇒ 夜间版，否则日间版（仅导入夜间版时兜底夜间版）。
     *
     * 选择规则在 [VideoSpec.chooseFile] 里（纯函数，可单测）。
     * ⚠️ 仅用于**播放/读取**，导入落盘必须直接取 [dayFile] / [nightFile]，不可用此函数。
     */
    fun videoFile(context: Context, night: Boolean): File {
        val chosen = VideoSpec.chooseFile(dayFile(context), nightFile(context), night)
        return chosen ?: if (night) nightFile(context) else dayFile(context)
    }

    /** 是否导入过**日间版**。 */
    fun hasDay(context: Context): Boolean {
        val f = dayFile(context)
        return f.isFile && f.length() > 0L
    }

    /** 是否导入过**夜间版**。 */
    fun hasNight(context: Context): Boolean {
        val f = nightFile(context)
        return f.isFile && f.length() > 0L
    }

    /** 夜间版的字节数（没导入就 0）。 */
    fun nightSizeBytes(context: Context): Long {
        val f = nightFile(context)
        return if (f.isFile) f.length() else 0L
    }

    /**
     * 旧版本把视频存在 `filesDir`（媒体服务读不到），这里做一次**迁移**。
     *
     * 迁移过就不用再管旧文件；失败也不影响新路径。
     */
    fun migrateLegacyFile(context: Context) {
        val legacy = File(File(context.filesDir, DIR), FILE_DAY)
        if (!legacy.isFile || legacy.length() <= 0L) return
        val target = dayFile(context)
        if (target.isFile && target.length() > 0L) return
        runCatching {
            target.parentFile?.mkdirs()
            legacy.copyTo(target, overwrite = true)
            legacy.delete()
            Logx.i(LogTags.SETTING, "视频壁纸：旧目录文件已迁移", "to" to target.absolutePath)
        }
    }

    /** 是否已经导入过视频壁纸（日间版或夜间版任一存在即为 true）。 */
    fun has(context: Context): Boolean = hasDay(context) || hasNight(context)

    /** 已导入视频的字节数（没有就 0）。 */
    fun sizeBytes(context: Context): Long {
        val f = file(context)
        return if (f.isFile) f.length() else 0L
    }

    /**
     * 从相册 Uri 导入视频（后台线程调用）。
     *
     * 失败都返回 false 并写日志，调用方只需要提示用户。
     */
    fun importFromUri(context: Context, uri: Uri, night: Boolean = false): Boolean {
        return try {
            Logx.i(LogTags.SETTING, "视频壁纸：开始导入", "uri" to uri.toString())
            val resolver = context.contentResolver
            val input = resolver.openInputStream(uri)
            Logx.i(LogTags.SETTING, "视频壁纸：已打开输入流", "null" to (input == null))
            if (input == null) {
                Logx.w(LogTags.SETTING, "视频壁纸导入失败：打不开视频")
                return false
            }
            copyToWallpaper(context, input, night)
        } catch (e: Exception) {
            // 第三百一十八轮：失败时**不动**已导入的旧壁纸（原子改名保证了它还在）。
            Logx.w(LogTags.SETTING, "视频壁纸导入失败", e)
            false
        }
    }

    /**
     * 从**文件**导入视频（第219轮：应用内视频列表给的是路径）。
     *
     * 车机上系统选择器不可靠（见 [VideoLibrary] 的说明），
     * 我们自己列出存储里的视频文件，用户点哪个就导哪个。
     *
     * @param file 视频文件（车机上是共享存储里的绝对路径）。
     */
    fun importFromFile(context: Context, file: File, night: Boolean = false): Boolean {
        return try {
            Logx.i(
                LogTags.SETTING,
                "视频壁纸：开始导入（应用内视频库）",
                "path" to file.absolutePath,
                "size" to file.length(),
            )
            if (!file.isFile || file.length() <= 0L) {
                Logx.w(LogTags.SETTING, "视频壁纸导入失败：文件不存在或为空")
                return false
            }
            val input = FileInputStream(file)
            copyToWallpaper(context, input, night)
        } catch (e: Exception) {
            // 第三百一十八轮：失败时**不动**已导入的旧壁纸（原子改名保证了它还在）。
            Logx.w(LogTags.SETTING, "视频壁纸导入失败", e)
            false
        }
    }

    /**
     * 把输入流抄进壁纸视频文件（**两条导入路径共用**）。
     *
     * 先写临时文件，成功了再改名 —— 避免中途失败留下一个半截文件
     * （下次启动会拿它去播，MediaPlayer 直接报错）。
     */
    private fun copyToWallpaper(context: Context, input: InputStream, night: Boolean): Boolean {
        // 必须直接落到对应槽位文件：不能调 videoFile(context, night)（夜间文件尚未创建时
        // videoFile 会回退到 dayFile，导致夜间导入永远覆盖日间视频、wallpaper_night.mp4 永不生成）。
        val out = if (night) nightFile(context) else dayFile(context)
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "${out.name}.tmp")
        return try {
            var total = 0L
            input.use { src ->
                FileOutputStream(tmp).use { sink ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_BYTES) {
                            throw IllegalArgumentException("视频超过 ${MAX_BYTES / 1024 / 1024}MB")
                        }
                        sink.write(buf, 0, n)
                    }
                }
            }
            if (total <= 0L) {
                tmp.delete()
                Logx.w(LogTags.SETTING, "视频壁纸导入失败：视频为空")
                return false
            }
            // ⚠️ **不先删旧文件**：`File.renameTo` 用的是 POSIX `rename(2)`，
            // 本身就是**原子替换**（目标存在也会被换掉，实测确认）。
            // 先删反而有个坏处：万一这次改名失败，旧壁纸已经被删了 ⇒ 用户的壁纸没了。
            // 不删的话，失败时旧壁纸还在（顶多这次导入不生效）。
            if (!tmp.renameTo(out)) {
                tmp.delete()
                Logx.w(LogTags.SETTING, "视频壁纸导入失败：落盘改名失败")
                return false
            }
            // 导入成功后立刻清理旧封面并预抽一帧缩略图落盘缓存，设置页刷新即可瞬显封面。
            invalidateThumbnail(night)
            deleteFile(thumbFile(context, night))
            runCatching { loadThumbnail(context, night) }
            Logx.i(
                LogTags.SETTING,
                "视频壁纸已导入",
                "night" to night,
                "bytes" to total,
                "path" to out.absolutePath,
            )
            true
        } catch (e: Exception) {
            // 只清这次的临时文件：目标文件要么还是旧壁纸、要么已经被原子改名换成新的。
            runCatching { tmp.delete() }
            Logx.w(LogTags.SETTING, "视频壁纸导入失败", e)
            false
        }
    }

    /** 删除视频壁纸（日间 + 夜间两份都删，同时清封面缓存）。 */
    fun delete(context: Context) {
        deleteNight(context)
        invalidateThumbnail(night = false)
        deleteFile(thumbFile(context, night = false))
        deleteFile(dayFile(context))
        // 旧目录（媒体服务读不到的那份）也一起清掉。
        deleteFile(File(File(context.filesDir, DIR), FILE_DAY))
    }

    /** 只删**夜间版**（第三百一十八轮，同时清夜间封面缓存）。 */
    fun deleteNight(context: Context) {
        invalidateThumbnail(night = true)
        deleteFile(thumbFile(context, night = true))
        deleteFile(nightFile(context))
    }

    private fun deleteFile(file: File) {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
    }

    // ------------------------------------------------------------------ 纯函数（可单测）

    /**
     * 这个 Uri 看起来是不是**视频**。
     *
     * 系统选图器（`ACTION_OPEN_DOCUMENT` + 图片类型）只给图片，
     * 视频要用视频类型单独选一次。这里给一个**兜底判断**：
     * MIME 说不是视频、但扩展名像视频（.mp4/.mkv/.webm/.3gp/.mov）
     * 时也放行 —— 有些车机相册返回的 MIME 是 `application/octet-stream`。
     *
     * @param mimeType 系统的 MIME（可空）
     * @param displayName 文件名（可空）
     * @return true = 像视频
     */
    fun looksLikeVideo(mimeType: String?, displayName: String?): Boolean {
        val mime = mimeType?.lowercase()?.trim().orEmpty()
        if (mime.startsWith("video/")) return true
        val name = displayName?.lowercase()?.trim().orEmpty()
        val ext = name.substringAfterLast('.', "")
        return ext in VIDEO_EXTENSIONS
    }

    /** 认得的视频扩展名。 */
    val VIDEO_EXTENSIONS: Set<String> = setOf("mp4", "mkv", "webm", "3gp", "mov", "m4v", "avi", "ts")

    // ------------------------------------------------------------------ 合成后端（第214轮）

    /**
     * 合成后端：**`SurfaceView`**（默认，第214轮起）。
     *
     * ## 为什么从 `TextureView` 换成 `SurfaceView`
     *
     * 第213轮在模拟器上实测出：**`TextureView` 路径解码是好的，画面就是不上屏**。
     *
     * | 证据 | 结论 |
     * |---|---|
     * | `dumpsys media.player`：`numFramesTotal` 稳定涨 **53.4 帧/s** | 解码正常，60fps 满帧在跑 |
     * | logcat「视频壁纸：收到第一帧」 | 帧确实送进了 `TextureView` 的 `SurfaceTexture` |
     * | 视频壁纸 vs 静态壁纸两张 1920×1080 截图全图像素对比 | **只有状态栏时钟那一小块（17×23 px）不同**，视频一个像素没上屏 |
     * | 同一个文件交给系统 Gallery3D（**`SurfaceView`** 路径） | **画面完整显示** |
     * | `dumpsys SurfaceFlinger --list` | 全设备只有 `SurfaceView - <pkg>` 层，**没有一条 TextureView 层** |
     *
     * ⇒ 这台设备上 **`TextureView` 这条合成路径不通**，而 **`SurfaceView` 通**。
     *
     * ## `SurfaceView` 怎么做到「夹在壁纸与桌面卡片之间」
     *
     * `SurfaceView` 默认 z 序是「**推模式**」：它有**自己独立的 SurfaceFlinger 层**，
     * 位置在**窗口 buffer 之下**。于是层级天然是：
     *
     * ```
     * 系统壁纸层
     *   └─ cardesk 窗口 buffer   ← 桌面卡片 / 状态栏 / Dock 画在这里
     *        └─ SurfaceView 层    ← 视频在这里（窗口 buffer 的同一块区域被“挖空”）
     * ```
     *
     * 代价是：**窗口 buffer 在视频那块区域必须是透明的**，视频才能透出来。
     * ⇒ 窗口要设成 `PixelFormat.TRANSLUCENT`，且那一块不能画任何不透明东西
     * （壁纸层让路、桌面底色透明）。
     */
    const val BACKEND_SURFACE_VIEW: Int = 0

    /**
     * 合成后端：**`TextureView`**（第208轮的老路径，保留备选）。
     *
     * 留着它有两个理由：
     * 1. 实车（领克 AAOS）上 `TextureView` 未必不通 —— 这台模拟器的结论不能直接套到实车；
     * 2. 实车复测时可以**不改代码**就切后端（改 `design_video_wallpaper_backend` 这个 pref 即可），
     *    一次实车跑就能对比两条路径。
     */
    const val BACKEND_TEXTURE_VIEW: Int = 1

    /** 归一化后端值：只认 [BACKEND_TEXTURE_VIEW]，其余一律当 [BACKEND_SURFACE_VIEW]。 */
    fun normalizeBackend(value: Int): Int =
        if (value == BACKEND_TEXTURE_VIEW) BACKEND_TEXTURE_VIEW else BACKEND_SURFACE_VIEW

    /**
     * 这个后端要不要把 Activity 窗口切成**半透明**。
     *
     * - [BACKEND_SURFACE_VIEW]：**要** —— surface 在窗口 buffer 之下，
     *   窗口那块区域必须透明，视频才能透上来；
     * - [BACKEND_TEXTURE_VIEW]：**不要** —— 帧被画进窗口 buffer 本身。
     *
     * 提成纯函数是为了能直接被单测覆盖（这条规则错一点点就是「画面全黑」）。
     */
    fun needsTranslucentWindow(backend: Int): Boolean =
        normalizeBackend(backend) == BACKEND_SURFACE_VIEW

    /**
     * 桌面窗口**当前**要不要半透明（第227轮）。
     *
     * = 视频壁纸开着 **且** 走 `SurfaceView` 后端。
     *
     * ## 为什么要单独提一个函数
     *
     * 这条判断要在**两个地方**用，而且必须**完全一致**：
     *
     * 1. **窗口创建之前**（`MainActivity.onCreate`）——
     *    决定窗口用 `TRANSLUCENT` 还是 `OPAQUE` 建；
     * 2. **承载面建起来之前**（`LauncherView.refreshPip`）——
     *    决定画中画走 `LAYER`（旧路线）还是 `MIRROR`（窗口内渲染）。
     *
     * 两处口径不一致的后果：窗口是半透明的、画中画却按不透明窗口那条路画
     * ⇒ 圆角失效 / 切页残留黑卡；反过来窗口不透明、画中画走镜像 ⇒ 画面全黑。
     *
     * 提成纯函数 → 单测直接把两条口径钉在一起。
     */
    fun needsTranslucentWindow(videoOn: Boolean, videoEnabled: Boolean, backend: Int): Boolean =
        videoOn && videoEnabled && needsTranslucentWindow(backend)

    /**
     * 第227轮：桌面窗口的**目标 format**。
     *
     * 只有一个地方能决定它（`MainActivity.applyWindowFormatBeforeCreate`，
     * 在**建窗之前**调用）—— 窗口建好之后再改 format 会重建窗口 surface，
     * 连带把 `SurfaceView` 的 surface 重建一次 ⇒ 视频壁纸**从第一帧重播**
     * （实测每次冷启动起播两次，间隔 652ms）。
     *
     * @return [android.graphics.PixelFormat.TRANSLUCENT] 或 [android.graphics.PixelFormat.OPAQUE]
     */
    fun targetWindowFormat(videoOn: Boolean, videoEnabled: Boolean, backend: Int): Int =
        if (needsTranslucentWindow(videoOn, videoEnabled, backend)) {
            android.graphics.PixelFormat.TRANSLUCENT
        } else {
            android.graphics.PixelFormat.OPAQUE
        }
}
