package com.yiqiu.shirohaquiz.state

import com.yiqiu.shirohaquiz.importer.model.Option
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionType
import com.yiqiu.shirohaquiz.ui.components.PracticeAnswerSheetEntry
import com.yiqiu.shirohaquiz.ui.components.PracticeAnswerSheetStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuizRepositoryLogicTest {

    @Test
    fun `filterAnswerSheetWrongOnly should return only INCORRECT entries`() {
        val entries = listOf(
            PracticeAnswerSheetEntry(0, 1, false, PracticeAnswerSheetStatus.CORRECT, true, "第 1 题"),
            PracticeAnswerSheetEntry(1, 2, false, PracticeAnswerSheetStatus.INCORRECT, true, "第 2 题"),
            PracticeAnswerSheetEntry(2, 3, false, PracticeAnswerSheetStatus.CORRECT, true, "第 3 题"),
            PracticeAnswerSheetEntry(3, 4, false, PracticeAnswerSheetStatus.INCORRECT, true, "第 4 题"),
            PracticeAnswerSheetEntry(4, 5, false, PracticeAnswerSheetStatus.UNANSWERED, true, "第 5 题"),
        )

        val wrongOnly = QuizRepository.filterAnswerSheetWrongOnly(entries)

        assertEquals(2, wrongOnly.size)
        assertTrue(wrongOnly.all { it.status == PracticeAnswerSheetStatus.INCORRECT })
        assertEquals(listOf(2, 4), wrongOnly.map { it.number })
    }

    @Test
    fun `filterAnswerSheetWrongOnly empty list returns empty`() {
        val result = QuizRepository.filterAnswerSheetWrongOnly(emptyList())
        assertTrue(result.isEmpty())
    }

    @Test
    fun `filterAnswerSheetWrongOnly no wrong returns empty`() {
        val entries = listOf(
            PracticeAnswerSheetEntry(0, 1, false, PracticeAnswerSheetStatus.CORRECT, true, "第 1 题"),
            PracticeAnswerSheetEntry(1, 2, false, PracticeAnswerSheetStatus.CORRECT, true, "第 2 题"),
        )
        val result = QuizRepository.filterAnswerSheetWrongOnly(entries)
        assertTrue(result.isEmpty())
    }

    @Test
    fun `filterAnswerSheetWrongOnly all wrong returns all`() {
        val entries = listOf(
            PracticeAnswerSheetEntry(0, 1, false, PracticeAnswerSheetStatus.INCORRECT, true, "第 1 题"),
            PracticeAnswerSheetEntry(1, 2, false, PracticeAnswerSheetStatus.INCORRECT, true, "第 2 题"),
        )
        val result = QuizRepository.filterAnswerSheetWrongOnly(entries)
        assertEquals(2, result.size)
    }

    @Test
    fun `sortByTypeRank stable sort SINGLE then JUDGE then MULTIPLE`() {
        val single1 = Question(id = "q1", number = "1", type = QuestionType.SINGLE, question = "s1", options = emptyList(), answer = listOf("A"))
        val multi1 = Question(id = "q2", number = "2", type = QuestionType.MULTIPLE, question = "m1", options = emptyList(), answer = listOf("A", "B"))
        val judge1 = Question(id = "q3", number = "3", type = QuestionType.JUDGE, question = "j1", options = emptyList(), answer = listOf("A"))
        val single2 = Question(id = "q4", number = "4", type = QuestionType.SINGLE, question = "s2", options = emptyList(), answer = listOf("A"))

        val input = listOf(multi1, single1, judge1, single2) // MULTIPLE, SINGLE, JUDGE, SINGLE

        val sorted = input.sortedBy { QuizRepository.QUESTION_TYPE_RANK[it.type] ?: 9 }

        assertEquals(QuestionType.SINGLE, sorted[0].type)
        assertEquals(QuestionType.SINGLE, sorted[1].type)
        assertEquals(QuestionType.JUDGE, sorted[2].type)
        assertEquals(QuestionType.MULTIPLE, sorted[3].type)
        // Verify stable sort: first SINGLE (single1) comes before second SINGLE (single2)
        assertEquals("q1", sorted[0].id)
        assertEquals("q4", sorted[1].id)
    }

    @Test
    fun `sortByTypeRank JUDGE before CLOZE before BLANK`() {
        val cloze = Question(id = "q1", number = "1", type = QuestionType.CLOZE, question = "c1", options = emptyList(), answer = listOf("A"))
        val blank = Question(id = "q2", number = "2", type = QuestionType.BLANK, question = "b1", options = emptyList(), answer = listOf("A"))
        val judge = Question(id = "q3", number = "3", type = QuestionType.JUDGE, question = "j1", options = emptyList(), answer = listOf("A"))

        val input = listOf(cloze, blank, judge)
        val sorted = input.sortedBy { QuizRepository.QUESTION_TYPE_RANK[it.type] ?: 9 }

        // JUDGE(15) sorts before CLOZE(30), CLOZE before BLANK(35)
        assertEquals(QuestionType.JUDGE, sorted[0].type)
        assertEquals(QuestionType.CLOZE, sorted[1].type)
        assertEquals(QuestionType.BLANK, sorted[2].type)
        // Verify stable sort preserves input order within each type
        assertEquals("q3", sorted[0].id)
        assertEquals("q1", sorted[1].id)
        assertEquals("q2", sorted[2].id)
    }

    @Test
    fun `sortByTypeRank SHORT is last`() {
        val short = Question(id = "q1", number = "1", type = QuestionType.SHORT, question = "s1", options = emptyList(), answer = listOf("A"))
        val single = Question(id = "q2", number = "2", type = QuestionType.SINGLE, question = "s2", options = emptyList(), answer = listOf("A"))

        val input = listOf(short, single)
        val sorted = input.sortedBy { QuizRepository.QUESTION_TYPE_RANK[it.type] ?: 9 }

        assertEquals(QuestionType.SINGLE, sorted[0].type)
        assertEquals(QuestionType.SHORT, sorted[1].type)
    }

    @Test
    fun `filterAnswerSheetWrongOnly preserves order`() {
        val entries = listOf(
            PracticeAnswerSheetEntry(0, 1, false, PracticeAnswerSheetStatus.INCORRECT, true, "判断第 1 题"),
            PracticeAnswerSheetEntry(1, 2, false, PracticeAnswerSheetStatus.CORRECT, true, "第 2 题"),
            PracticeAnswerSheetEntry(2, 3, false, PracticeAnswerSheetStatus.INCORRECT, true, "判断第 3 题"),
        )
        val result = QuizRepository.filterAnswerSheetWrongOnly(entries)
        assertEquals(listOf(1, 3), result.map { it.number })
    }

    @Test
    fun `sortByTypeRank B型题单独成组在单选与多选之间`() {
        val single = Question(id = "q1", number = "1", type = QuestionType.SINGLE, question = "普通单选题干", options = emptyList(), answer = listOf("A"))
        val bType = Question(id = "q2", number = "2", type = QuestionType.SINGLE, question = "（1~4题共用备选答案）B型题干", options = emptyList(), answer = listOf("A"))
        val multi = Question(id = "q3", number = "3", type = QuestionType.MULTIPLE, question = "多选题干", options = emptyList(), answer = listOf("A", "B"))

        val input = listOf(multi, single, bType)
        val sorted = QuizRepository.sortByTypeRank(input) { it }

        assertEquals(QuestionType.SINGLE, sorted[0].type)
        assertEquals("q1", sorted[0].id)
        assertEquals(QuestionType.SINGLE, sorted[1].type)
        assertEquals("q2", sorted[1].id)
        assertTrue(sorted[1].question.contains("共用备选答案"))
        assertEquals(QuestionType.MULTIPLE, sorted[2].type)
        assertEquals("q3", sorted[2].id)
    }

    // @Test
// fun `dedupeQuestions 完全重复应合并为一题`() {
//     val q1 = Question(id = "a", number = "1", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项A"), Option("B", "选项B")), answer = listOf("A"))
//     val q2 = Question(id = "b", number = "2", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项A"), Option("B", "选项B")), answer = listOf("A"))
//     val result = QuizRepository.dedupeQuestions(listOf(q1, q2))
//     assertEquals(1, result.size)
// }
//
// @Test
// fun `dedupeQuestions 题干相同答案不同不应合并`() {
//     val q1 = Question(id = "a", number = "1", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项A"), Option("B", "选项B")), answer = listOf("A"))
//     val q2 = Question(id = "b", number = "2", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项A"), Option("B", "选项B")), answer = listOf("B"))
//     val result = QuizRepository.dedupeQuestions(listOf(q1, q2))
//     assertEquals(2, result.size)
// }
//
// @Test
// fun `dedupeQuestions 题干相同选项不同不应合并`() {
//     val q1 = Question(id = "a", number = "1", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项A"), Option("B", "选项B")), answer = listOf("A"))
//     val q2 = Question(id = "b", number = "2", type = QuestionType.SINGLE, question = "题干", options = listOf(Option("A", "选项X"), Option("B", "选项Y")), answer = listOf("A"))
//     val result = QuizRepository.dedupeQuestions(listOf(q1, q2))
//     assertEquals(2, result.size)
// }
}
