package com.cardesk.launcher.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.cardesk.launcher.core.DockOrder
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.ui.shell.DockBarView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Dock 栏自定义拖动调整按钮与控件顺序单元测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class DockOrderTest {

    @Test
    fun 默认顺序排布在1920宽下对称贴齐且无重叠() {
        val slots = DockOrder.layout(DockOrder.DEFAULT, 1920f)
        assertEquals(13, slots.size)
        assertEquals(DockOrder.ITEM_BACK, slots.first().id)
        assertFalse(DockOrder.ITEM_AC in DockOrder.DEFAULT)
        assertFalse(DockOrder.ITEM_AUTO in DockOrder.DEFAULT)
        assertFalse(DockOrder.ITEM_DEFROST_F in DockOrder.DEFAULT)
        assertFalse(DockOrder.ITEM_DEFROST_R in DockOrder.DEFAULT)
        assertEquals(28f, slots.first().left, 0.5f)
        assertEquals(1920f - 28f, slots.last().right, 0.5f)
        for (i in 0 until slots.lastIndex) {
            assertTrue(
                "相邻控件不应重叠：${slots[i]} vs ${slots[i + 1]}",
                slots[i].right <= slots[i + 1].left + 0.1f,
            )
        }
    }

    @Test
    fun 归一化自动去重过滤非法ID并补齐缺失项() {
        val norm = DockOrder.normalize(listOf("media", "home", "media", "unknown_id"))
        assertEquals(17, norm.size)
        assertEquals(DockOrder.ITEM_MEDIA, norm[0])
        assertEquals(DockOrder.ITEM_HOME, norm[1])
        assertEquals(DockOrder.ALL.toSet(), norm.toSet())

        // 老版本保存的 16 项（不含 back）解析时自动把返回键补在最左侧
        val legacyCsv = DockOrder.ALL.filter { it != DockOrder.ITEM_BACK }.joinToString(",")
        val migrated = DockOrder.parse(legacyCsv)
        assertEquals(17, migrated.size)
        assertEquals(DockOrder.ITEM_BACK, migrated.first())
    }

    @Test
    fun 拖动媒体胶囊到最右侧后顺序更新并落盘且无振荡() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs(ctx).dockOrder = DockOrder.DEFAULT

        val dock = DockBarView(ctx)
        dock.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DockBarView.DOCK_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        dock.layout(0, 0, 1920, DockBarView.DOCK_HEIGHT)
        dock.draw(Canvas(Bitmap.createBitmap(1920, DockBarView.DOCK_HEIGHT, Bitmap.Config.ARGB_8888)))

        var mediaOpened = false
        dock.onMediaOpenApp = { mediaOpened = true }

        DockBarView.setReorderMode(ctx, true)
        try {
            val mediaSlot = DockOrder.layout(DockOrder.DEFAULT, 1920f).first { it.id == DockOrder.ITEM_MEDIA }
            val startX = mediaSlot.centerX
            val cy = DockBarView.DOCK_HEIGHT / 2f
            val now = System.currentTimeMillis()

            dock.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, startX, cy, 0))
            dock.onTouchEvent(MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_MOVE, 1750f, cy, 0))
            dock.onTouchEvent(MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, 1750f, cy, 0))
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("排序模式下拖动媒体胶囊不应误触发打开音乐 App", mediaOpened)
            assertEquals("媒体胶囊应移动到最右侧末尾", DockOrder.ITEM_MEDIA, dock.currentOrder().last())
            assertEquals("新顺序必须持久化到 Prefs", dock.currentOrder(), Prefs(ctx).dockOrder)

            // 恢复默认顺序
            DockBarView.resetOrder(ctx)
            assertEquals(DockOrder.DEFAULT, Prefs(ctx).dockOrder)
        } finally {
            DockBarView.setReorderMode(ctx, false)
        }
    }

    @Test
    fun 拖动调换后点击新位置按钮仍然精确命中原功能() {
        val ctx = RuntimeEnvironment.getApplication()
        // 把「首页」移到最右边，「返回」仍在最左边
        val homeIdx = DockOrder.DEFAULT.indexOf(DockOrder.ITEM_HOME)
        val custom = DockOrder.move(DockOrder.DEFAULT, homeIdx, DockOrder.DEFAULT.lastIndex)
        Prefs(ctx).dockOrder = custom

        val dock = DockBarView(ctx)
        dock.applyOrder(custom)
        dock.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DockBarView.DOCK_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        dock.layout(0, 0, 1920, DockBarView.DOCK_HEIGHT)
        dock.draw(Canvas(Bitmap.createBitmap(1920, DockBarView.DOCK_HEIGHT, Bitmap.Config.ARGB_8888)))

        var homeClicked = false
        var backClicked = false
        dock.onHome = { homeClicked = true }
        dock.onBack = { backClicked = true }

        val layout = DockOrder.layout(custom, 1920f)
        val homeSlot = layout.first { it.id == DockOrder.ITEM_HOME }
        val backSlot = layout.first { it.id == DockOrder.ITEM_BACK }
        val now = System.currentTimeMillis()
        dock.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, homeSlot.centerX, 56f, 0))
        dock.onTouchEvent(MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, homeSlot.centerX, 56f, 0))
        dock.onTouchEvent(MotionEvent.obtain(now + 100, now + 100, MotionEvent.ACTION_DOWN, backSlot.centerX, 56f, 0))
        dock.onTouchEvent(MotionEvent.obtain(now + 100, now + 130, MotionEvent.ACTION_UP, backSlot.centerX, 56f, 0))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("首页键挪到最右后点击新坐标应触发 onHome", homeClicked)
        assertTrue("最左侧返回键点击应触发 onBack", backClicked)
    }

    @Test
    fun 删除部分按键和控件后剩余项均匀间隔铺满整条Dock且可持久化与重新添加() {
        var order = DockOrder.ALL
        order = DockOrder.remove(order, DockOrder.ITEM_SPLIT)
        order = DockOrder.remove(order, DockOrder.ITEM_360)
        order = DockOrder.remove(order, DockOrder.ITEM_TEMP_PASS)
        order = DockOrder.remove(order, DockOrder.ITEM_DEFROST_R)
        order = DockOrder.remove(order, DockOrder.ITEM_QUICK1)

        assertEquals(DockOrder.ALL.size - 5, order.size)
        assertFalse(DockOrder.ITEM_SPLIT in order)
        assertFalse(DockOrder.ITEM_TEMP_PASS in order)

        // 持久化后再解析不自动补齐已删项
        val csv = DockOrder.toCsv(order)
        assertEquals(order, DockOrder.parse(csv))

        // 缺失项列表包含全部被删项
        val missing = DockOrder.missing(order)
        assertEquals(
            listOf(
                DockOrder.ITEM_SPLIT,
                DockOrder.ITEM_360,
                DockOrder.ITEM_TEMP_PASS,
                DockOrder.ITEM_DEFROST_R,
                DockOrder.ITEM_QUICK1,
            ),
            missing,
        )

        // 剩余项均匀间隔铺满 1920 宽 Dock（左贴 28，右贴 1892，每处相邻缝隙严格相等）
        val slots = DockOrder.layout(order, 1920f)
        assertEquals(order.size, slots.size)
        assertEquals(28f, slots.first().left, 0.5f)
        assertEquals(1920f - 28f, slots.last().right, 0.5f)
        val firstGap = slots[1].left - slots[0].right
        assertTrue("删减后缝隙应明显增大：$firstGap", firstGap > 20f)
        for (i in 1 until slots.lastIndex) {
            val gap = slots[i + 1].left - slots[i].right
            assertEquals("第 $i 处缝隙应与其他缝隙严格相等", firstGap, gap, 0.1f)
        }

        // 重新添加已删控件
        val readded = DockOrder.add(order, DockOrder.ITEM_TEMP_PASS)
        assertEquals(order.size + 1, readded.size)
        assertEquals(DockOrder.ITEM_TEMP_PASS, readded.last())
        assertFalse(DockOrder.ITEM_TEMP_PASS in DockOrder.missing(readded))

        // 仅剩 1 项时居中且不允许继续删除
        val single = listOf(DockOrder.ITEM_HOME)
        assertEquals(single, DockOrder.remove(single, DockOrder.ITEM_HOME))
        val singleSlots = DockOrder.layout(single, 1920f)
        assertEquals(1, singleSlots.size)
        assertEquals(1920f / 2f, singleSlots[0].centerX, 0.5f)
    }

    @Test
    fun 编辑态点击右上角删除角标会移除控件并触发回调() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs(ctx).dockOrder = DockOrder.DEFAULT

        val dock = DockBarView(ctx)
        dock.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DockBarView.DOCK_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        dock.layout(0, 0, 1920, DockBarView.DOCK_HEIGHT)

        var notifiedOrder: List<String>? = null
        DockBarView.onOrderChanged = { notifiedOrder = it }
        DockBarView.setReorderMode(ctx, true)
        try {
            dock.draw(Canvas(Bitmap.createBitmap(1920, DockBarView.DOCK_HEIGHT, Bitmap.Config.ARGB_8888)))
            val slot360 = DockOrder.layout(DockOrder.DEFAULT, 1920f).first { it.id == DockOrder.ITEM_360 }
            val badgeX = slot360.right - 2f
            val badgeY = DockBarView.DOCK_HEIGHT / 2f - 36f
            val now = System.currentTimeMillis()
            dock.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, badgeX, badgeY, 0))
            dock.onTouchEvent(MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, badgeX, badgeY, 0))
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("点击 360 删除角标后应从 Dock 移除", DockOrder.ITEM_360 in Prefs(ctx).dockOrder)
            assertEquals(Prefs(ctx).dockOrder, notifiedOrder)

            // 通过 addItem 添回
            DockBarView.addItem(ctx, DockOrder.ITEM_360)
            assertTrue("通过 addItem 应重新添加 360", DockOrder.ITEM_360 in Prefs(ctx).dockOrder)
        } finally {
            DockBarView.onOrderChanged = null
            DockBarView.setReorderMode(ctx, false)
            DockBarView.resetOrder(ctx)
        }
    }
}
