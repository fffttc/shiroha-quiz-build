package com.yiqiu.shirohaquiz.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖「未包裹 LaTeX 自动识别」的行为：
 * 题库里大量文本没有 $...$ 包裹（如 \alpha_1 受体、\mathbb{N}_{M} 受体、K_a^{HA}），
 * 这些必须被识别为 Formula 段，否则界面会原样显示反斜杠。
 */
class LatexBareWrapTest {

    private fun formulas(raw: String): List<String> =
        splitLatex(raw).filterIsInstance<Segment.Formula>().map { it.tex }

    @Test
    fun `alpha with single char subscript is recognized`() {
        val f = formulas("\\alpha_1 受体")
        assertEquals(listOf("\\alpha_1"), f)
    }

    @Test
    fun `mathbb with braced subscript is recognized`() {
        val f = formulas("\\mathbb{N}_{M} 受体")
        assertTrue("实际: $f", f.any { it.contains("mathbb") && it.contains("{M}") })
    }

    @Test
    fun `bare sub and superscript without command is recognized`() {
        val f = formulas("K_a^{HA}")
        assertTrue("实际: $f", f.any { it.contains("K_a") && it.contains("{HA}") })
    }

    @Test
    fun `power of ten is recognized`() {
        val f = formulas("浓度 10^{-3} mol/L")
        assertTrue("实际: $f", f.any { it.contains("10") && it.contains("^{-3}") })
    }

    @Test
    fun `already wrapped formula is not double wrapped`() {
        val f = formulas("\$1/\\sqrt{2}\$ 倍")
        assertEquals(1, f.size)
        assertTrue("实际: $f", f[0].startsWith("1/\\sqrt{2}"))
    }

    @Test
    fun `plain chinese text stays plain`() {
        val segs = splitLatex("本题考察受体阻断药的作用机制")
        assertTrue(segs.all { it is Segment.Plain })
    }

    @Test
    fun `mathrm with subscript is recognized`() {
        val f = formulas("激动 \\mathrm{H}_{1} 受体")
        assertTrue("实际: $f", f.any { it.contains("mathrm") })
    }

    @Test
    fun `formula does not swallow following chinese`() {
        val f = formulas("\\beta_2 受体激动")
        assertTrue("实际: $f", f.isNotEmpty())
        assertTrue("不应吞掉汉字: $f", f.none { it.contains("受") || it.contains("体") })
    }

    @Test
    fun `alpha with brace subscript is recognized`() {
        val f = formulas("\\alpha_{2}受体")
        assertEquals(listOf("\\alpha_{2}"), f)
    }

    @Test
    fun `K without superscript stays LaTeX`() {
        val f = formulas("K_a")
        assertEquals(listOf("K_a"), f)
    }

    @Test
    fun `mathbb with brace subscript is recognized`() {
        val f = formulas("\\mathbb{H}_{1}")
        assertEquals(listOf("\\mathbb{H}_{1}"), f)
    }

    @Test
    fun `plain identifier with underscore stays plain`() {
        val f = formulas("file_name")
        assertTrue(f.isEmpty())
    }

    @Test
    fun `two-char subscript Ca with plus is recognized as LaTeX`() {
        val f = formulas("Ca_{2+}")
        assertEquals(listOf("Ca_{2+}"), f)
    }

    @Test
    fun `GABA with braced subscript is recognized (4-char base)`() {
        val f = formulas("GABA_{A} 受体")
        assertEquals(listOf("GABA_{A}"), f)
    }

    @Test
    fun `Greek alpha with braced subscript is recognized`() {
        val f = formulas("α_{2} 受体")
        assertEquals(listOf("α_{2}"), f)
    }

    @Test
    fun `M with braced subscript regression`() {
        val f = formulas("M_{1} 受体")
        assertEquals(listOf("M_{1}"), f)
    }

    @Test
    fun `H with braced subscript regression`() {
        val f = formulas("H_{1} 受体")
        assertEquals(listOf("H_{1}"), f)
    }

    @Test
    fun `bare superscript is recognized`() {
        val f = formulas("x^{2} 测试")
        assertEquals(listOf("x^{2}"), f)
    }

    @Test
    fun `mixed rendering dollar sqrt not double wrapped`() {
        val f = formulas("\$1/\\sqrt{2}\$ 倍")
        assertEquals(1, f.size)
        assertTrue("实际: $f", f[0].startsWith("1/\\sqrt{2}"))
        // The already-wrapped $...$ should not produce literal _{ in the formula segment
        assertTrue("公式段不应含字面 _{ : ${f[0]}", !f[0].contains("_{"))
    }
}
