package com.litemusic.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 歌词滚动时长边界：单行、长距离、反向、行高异常等场景 */
class LyricMotionTest {

    @Test
    fun zeroDistance_usesMinimumDuration() {
        assertEquals(300L, LyricMotion.scrollDuration(0, 70))
    }

    @Test
    fun singleLineDistance_isSlightlyLongerThanMinimum() {
        assertEquals(330L, LyricMotion.scrollDuration(70, 70))
    }

    @Test
    fun fiveLines_scalesLinearly() {
        assertEquals(610L, LyricMotion.scrollDuration(350, 70))
    }

    @Test
    fun longJump_isCappedAtMaximum() {
        assertEquals(640L, LyricMotion.scrollDuration(700, 70))
    }

    @Test
    fun tinyDistance_staysAtMinimum() {
        assertEquals(300L, LyricMotion.scrollDuration(1, 70))
    }

    @Test
    fun negativeDistance_sameAsPositive() {
        assertEquals(
            LyricMotion.scrollDuration(350, 70),
            LyricMotion.scrollDuration(-350, 70),
        )
    }

    @Test
    fun zeroLineHeight_doesNotDivideByZero() {
        assertEquals(640L, LyricMotion.scrollDuration(350, 0))
    }
}
