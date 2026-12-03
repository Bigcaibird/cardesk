package com.cardesk.launcher.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import com.cardesk.launcher.core.DockOrder
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.dock.DockTempTextLayout
import com.cardesk.launcher.ui.shell.DockBarView
import com.cardesk.launcher.vehicle.HvacState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import kotlin.math.abs

/**
 * Dock 温区胶囊的**实际绘制结果**（第 20 项）。
 *
 * 需求：去掉分区文字、温度放大、在各自栏位内严格居中，同时 ± 命中区不变。
 * 这里用一个只记录文字调用的 Canvas 子类，逐条验证：
 * - 只画了数字和 `°`，没有再画「主驾 / 副驾」；
 * - 数字字号是放大后的 36（放得下时不缩放），`°` 是 17；
 * - 数字组左边界 = 栏位中心 − 组宽/2（水平居中）；
 * - 基线 = cy − (ascent + descent)/2（垂直按字体盒居中）；
 * - 主驾 / 副驾两个栏位、两种 Dock 样式、自定义顺序下都是同一套结果。
 *
 * 之所以不直接用 ShadowCanvas 的文字历史：它保存的是 Paint **引用**，
 * DockBarView 复用同一个 Paint，后面的 `°` 会把前面数字的字号覆盖掉。
 * 像素级渲染另由 Phase 2 的真机截图复核。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class DockTempPillTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        Prefs(ctx).dockOrder = DockOrder.DEFAULT
        Prefs(ctx).dockStyle = Prefs.DOCK_STYLE_CLASSIC
    }

    /**
     * 只记录 `drawText` 的 Canvas：每个事件复制一份 Paint，
     * 避免 DockBarView 复用同一个 Paint 导致历史字号被后续绘制覆盖。
     */
    private class RecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        data class TextEvent(
            val text: String,
            val x: Float,
            val y: Float,
            val textSize: Float,
        )

        val events = mutableListOf<TextEvent>()

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            // 只拷贝需要的标量：Robolectric LEGACY 下 Paint 的拷贝构造会丢状态。
            events += TextEvent(text, x, y, paint.textSize)
            super.drawText(text, x, y, paint)
        }
    }

    private data class Render(
        val events: List<RecordingCanvas.TextEvent>,
        val slots: List<DockOrder.Slot>,
    )

    /** 把整条 Dock 画进位图，返回文字事件与最终槽位。 */
    private fun render(
        driver: Float = 24.5f,
        passenger: Float = 23.0f,
        style: Int = Prefs.DOCK_STYLE_CLASSIC,
        order: List<String> = DockOrder.DEFAULT,
    ): Render {
        val dock = DockBarView(ctx)
        dock.applyStyle(style)
        dock.applyOrder(order)
        dock.bind(HvacState(tempDriver = driver, tempPassenger = passenger))
        val width = 1920
        dock.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DockBarView.DOCK_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        dock.layout(0, 0, width, DockBarView.DOCK_HEIGHT)
        val canvas = RecordingCanvas(Bitmap.createBitmap(width, DockBarView.DOCK_HEIGHT, Bitmap.Config.ARGB_8888))
        dock.draw(canvas)
        return Render(canvas.events.toList(), DockOrder.layout(order, width.toFloat()))
    }

    private fun List<RecordingCanvas.TextEvent>.only(text: String): RecordingCanvas.TextEvent {
        val hits = filter { it.text == text }
        assertEquals("「$text」应该只画一次，实际 ${hits.size} 次（全部：${map { it.text }}）", 1, hits.size)
        return hits.single()
    }

    private fun boldPaint(size: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = size
    }

    @Test
    fun `不再绘制主驾副驾文字`() {
        for (passenger in listOf(24.5f, 23.0f)) {
            val r = render(driver = 24.5f, passenger = passenger)
            val all = r.events.map { it.text }
            assertFalse("不应再出现主驾 / 副驾：$all", all.any { it.contains("主驾") || it.contains("副驾") })
            assertFalse("不应有任何「驾」字标签：$all", all.any { it.contains("驾") })
        }
    }

    @Test
    fun `数字字号放大到 36 且度数符号为 17`() {
        for (style in listOf(Prefs.DOCK_STYLE_CLASSIC, Prefs.DOCK_STYLE_MINIMAL)) {
            val r = render(style = style)
            val num = r.events.only("24.5")
            assertEquals(
                "数字字号应为 ${DockTempTextLayout.NUMBER_TEXT_SIZE}（实际 ${num.textSize}）",
                DockTempTextLayout.NUMBER_TEXT_SIZE,
                num.textSize,
                0.01f,
            )
            // 主驾 / 副驾各有一个 °，取主驾（x 最小的那个）。
            val deg = r.events.filter { it.text == "°" }.minByOrNull { it.x }!!
            assertEquals(
                "度数符号字号应为 ${DockTempTextLayout.DEGREE_TEXT_SIZE}（实际 ${deg.textSize}）",
                DockTempTextLayout.DEGREE_TEXT_SIZE,
                deg.textSize,
                0.01f,
            )
            assertTrue("36 号字必须比旧版 26 大", num.textSize > 26f)
        }
    }

    @Test
    fun `数字组在栏位里水平且垂直严格居中`() {
        val cy = DockBarView.DOCK_HEIGHT / 2f
        for (style in listOf(Prefs.DOCK_STYLE_CLASSIC, Prefs.DOCK_STYLE_MINIMAL)) {
            val r = render(style = style)
            val num = r.events.only("24.5")
            val slot = r.slots.first { it.id == DockOrder.ITEM_TEMP_DRIVER }

            // 最终字号下重新量组宽（与绘制逻辑同口径）。
            val size = num.textSize
            val numW = boldPaint(size).measureText("24.5")
            val degW = boldPaint(DockTempTextLayout.DEGREE_TEXT_SIZE).measureText("°")
            val groupW = numW + degW
            assertEquals(
                "数字组左边界应严格水平居中（栏位中心 ${slot.centerX}，组宽 $groupW）",
                slot.centerX - groupW / 2f,
                num.x,
                0.01f,
            )

            val fm = boldPaint(size).fontMetrics
            val expectedBaseline = cy - (fm.ascent + fm.descent) / 2f
            assertEquals(
                "基线应按字体盒垂直居中（期望 $expectedBaseline，实际 ${num.y}）",
                expectedBaseline,
                num.y,
                0.01f,
            )
            // 字体盒中心就是胶囊中心：上下边到 cy 等距。
            val top = num.y + fm.ascent
            val bottom = num.y + fm.descent
            assertEquals("字体盒中心应为 $cy", cy, (top + bottom) / 2f, 0.01f)
        }
    }

    @Test
    fun `度数符号紧贴数字右缘并抬升到字顶附近`() {
        val r = render()
        val num = r.events.only("24.5")
        val deg = r.events.filter { it.text == "°" }.minByOrNull { it.x }!!
        val numW = boldPaint(num.textSize).measureText("24.5")
        assertEquals("° 应紧贴数字右缘", num.x + numW, deg.x, 0.01f)
        val expected = num.y - DockTempTextLayout.NUMBER_TEXT_SIZE * DockTempTextLayout.DEGREE_RISE_RATIO
        assertEquals(
            "° 基线应按数字字号比例抬升（期望 $expected，实际 ${deg.y}）",
            expected,
            deg.y,
            0.01f,
        )
        assertTrue("° 必须高于数字基线", deg.y < num.y)
        assertTrue("° 左缘不能回到数字左边", deg.x >= num.x + numW - 0.01f)
    }

    @Test
    fun `主驾与副驾各自在自己的栏位居中且数值正确`() {
        val r = render(driver = 24.5f, passenger = 18.0f)
        val driverNum = r.events.only("24.5")
        val passNum = r.events.only("18.0")
        val driverSlot = r.slots.first { it.id == DockOrder.ITEM_TEMP_DRIVER }
        val passSlot = r.slots.first { it.id == DockOrder.ITEM_TEMP_PASS }

        val driverW = boldPaint(driverNum.textSize).measureText("24.5") +
            boldPaint(DockTempTextLayout.DEGREE_TEXT_SIZE).measureText("°")
        val passW = boldPaint(passNum.textSize).measureText("18.0") +
            boldPaint(DockTempTextLayout.DEGREE_TEXT_SIZE).measureText("°")
        assertEquals("主驾数字应在主驾栏位居中", driverSlot.centerX - driverW / 2f, driverNum.x, 0.01f)
        assertEquals("副驾数字应在副驾栏位居中", passSlot.centerX - passW / 2f, passNum.x, 0.01f)
        assertTrue("两个栏位的中心应不同", abs(driverSlot.centerX - passSlot.centerX) > 1f)
    }

    @Test
    fun `自定义顺序把温区挪走后仍在新的栏位居中`() {
        // 把主驾温区拖到最右侧（第 16 位）——坐标由 DockOrder.layout 重新分配。
        val order = DockOrder.move(DockOrder.DEFAULT, DockOrder.DEFAULT.indexOf(DockOrder.ITEM_TEMP_DRIVER), DockOrder.DEFAULT.lastIndex)
        val r = render(order = order)
        val num = r.events.only("24.5")
        val slot = r.slots.first { it.id == DockOrder.ITEM_TEMP_DRIVER }
        val groupW = boldPaint(num.textSize).measureText("24.5") +
            boldPaint(DockTempTextLayout.DEGREE_TEXT_SIZE).measureText("°")
        assertEquals("换位置后仍应水平居中", slot.centerX - groupW / 2f, num.x, 0.01f)
        assertEquals("换位置后仍应垂直居中", 56f, num.y + boldPaint(num.textSize).fontMetrics.let { (it.ascent + it.descent) / 2f }, 0.01f)
    }

    @Test
    fun `± 命中区与按钮图形没有因为文字改动而移位`() {
        // 命中区是 private 的，直接用触摸行为验证：点击两端仍能改温度。
        val dock = DockBarView(ctx)
        dock.applyStyle(Prefs.DOCK_STYLE_CLASSIC)
        dock.applyOrder(DockOrder.DEFAULT)
        dock.bind(HvacState(tempDriver = 24.5f, tempPassenger = 23.0f))
        dock.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DockBarView.DOCK_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        dock.layout(0, 0, 1920, DockBarView.DOCK_HEIGHT)
        dock.draw(Canvas(Bitmap.createBitmap(1920, DockBarView.DOCK_HEIGHT, Bitmap.Config.ARGB_8888)))

        var delta = 0
        var zone = -1
        dock.onTemp = { z, d ->
            zone = z
            delta = d
        }
        val slot = DockOrder.layout(DockOrder.DEFAULT, 1920f).first { it.id == DockOrder.ITEM_TEMP_DRIVER }
        val cy = DockBarView.DOCK_HEIGHT / 2f
        val now = System.currentTimeMillis()
        // 减号命中区：胶囊最左端 56px 内任意一点。
        dock.onTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, slot.left + 4f, cy, 0))
        dock.onTouchEvent(android.view.MotionEvent.obtain(now, now + 20, android.view.MotionEvent.ACTION_UP, slot.left + 4f, cy, 0))
        ShadowLooper.idleMainLooper()
        assertEquals("左端点击应命中减号", -1, delta)
        assertEquals("左端点击应作用于主驾分区", 1, zone)

        delta = 0
        zone = -1
        // 加号命中区：胶囊最右端 56px 内任意一点。
        dock.onTouchEvent(android.view.MotionEvent.obtain(now + 100, now + 100, android.view.MotionEvent.ACTION_DOWN, slot.right - 4f, cy, 0))
        dock.onTouchEvent(android.view.MotionEvent.obtain(now + 100, now + 120, android.view.MotionEvent.ACTION_UP, slot.right - 4f, cy, 0))
        ShadowLooper.idleMainLooper()
        assertEquals("右端点击应命中加号", 1, delta)
        assertEquals("右端点击应作用于主驾分区", 1, zone)
    }
}
