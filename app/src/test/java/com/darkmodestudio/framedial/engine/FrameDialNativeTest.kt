package com.darkmodestudio.framedial.engine

import org.junit.Assert.*
import org.junit.Test

class FrameDialNativeTest {
    @Test fun hashDirectionMatchesRust() {
        fun gray(v: Int): Int = (0xff shl 24) or (v shl 16) or (v shl 8) or v
        val ascending = IntArray(72) { gray(it % 9 * 25) }
        val descending = IntArray(72) { gray(255 - it % 9 * 25) }
        assertEquals(0L, FrameDialNative.dHash9x8Jvm(ascending))
        assertEquals(-1L, FrameDialNative.dHash9x8Jvm(descending))
    }

    @Test fun malformedGeometryReturnsSafely() {
        val pixels = IntArray(16)
        assertEquals(0.0, FrameDialNative.computeTenengradSafe(pixels, Int.MAX_VALUE, Int.MAX_VALUE, 0, 0, 8, 8), 0.0)
        assertEquals(0f, FrameDialNative.computeMeanMotionDiffSafe(pixels, pixels, Int.MAX_VALUE, Int.MAX_VALUE), 0f)
        assertNull(FrameDialNative.analyzeFrameMetricsSafe(pixels, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(0L, FrameDialNative.computeDHash9x8FromFrame(pixels, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test fun zeroPeakLimitReturnsEmpty() {
        assertTrue(FrameDialNative.selectPeaksSafe(longArrayOf(0), doubleArrayOf(5.0), 0, 0).isEmpty())
        assertTrue(FrameDialNative.selectUniquePeaksSafe(longArrayOf(0), doubleArrayOf(5.0), longArrayOf(0), 0, 0, 0).isEmpty())
    }
}
