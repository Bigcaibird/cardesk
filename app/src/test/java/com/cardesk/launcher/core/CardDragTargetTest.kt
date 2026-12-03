package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardDragTargetTest {

    @Test
    fun `finger entering the row hot zone wants row`() {
        val rowTop = 803f
        assertTrue(CardDragTarget.wantsRow(rowTop - CardDragTarget.ENTER_ABOVE_ROW, rowTop))
        assertTrue(CardDragTarget.wantsRow(rowTop, rowTop))
        assertFalse(CardDragTarget.wantsRow(rowTop - CardDragTarget.ENTER_ABOVE_ROW - 0.5f, rowTop))
        assertFalse(CardDragTarget.wantsRow(400f, rowTop))
    }

    @Test
    fun `row card leaves only after the full hysteresis lift`() {
        val rowTop = 803f
        val anchor = 878f
        // 相对抬升够了，但还在入行热区边缘（y=720）——不能出行。
        assertFalse(CardDragTarget.leavesRow(720f, anchor, rowTop))
        // 高出入行热区 24px 以上，并且相对抬够 158px —— 才出行。
        assertTrue(CardDragTarget.leavesRow(691f, anchor, rowTop))
        assertFalse(CardDragTarget.leavesRow(691.5f, anchor, rowTop))
        assertTrue(CardDragTarget.leavesRow(600f, anchor, rowTop))
    }

    @Test
    fun `card entering low in the hot zone must be lifted back out`() {
        val rowTop = 803f
        // 手指 740 入行，入行点记 740；抬到 691 只抬了 49px，还不算出行。
        assertFalse(CardDragTarget.leavesRow(691f, 740f, rowTop))
        assertTrue(CardDragTarget.leavesRow(582f, 740f, rowTop))
    }

    @Test
    fun `small card can be placed just above the row`() {
        val rowTop = 803f
        val maxTop = CardDragTarget.maxFreeTop(rowTop, 150f)
        assertEquals(645f, maxTop, 0.001f)
        assertEquals(645f, CardDragTarget.freeTopOrNull(645f, rowTop, 150f)!!, 0.001f)
        assertNull(CardDragTarget.freeTopOrNull(646f, rowTop, 150f))
    }

    @Test
    fun `tall card that would overlap the row falls back instead of jumping up`() {
        val rowTop = 803f
        val maxTop = CardDragTarget.maxFreeTop(rowTop, 380f)
        assertEquals(415f, maxTop, 0.001f)
        // 还在行边上松手 —— 不能硬 clamp 到 84/415，必须回退到行内。
        assertNull(CardDragTarget.freeTopOrNull(500f, rowTop, 380f))
        // 已经完整拖到行上方才允许自由摆放。
        assertEquals(415f, CardDragTarget.freeTopOrNull(415f, rowTop, 380f)!!, 0.001f)
        assertEquals(300f, CardDragTarget.freeTopOrNull(300f, rowTop, 380f)!!, 0.001f)
        // 超过顶部安全区仍然 clamp 回来。
        assertEquals(84f, CardDragTarget.freeTopOrNull(10f, rowTop, 380f)!!, 0.001f)
    }

    @Test
    fun `insertion index is the slot whose center is to the right`() {
        val bounds = listOf(0f to 100f, 120f to 220f, 240f to 340f)
        assertEquals(0, CardDragTarget.insertionIndex(-10f, bounds))
        assertEquals(0, CardDragTarget.insertionIndex(49f, bounds))
        assertEquals(1, CardDragTarget.insertionIndex(51f, bounds))
        assertEquals(2, CardDragTarget.insertionIndex(230f, bounds))
        assertEquals(3, CardDragTarget.insertionIndex(400f, bounds))
        assertEquals(0, CardDragTarget.insertionIndex(0f, emptyList()))
    }

    @Test
    fun `free x is clamped inside the content width`() {
        assertEquals(44f, CardDragTarget.clampX(-20f, 388f, 44f, 1876f), 0.001f)
        assertEquals(1488f, CardDragTarget.clampX(2000f, 388f, 44f, 1876f), 0.001f)
        assertEquals(600f, CardDragTarget.clampX(600f, 388f, 44f, 1876f), 0.001f)
    }
}
