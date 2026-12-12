package com.yiqiu.shirohaquiz.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptPlaceholdersTest {

    @Test
    fun `render 返回原样当无占位符`() {
        val template = "这是一段普通文本"
        val result = PromptPlaceholders.render(template, emptyMap())
        assertEquals("这是一段普通文本", result)
    }

    @Test
    fun `render 五个占位符全替换`() {
        val template = "题干：{题干} 选项：{选项} 答案：{正确答案} 作答：{你的作答} 片段：{知识片段}"
        val values = mapOf("题干" to "问题1", "选项" to "A,B,C", "正确答案" to "A", "你的作答" to "答错", "知识片段" to "知识点")
        val result = PromptPlaceholders.render(template, values)
        assertEquals("题干：问题1 选项：A,B,C 答案：A 作答：答错 片段：知识点", result)
    }

    @Test
    fun `render 缺值保留原样`() {
        val template = "题干：{题干} 选项：{选项}"
        val values = mapOf("题干" to "问题1")
        val result = PromptPlaceholders.render(template, values)
        assertEquals("题干：问题1 选项：{选项}", result)
    }

    @Test
    fun `render 重复占位符全替换`() {
        val template = "题干：{题干} 和 {题干} 都一样"
        val values = mapOf("题干" to "问题1")
        val result = PromptPlaceholders.render(template, values)
        assertEquals("题干：问题1 和 问题1 都一样", result)
    }

    @Test
    fun `hasPlaceholder 识别占位符`() {
        assertTrue(PromptPlaceholders.hasPlaceholder("题目：{题干}"))
        assertTrue(PromptPlaceholders.hasPlaceholder("选项：{选项}"))
        assertTrue(PromptPlaceholders.hasPlaceholder("答案：{正确答案}"))
        assertTrue(PromptPlaceholders.hasPlaceholder("作答：{你的作答}"))
        assertTrue(PromptPlaceholders.hasPlaceholder("片段：{知识片段}"))
        assertFalse(PromptPlaceholders.hasPlaceholder("这是纯文本"))
    }
}