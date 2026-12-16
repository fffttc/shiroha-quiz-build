package com.yiqiu.shirohaquiz.ui.text

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class LatexDisplayFormatterBoldTest {

    @Test
    fun boldKeywordRemovesMarkers() {
        assertEquals("关键词 普通文本",
            LatexDisplayFormatter.formatAnnotated("**关键词** 普通文本", Color.Red, Color.Blue, Color.Green, Color.Yellow).text)
    }

    @Test
    fun bracketNoChange() {
        assertEquals("见〔药理·第X章 第Y节〕",
            LatexDisplayFormatter.formatAnnotated("见〔药理·第X章 第Y节〕", Color.Red, Color.Blue, Color.Green, Color.Yellow).text)
    }

    @Test
    fun formulaStripsDollarsAndBoldAfter() {
        assertEquals("E=mc² 与 速率",
            LatexDisplayFormatter.formatAnnotated("\$E=mc^2\$ 与 **速率**", Color.Red, Color.Blue, Color.Green, Color.Yellow).text)
    }

    @Test
    fun plainTextUnchanged() {
        val src = "纯文本，无任何标记"
        assertEquals(src, LatexDisplayFormatter.formatAnnotated(src, Color.Red, Color.Blue, Color.Green, Color.Yellow).text)
    }
}
