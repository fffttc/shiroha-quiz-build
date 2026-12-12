package com.yiqiu.shirohaquiz.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class ShirohaAiClientSanitizeTest {
    @Test fun bookTitleWithMdSuffixIsKeptWhenHasChapterSection() {
        assertEquals(
            "〔药理学第4版-终稿·第一章 第一节〕",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔药理学第4版-终稿.md·第一章 第一节〕")
        )
    }

    @Test fun longBookTitleWithMdSuffixIsKeptWhenHasChapterSection() {
        assertEquals(
            "〔药理学第十版全书复习笔记·第四章 第二节〕",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔药理学第十版全书复习笔记.md·第四章 第二节〕")
        )
    }

    @Test fun bookTitleWithMdButNoChapterSectionBecomesPending() {
        assertEquals(
            "（出处待补）",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔某本书.md〕")
        )
    }

    @Test fun noMdSuffixIsKeptAsIs() {
        assertEquals(
            "〔药理学·第一章 第一节〕",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔药理学·第一章 第一节〕")
        )
    }

    @Test fun regularPharmacologyKnowledgeIsKept() {
        assertEquals(
            "〔常规药理知识〕",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔常规药理知识〕")
        )
    }

    @Test fun regularLearningKnowledgeIsKept() {
        assertEquals(
            "〔常规学科知识〕",
            ShirohaAiClient.sanitizeAnalysisOutcome("〔常规学科知识〕")
        )
    }

    @Test fun fakeLabelBecomesPending() {
        assertEquals(
            "（出处待补）（出处待补）",
            ShirohaAiClient.sanitizeAnalysisOutcome("（题库解析及常规药理知识）（出处待补）")
        )
    }
}
