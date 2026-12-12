package com.yiqiu.shirohaquiz.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class QuestionImageComponentsSizeTest {
    private val TOLERANCE = 0.001f

    @Test
    fun imageWidthFillsContainerWidthWhenHeightNotCapped() {
        // 容器宽度 1080，图片 1000×1000，maxPreviewHeight 2000（不触发高度上限）
        val (w, h) = computeImageSize(1080.dp, 1000, 1000, 2000.dp)
        assertEquals(1080f, w.value, TOLERANCE) // 宽度应等于容器宽度（按容器宽度自适应）
        assertEquals(1080f, h.value, TOLERANCE) // 正方形：高度等于宽度
    }

    @Test
    fun imageWidthFillsContainerWidthWhenHeightCapped() {
        // 容器宽度 1080，图片 1000×2000（高图），maxPreviewHeight 500（触发高度上限）
        // desiredHeight = 1080 / 0.5 = 2160 > 500 → 高度被 cap 到 500，宽度仍应等于容器宽度
        val (w, h) = computeImageSize(1080.dp, 1000, 2000, 500.dp)
        assertEquals(1080f, w.value, TOLERANCE) // 宽度应仍等于容器宽度（比例 1.0，不显示过小）
        assertEquals(500f, h.value, TOLERANCE)  // 高度被 cap 到 maxPreviewHeight
    }

    @Test
    fun wideImageStaysWithinMaxPreviewHeight() {
        // 容器宽度 1080，图片 2000×1000（宽图），maxPreviewHeight 2000
        val (w, h) = computeImageSize(1080.dp, 2000, 1000, 2000.dp)
        assertEquals(1080f, w.value, TOLERANCE)
        assertEquals(540f, h.value, TOLERANCE) // 高度按比例缩小
    }
}
