package com.yiqiu.shirohaquiz.ui.components

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Unit tests for LaTeX regex patterns in LatexText.kt
 * Ensures all regex patterns compile correctly and behave as expected.
 * 
 * These tests prevent regressions like the PatternSyntaxException
 * that occurred when ICU-incompatible regex patterns were used.
 */
class LatexTextRegexTest {

    @Test
    fun `BARE_LATEX_CMD_PATTERN compiles`() {
        val p = BARE_LATEX_CMD_PATTERN
        println("PATTERN CMD: |$p|")
        Pattern.compile(p)
    }

    @Test
    fun `BARE_SUBSCRIPT_PATTERN compiles`() {
        val p = BARE_SUBSCRIPT_PATTERN
        println("PATTERN SUB: |$p|")
        Pattern.compile(p)
    }

    @Test
    fun `BARE_LATEX_MULTI_PATTERN compiles`() {
        val p = BARE_LATEX_MULTI_PATTERN
        println("PATTERN MULTI: |$p|")
        Pattern.compile(p, Pattern.COMMENTS)
    }

    @Test
    fun `diagnose all patterns`() {
        val patterns = listOf(
            Triple("CMD", BARE_LATEX_CMD_PATTERN, 0),
            Triple("SUB", BARE_SUBSCRIPT_PATTERN, 0),
            Triple("MULTI", BARE_LATEX_MULTI_PATTERN, Pattern.COMMENTS)
        )
        for ((name, p, flags) in patterns) {
            println("DIAG $name: |$p|")
            try {
                Pattern.compile(p, flags)
                println("DIAG $name: COMPILE OK")
            } catch (e: PatternSyntaxException) {
                println("DIAG $name: COMPILE FAIL - ${e.message}")
                throw e
            }
        }
    }

    @Test
    fun `BARE_LATEX_MULTI matches multi-brace commands`() {
        val pattern = Pattern.compile(BARE_LATEX_MULTI_PATTERN, Pattern.COMMENTS)
        
        // Should match \mathrm{H}_{1}
        assertTrue("Should match \\mathrm{H}_{1}", 
            pattern.matcher("\\mathrm{H}_{1}").find())
        
        // Should match \mathrm{ED}_{50}
        assertTrue("Should match \\mathrm{ED}_{50}", 
            pattern.matcher("\\mathrm{ED}_{50}").find())
        
        // Should match \mathrm{pK}_{a}
        assertTrue("Should match \\mathrm{pK}_{a}", 
            pattern.matcher("\\mathrm{pK}_{a}").find())
        
        // Should match \frac{a}{b}
        assertTrue("Should match \\frac{a}{b}", 
            pattern.matcher("\\frac{a}{b}").find())
        
        // Should match \sqrt{x}
        assertTrue("Should match \\sqrt{x}", 
            pattern.matcher("\\sqrt{x}").find())
        
        // Should match \mathrm{Na}_{2}\mathrm{CO}_{3} (multiple brace groups)
        assertTrue("Should match \\mathrm{Na}_{2}\\mathrm{CO}_{3}", 
            pattern.matcher("\\mathrm{Na}_{2}\\mathrm{CO}_{3}").find())
        
        // Should match \mathrm{H}_{1} with space before subscript
        assertTrue("Should match \\mathrm{H} _{1}", 
            pattern.matcher("\\mathrm{H} _{1}").find())
    }

    @Test
    fun `BARE_SUBSCRIPT matches subscript patterns`() {
        val pattern = Pattern.compile(BARE_SUBSCRIPT_PATTERN)
        
        // Should match H_{1}
        assertTrue("Should match H_{1}", pattern.matcher("H_{1}").find())
        
        // Should match H_{2}
        assertTrue("Should match H_{2}", pattern.matcher("H_{2}").find())
        
        // Should match B_{2}
        assertTrue("Should match B_{2}", pattern.matcher("B_{2}").find())
        
        // Should match H_{1} with space before subscript
        assertTrue("Should match H_{1} with space", pattern.matcher("H _{1}").find())
        
        // Should match B_{2} with space
        assertTrue("Should match B_{2} with space", pattern.matcher("B _{2}").find())
        
        // Should match Ca_{2+}
        assertTrue("Should match Ca_{2+}", pattern.matcher("Ca_{2+}").find())
    }

    @Test
    fun `BARE_LATEX_CMD matches LaTeX commands`() {
        val pattern = Pattern.compile(BARE_LATEX_CMD_PATTERN)
        
        // Should match \mathrm
        assertTrue("Should match \\mathrm", pattern.matcher("\\mathrm").find())
        
        // Should match \frac
        assertTrue("Should match \\frac", pattern.matcher("\\frac").find())
        
        // Should match \sqrt
        assertTrue("Should match \\sqrt", pattern.matcher("\\sqrt").find())
        
        // Should match \ce
        assertTrue("Should match \\ce", pattern.matcher("\\ce").find())
        
        // Should match \text
        assertTrue("Should match \\text", pattern.matcher("\\text").find())
        
        // Should match \mathit
        assertTrue("Should match \\mathit", pattern.matcher("\\mathit").find())
    }

    @Test
    fun `BARE_SUBSCRIPT does not match plain text`() {
        val pattern = Pattern.compile(BARE_SUBSCRIPT_PATTERN)
        
        // Should not match plain text without subscript
        assertFalse("Should not match plain text", pattern.matcher("激动组胺 受体").find())
        
        // Should not match text without subscript pattern
        assertFalse("Should not match plain text", pattern.matcher("Hello World").find())
    }

    @Test
    fun `BARE_LATEX_MULTI does not match plain text`() {
        val pattern = Pattern.compile(BARE_LATEX_MULTI_PATTERN, Pattern.COMMENTS)
        
        // Should not match plain text without LaTeX commands
        assertFalse("Should not match plain text", pattern.matcher("激动组胺 受体").find())
        
        // Should not match plain text without LaTeX commands
        assertFalse("Should not match plain text", pattern.matcher("Hello World").find())
    }

    @Test
    fun `BARE_LATEX_CMD does not match plain text`() {
        val pattern = Pattern.compile(BARE_LATEX_CMD_PATTERN)
        
        // Should not match plain text
        assertFalse("Should not match plain text", pattern.matcher("Hello World").find())
    }
}

/**
 * Pattern constants from LatexText.kt - MUST be kept in sync
 * If LatexText.kt patterns change, update these constants and run tests to verify
 */
