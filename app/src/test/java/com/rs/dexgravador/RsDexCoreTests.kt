package com.rs.dexgravador

import com.rs.dexgravador.model.ResolutionPreset
import com.rs.dexgravador.overlay.AnnotationGeometry
import com.rs.dexgravador.overlay.AnnotationHistory
import com.rs.dexgravador.overlay.AnnotationItem
import com.rs.dexgravador.overlay.Vec2
import com.rs.dexgravador.recording.PcmMixer
import com.rs.dexgravador.util.DisplayHelper
import com.rs.dexgravador.util.FormatUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RsDexCoreTests {

    @Test
    fun encoderDimensions_preservesAspectAndIsEven() {
        // 1920x1080 DeX monitor at AUTO stays 1920x1080
        assertEquals(1920 to 1080, DisplayHelper.computeEncoderDimensions(1920, 1080, ResolutionPreset.AUTO))

        // 1920x1080 DeX monitor at 720p scales cleanly to 1280x720
        assertEquals(1280 to 720, DisplayHelper.computeEncoderDimensions(1920, 1080, ResolutionPreset.HD_720))

        // 4K monitor at AUTO caps short side at 1440p
        val (w4k, h4k) = DisplayHelper.computeEncoderDimensions(3840, 2160, ResolutionPreset.AUTO)
        assertEquals(2560, w4k)
        assertEquals(1440, h4k)

        // Odd input dimensions always round to even numbers
        val (wo, ho) = DisplayHelper.computeEncoderDimensions(1081, 2403, ResolutionPreset.AUTO)
        assertEquals(0, wo % 2)
        assertEquals(0, ho % 2)

        // Lower resolution is never upscaled when preset is higher
        assertEquals(1280 to 720, DisplayHelper.computeEncoderDimensions(1280, 720, ResolutionPreset.QHD_1440))
    }

    @Test
    fun arrowHead_producesTwoSymmetricWings() {
        val start = Vec2(0f, 0f)
        val end = Vec2(100f, 0f)
        val (left, right) = AnnotationGeometry.computeArrowHead(start, end, 30f)

        assertTrue(left.x < end.x)
        assertTrue(right.x < end.x)
        assertTrue(abs(left.x - right.x) < 0.01f)
        assertTrue(abs(left.y + right.y) < 0.01f)
    }

    @Test
    fun hitTesting_detectsShapesAccurately() {
        val line = AnnotationItem.Line(Vec2(0f, 0f), Vec2(100f, 0f), 0xFFFF0000.toInt(), 6f)
        assertTrue(AnnotationGeometry.hitsItem(line, Vec2(50f, 4f), 16f))
        assertFalse(AnnotationGeometry.hitsItem(line, Vec2(50f, 80f), 16f))

        val circle = AnnotationItem.Circle(Vec2(0f, 0f), Vec2(100f, 100f), 0xFF00FF00.toInt(), 6f, filled = false)
        assertTrue(AnnotationGeometry.hitsItem(circle, Vec2(100f, 50f), 16f))
        assertFalse(AnnotationGeometry.hitsItem(circle, Vec2(50f, 50f), 16f))

        val filledCircle = circle.copy(filled = true)
        assertTrue(AnnotationGeometry.hitsItem(filledCircle, Vec2(50f, 50f), 16f))

        val rect = AnnotationItem.Rectangle(Vec2(10f, 10f), Vec2(110f, 90f), 0xFF0000FF.toInt(), 6f, filled = false)
        assertTrue(AnnotationGeometry.hitsItem(rect, Vec2(60f, 10f), 14f))
        assertFalse(AnnotationGeometry.hitsItem(rect, Vec2(60f, 50f), 14f))

        val text = AnnotationItem.TextLabel(Vec2(20f, 100f), "DeX", 0xFFFFFFFF.toInt(), 8f)
        assertTrue(AnnotationGeometry.hitsItem(text, Vec2(40f, 85f), 12f))
        assertFalse(AnnotationGeometry.hitsItem(text, Vec2(500f, 500f), 12f))
    }

    @Test
    fun annotationHistory_undoRedoEraseClearWork() {
        val history = AnnotationHistory(maxSteps = 10)
        val item1 = AnnotationItem.Line(Vec2(0f, 0f), Vec2(100f, 0f), 1, 6f)
        val item2 = AnnotationItem.Arrow(Vec2(0f, 50f), Vec2(100f, 50f), 2, 6f)

        history.addItem(item1)
        history.addItem(item2)
        assertEquals(2, history.items.size)
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)

        assertTrue(history.undo())
        assertEquals(1, history.items.size)
        assertTrue(history.canRedo)

        assertTrue(history.redo())
        assertEquals(2, history.items.size)

        assertTrue(history.eraseAt(Vec2(50f, 50f), 20f))
        assertEquals(1, history.items.size)

        assertTrue(history.clearAll())
        assertEquals(0, history.items.size)

        assertTrue(history.undo())
        assertEquals(1, history.items.size)
    }

    @Test
    fun pcmMixer_clampsWithoutOverflow() {
        // Two max positive 16-bit samples: 32767
        val a = byteArrayOf(0xFF.toByte(), 0x7F.toByte())
        val b = byteArrayOf(0xFF.toByte(), 0x7F.toByte())
        val mixed = PcmMixer.mix16BitPcm(a, a.size, b, b.size, 1f, 1f)
        val sample = (mixed[1].toInt() shl 8) or (mixed[0].toInt() and 0xFF)
        assertEquals(Short.MAX_VALUE.toInt(), sample)

        val stereo = PcmMixer.monoToStereo(a, a.size)
        assertEquals(4, stereo.size)
        assertEquals(a[0], stereo[0])
        assertEquals(a[1], stereo[1])
        assertEquals(a[0], stereo[2])
        assertEquals(a[1], stereo[3])
    }

    @Test
    fun formatUtils_formatsTimerAndSizes() {
        assertEquals("00:00", FormatUtils.formatElapsed(0L))
        assertEquals("01:05", FormatUtils.formatElapsed(65_000L))
        assertEquals("01:01:01", FormatUtils.formatElapsed(3_661_000L))
        assertEquals("512 B", FormatUtils.formatFileSize(512L))
    }
}
