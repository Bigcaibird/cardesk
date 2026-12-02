package com.cardesk.launcher.ui.widget

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File

/**
 * 从**视频文件**里取一帧的亮度图（第231轮）。
 *
 * ## 为什么不用 `MediaMetadataRetriever`
 *
 * 第231轮第一版用的是 `MediaMetadataRetriever.getFrameAtTime` —— 逻辑最简单，
 * 但实测（cardesk28 / API 28 / AOSP 软件解码器）**解出来的帧是全黑的**
 * （`getScaledFrameAtTime` 和 `getFrameAtTime` 都一样）：
 *
 * ```
 * CarDesk/Scene: 视频壁纸解码诊断 w=256 h=144 px=-16777216   ← 0xFF000000
 * CarDesk/Scene: [EVT] 视频壁纸亮度采样 src=file pos=0 top=0 topBright=0 …
 * ```
 *
 * 原因是它走的是「解码器 → 内存 buffer」那条路，模拟器的软解只对
 * **带 Surface 的输出**真的出图（同一个文件用 `MediaPlayer` 播是正常的）。
 *
 * ## 这里走的路：解码到 `ImageReader` 的 Surface，读 Y 平面
 *
 * ```
 * MediaExtractor  →  MediaCodec（输出到 ImageReader 的 Surface）  →  YUV_420_888
 * ```
 *
 * - 这是**标准播放路径**（解码到 Surface），模拟器 / 真车都成立；
 * - 只要 **Y 平面**（亮度），不用转 RGB —— 本来要的就是亮度；
 * - 解一张小图：先按解码器原尺寸出帧，再把 Y 平面**等距抽样**成 256×144 灰度图。
 *
 * ## 代价
 *
 * 一次采样 = 建/拆一次 `MediaCodec` + 解 1~2 帧（720p 软解约几十毫秒），
 * 每 3 秒一次 —— 比 `PixelCopy` 重，但 `PixelCopy` 在真车上**读不到**那块缓冲
 * （见 [VideoBackdropSampler] 的注释），只能这样。
 *
 * 必须在**后台线程**上调（本类是阻塞的）。
 */
object VideoFrameLuma {

    /** 等一次解码输出的上限（毫秒）。超了就当这次没采到。 */
    private const val TIMEOUT_MS = 1_200L

    /**
     * 取 [positionMs] 附近的一帧，返回灰度的 `targetW × targetH` 位图。
     *
     * @return 位图（ARGB_8888，r=g=b=亮度）；取不到返回 null
     */
    fun frame(file: File, positionMs: Int, targetW: Int, targetH: Int): Bitmap? =
        decodeFrame(file, positionMs, targetW, targetH, color = false)

    /**
     * 取 [positionMs] 附近的一帧彩色封面略缩图（用于壁纸设置页预览）。
     *
     * 走与播放器相同的 `MediaCodec -> ImageReader Surface` 路径，
     * 规避 Android 9 / API 28 下 `MediaMetadataRetriever.getFrameAtTime` 返回全黑帧的问题。
     */
    fun colorFrame(file: File, positionMs: Int, maxW: Int, maxH: Int): Bitmap? =
        decodeFrame(file, positionMs, maxW, maxH, color = true)

    private fun decodeFrame(
        file: File,
        positionMs: Int,
        targetW: Int,
        targetH: Int,
        color: Boolean,
    ): Bitmap? {
        if (targetW <= 0 || targetH <= 0) return null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var reader: ImageReader? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)
            val track = firstVideoTrack(extractor) ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val srcW = format.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = format.getInteger(MediaFormat.KEY_HEIGHT)
            if (srcW <= 0 || srcH <= 0) return null

            reader = ImageReader.newInstance(srcW, srcH, ImageFormat.YUV_420_888, 2)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, reader.surface, null, 0)
            codec.start()

            val posUs = positionMs.coerceAtLeast(0).toLong() * 1000L
            extractor.seekTo(posUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
            var inputDone = false
            while (SystemClock.uptimeMillis() < deadline) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        val size = if (buf == null) -1 else extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(
                                inIdx, 0, size,
                                extractor.sampleTime,
                                0,
                            )
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx >= 0 -> {
                        codec.releaseOutputBuffer(outIdx, true)
                        val bmp = if (color) {
                            readColorImage(reader, targetW, targetH)
                        } else {
                            readImage(reader, targetW, targetH)
                        }
                        if (bmp != null) return bmp
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> Unit
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && inputDone) break
            }
            return null
        } catch (t: Throwable) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { reader?.close() }
            runCatching { extractor?.release() }
        }
    }

    /** 找到第一条视频轨。 */
    private fun firstVideoTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return null
    }

    /**
     * 把 `ImageReader` 里最新一帧的 **Y 平面**抽成小图。
     *
     * 抽稀口径：源图上等距取点（`sx = x * srcW / targetW`），
     * 这样 256×144 的小图和整帧是**同一块画面**（区域比例坐标不用改）。
     */
    private fun readImage(reader: ImageReader, targetW: Int, targetH: Int): Bitmap? {
        // Surface 出帧和 `acquireLatestImage` 之间有一小段延迟 ⇒ 轮询几次。
        var image: android.media.Image? = null
        val deadline = SystemClock.uptimeMillis() + 200L
        while (SystemClock.uptimeMillis() < deadline) {
            image = reader.acquireLatestImage()
            if (image != null) break
            SystemClock.sleep(5L)
        }
        if (image == null) return null
        try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val srcW = image.width
            val srcH = image.height
            if (srcW <= 0 || srcH <= 0) return null
            val w = targetW
            val h = targetH.coerceAtMost(
                (srcH.toLong() * targetW / srcW).toInt().coerceAtLeast(1),
            )
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val sy = (y.toLong() * srcH / h).toInt().coerceIn(0, srcH - 1)
                val rowBase = sy * rowStride
                for (x in 0 until w) {
                    val sx = (x.toLong() * srcW / w).toInt().coerceIn(0, srcW - 1)
                    val yv = buf.get(rowBase + sx * pixelStride).toInt() and 0xFF
                    pixels[y * w + x] = (0xFF shl 24) or (yv shl 16) or (yv shl 8) or yv
                }
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * 把 `ImageReader` 里最新一帧的 `YUV_420_888` 转成彩色缩略图。
     *
     * ## 为什么改成「拼 NV21 再交给平台转」
     *
     * 这一版之前这里是**手写 BT.601 逐像素转 RGB**：按 `rowStride` / `pixelStride`
     * 自己定位 Y/U/V 字节，再用 `(298c + 409v + 128) shr 8` 算 RGB。逻辑没错，但有两个
     * 车机上会真的踩到的坑（用户反馈「动态桌面预览图花屏」）：
     *
     * 1. **色度下标越界后被静默夹住**。硬件解码器的输出缓冲常带行填充/尾部对齐，
     *    `plane.buffer.limit()` 比 `rowStride * 行数` 小的时候，下标被
     *    `coerceIn(0, limit - 1)` 压到最后一个字节 —— 右下角整片取到同一个色度值，
     *    画面就成了一条条色块/彩虹（花屏），而且不报错，看起来「解码成功了」。
     * 2. **只按有限范围（-16 / -128）换算**，全范围（full range）的片源会过饱和；
     *    再叠加上第 1 条的夹取，颜色就更离谱。
     *
     * 现在改成：**按行把 Y/U/V 拷进一个规范的 NV21 缓冲**（真按 `rowStride` 逐行拷，
     * 越界就补 0，不再静默夹下标），再交给平台的 `YuvImage` → JPEG → `BitmapFactory`
     * 用 `inSampleSize` 缩到目标尺寸。转换公式、色彩范围（YuvImage 会按 `MediaFormat`
     * 的 color-range 处理）都由平台负责，我们只管搬运，杜绝「自己算错颜色」。
     *
     * 一帧 1080p 走 JPEG 大约十几毫秒，只在**导入视频 / 进设置页**时算一次，可接受。
     */
    @Suppress("DEPRECATION")
    private fun readColorImage(reader: ImageReader, maxW: Int, maxH: Int): Bitmap? {
        val deadline = SystemClock.uptimeMillis() + 200L
        var picked: android.media.Image? = null
        while (SystemClock.uptimeMillis() < deadline) {
            picked = runCatching { reader.acquireNextImage() }.getOrNull()
            if (picked != null) break
            SystemClock.sleep(5L)
        }
        val image = picked ?: return null
        try {
            if (image.planes.size < 3) return null
            val crop = image.cropRect
            val rawW = crop.width().takeIf { it > 0 } ?: image.width
            val rawH = crop.height().takeIf { it > 0 } ?: image.height
            // NV21 要求宽高为偶数；奇数裁剪尺寸向下取偶，不直接丢弃。
            val srcW = rawW and 1.inv()
            val srcH = rawH and 1.inv()
            if (srcW <= 0 || srcH <= 0) return null

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yRow = yPlane.rowStride
            val uRow = uPlane.rowStride
            val vRow = vPlane.rowStride
            val yPix = yPlane.pixelStride
            val uPix = uPlane.pixelStride
            val vPix = vPlane.pixelStride
            if (yRow <= 0 || uRow <= 0 || vRow <= 0 || yPix <= 0) return null

            val left = crop.left.coerceAtLeast(0)
            val top = crop.top.coerceAtLeast(0)
            // NV21 = Y 全平面 + 交错的 VU（V 在前）。U/V 半分辨率，各占 2 字节/像素。
            val nv21 = ByteArray(srcW * srcH + srcW * (srcH / 2))
            val yLimit = yBuf.limit()
            for (y in 0 until srcH) {
                var src = (top + y) * yRow + left * yPix
                var dst = y * srcW
                for (x in 0 until srcW) {
                    nv21[dst++] = if (src in 0 until yLimit) yBuf.get(src) else 0
                    src += yPix
                }
            }
            val uLimit = uBuf.limit()
            val vLimit = vBuf.limit()
            val chromaRows = srcH / 2
            val chromaCols = srcW / 2
            var dst = srcW * srcH
            for (cy in 0 until chromaRows) {
                var uSrc = (top / 2 + cy) * uRow + (left / 2) * uPix
                var vSrc = (top / 2 + cy) * vRow + (left / 2) * vPix
                for (cx in 0 until chromaCols) {
                    // NV21 中性灰（无偏色）的 U/V 值是 128（0x80），补 0 会偏亮绿。
                    nv21[dst++] = if (vSrc in 0 until vLimit) vBuf.get(vSrc) else 0x80.toByte()
                    nv21[dst++] = if (uSrc in 0 until uLimit) uBuf.get(uSrc) else 0x80.toByte()
                    uSrc += uPix
                    vSrc += vPix
                }
            }

            val yuv = android.graphics.YuvImage(nv21, ImageFormat.NV21, srcW, srcH, null)
            val jpeg = java.io.ByteArrayOutputStream()
            // 直接按目标尺寸压缩：YuvImage 自己会做色彩范围转换，比我们自己算准。
            yuv.compressToJpeg(android.graphics.Rect(0, 0, srcW, srcH), 92, jpeg)
            val bytes = jpeg.toByteArray()
            if (bytes.isEmpty()) return null
            val scale = minOf(maxW.toFloat() / srcW, maxH.toFloat() / srcH, 1f)
            val inSample = if (scale >= 0.5f) 1 else 2
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return null
            // 再精修一次到目标尺寸（基于原尺寸 srcW/srcH 算目标宽高，避免与 inSampleSize 叠加二次缩小）。
            val tw = (srcW * scale).toInt().coerceAtLeast(1)
            val th = (srcH * scale).toInt().coerceAtLeast(1)
            if (tw == decoded.width && th == decoded.height) return decoded
            val scaled = Bitmap.createScaledBitmap(decoded, tw, th, true)
            if (scaled !== decoded) decoded.recycle()
            return scaled
        } catch (t: Throwable) {
            return null
        } finally {
            runCatching { image.close() }
        }
    }
}
