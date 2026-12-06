package dev.min.code.ui.richtext

import androidx.compose.foundation.ExperimentalFoundationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalFoundationApi::class)
class SelectionAutoScrollTest {

    @Test
    fun `safe bounds account for top and bottom floating chrome insets`() {
        val bounds = computeSafeEdgeBounds(
            containerHeightPx = 2000f,
            topInsetPx = 180f,
            bottomInsetPx = 260f,
            edgeZonePx = 150f,
        )
        assertEquals(330f, bounds.safeTop, 0.01f)
        assertEquals(1590f, bounds.safeBottom, 0.01f)
        assertEquals(150f, bounds.effectiveZone, 0.01f)
    }

    @Test
    fun `safe bounds never invert on short split-screen viewports`() {
        val bounds = computeSafeEdgeBounds(
            containerHeightPx = 300f,
            topInsetPx = 120f,
            bottomInsetPx = 120f,
            edgeZonePx = 200f,
        )
        assertTrue("safeTop must not exceed safeBottom", bounds.safeTop <= bounds.safeBottom)
        assertTrue("effective zone must shrink proportionally", bounds.effectiveZone <= 60f * 0.35f + 0.01f)
    }

    @Test
    fun `velocity is zero in safe center and accelerates monotonically into top and bottom hot zones`() {
        val h = 2000f
        val top = 160f
        val bottom = 240f
        val zone = 160f
        val max = 1000f

        // Center safe zone -> 0
        assertEquals(0f, computeEdgeScrollVelocityPxPerSec(1000f, h, top, bottom, zone, max), 0.001f)
        assertEquals(0f, computeEdgeScrollVelocityPxPerSec(320f, h, top, bottom, zone, max), 0.001f)
        assertEquals(0f, computeEdgeScrollVelocityPxPerSec(1600f, h, top, bottom, zone, max), 0.001f)

        // Bottom hot zone -> positive (scroll content up), monotonically increasing
        val vBottomShallow = computeEdgeScrollVelocityPxPerSec(1620f, h, top, bottom, zone, max)
        val vBottomEdge = computeEdgeScrollVelocityPxPerSec(1760f, h, top, bottom, zone, max)
        val vBottomDeep = computeEdgeScrollVelocityPxPerSec(2000f, h, top, bottom, zone, max)
        assertTrue(vBottomShallow > 0f)
        assertTrue(vBottomEdge > vBottomShallow)
        assertTrue(vBottomDeep > vBottomEdge)
        assertEquals(max, vBottomDeep, 0.01f)

        // Top hot zone -> negative (scroll content down), monotonically more negative
        val vTopShallow = computeEdgeScrollVelocityPxPerSec(300f, h, top, bottom, zone, max)
        val vTopEdge = computeEdgeScrollVelocityPxPerSec(160f, h, top, bottom, zone, max)
        val vTopDeep = computeEdgeScrollVelocityPxPerSec(0f, h, top, bottom, zone, max)
        assertTrue(vTopShallow < 0f)
        assertTrue(vTopEdge < vTopShallow)
        assertTrue(vTopDeep < vTopEdge)
    }

    @Test
    fun `EdgeInsetBringIntoViewSpec triggers scroll before floating bottom input bar`() {
        val directions = mutableListOf<Int>()
        val spec = EdgeInsetBringIntoViewSpec(
            topInsetPx = { 160f },
            bottomInsetPx = { 240f },
            edgeZonePx = 160f,
            onEdgeTriggered = { directions += it },
        )
        // Safe zone: [320, 1600]
        assertEquals(0f, spec.calculateScrollDistance(offset = 600f, size = 40f, containerSize = 2000f), 0.01f)
        assertTrue(directions.isEmpty())

        // Dragged handle enters bottom hot zone right above bottom input bar (1660..1700)
        val downScroll = spec.calculateScrollDistance(offset = 1660f, size = 40f, containerSize = 2000f)
        assertEquals(100f, downScroll, 0.01f)
        assertEquals(listOf(1), directions)

        // Dragged handle enters top hot zone below top bar (250..290)
        val upScroll = spec.calculateScrollDistance(offset = 250f, size = 40f, containerSize = 2000f)
        assertEquals(-70f, upScroll, 0.01f)
        assertEquals(listOf(1, -1), directions)

        // Oversized rect spanning both edges -> 0 (avoid ping-pong)
        assertEquals(0f, spec.calculateScrollDistance(offset = 200f, size = 1600f, containerSize = 2000f), 0.01f)
    }
}
