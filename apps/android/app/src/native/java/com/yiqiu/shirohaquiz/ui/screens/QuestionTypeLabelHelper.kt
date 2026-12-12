package com.yiqiu.shirohaquiz.ui.screens

import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionType

/** 「(N-M题共用备选答案)」B 型题题干标记，特征与 PracticeScreen.SHARED_ANSWER_RANGE_REGEX 一致（此处只读）。 */
internal val B_TYPE_SHARED_ANSWER_REGEX = Regex("[（(]\\s*(\\d+)\\s*[-–~]\\s*(\\d+)\\s*题共用备选答案\\s*[）)]")

/** 题型标签显示：B 型题（SINGLE 且题干命中共用备选答案正则）显示「共用备选答案」，其余不变。 */
fun questionTypeLabel(question: Question): String = when {
    question.type == QuestionType.SINGLE && B_TYPE_SHARED_ANSWER_REGEX.find(question.question) != null -> "共用备选答案"
    else -> when (question.type) {
        QuestionType.SINGLE -> "单选题"
        QuestionType.MULTIPLE -> "多选题"
        QuestionType.JUDGE -> "判断题"
        QuestionType.CLOZE -> "完形填空"
        QuestionType.BLANK -> "填空题"
        QuestionType.SHORT -> "简答题"
    }
}
