package com.yiqiu.shirohaquiz.ai

object PromptPlaceholders {

    const val STEM = "{题干}"
    const val OPTIONS = "{选项}"
    const val ANSWER = "{正确答案}"
    const val USER_ANSWER = "{你的作答}"
    const val SNIPPETS = "{知识片段}"

    fun render(template: String, values: Map<String, String>): String {
        var result = template
        for ((key, value) in values) {
            val placeholder = "{$key}"
            if (placeholder in result) {
                result = result.replace(placeholder, value)
            }
        }
        return result
    }

    fun hasPlaceholder(text: String): Boolean {
        val placeholders = listOf(STEM, OPTIONS, ANSWER, USER_ANSWER, SNIPPETS)
        return placeholders.any { text.contains(it) }
    }

    fun buildValues(stem: String? = null, options: String? = null, answer: String? = null, userAnswer: String? = null, snippets: String? = null): Map<String, String> {
        val result = mutableMapOf<String, String>()
        if (stem != null && stem.isNotEmpty()) {
            result["题干"] = stem
        }
        if (options != null && options.isNotEmpty()) {
            result["选项"] = options
        }
        if (answer != null && answer.isNotEmpty()) {
            result["正确答案"] = answer
        }
        if (userAnswer != null && userAnswer.isNotEmpty()) {
            result["你的作答"] = userAnswer
        }
        if (snippets != null && snippets.isNotEmpty()) {
            result["知识片段"] = snippets
        }
        return result
    }
}