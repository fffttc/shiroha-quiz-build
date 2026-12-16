package com.yiqiu.shirohaquiz.ai

import com.yiqiu.shirohaquiz.importer.model.MultiBlankSupport
import com.yiqiu.shirohaquiz.importer.model.Option
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionImage
import com.yiqiu.shirohaquiz.importer.model.QuestionType
import com.yiqiu.shirohaquiz.importer.parser.AnswerTokenParser
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import android.content.Context
import java.net.UnknownHostException
import java.util.LinkedHashSet
import java.util.concurrent.TimeUnit
import android.util.Log
import kotlin.text.Regex
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource

// 七状态机：idle → streaming → json_buffering → waiting_done → done / error / failed
private enum class StreamState {
    IDLE, STREAMING, JSON_BUFFERING, WAITING_DONE, DONE, ERROR, FAILED
}

private const val DEFAULT_AI_TIMEOUT_SECONDS = 480

/** 临时诊断：最近一次 extractJsonObjectOrNull 命中哪一级（1/2/3，null=全部失败）。 */
private var lastExtractStep: Int? = null

private fun renderSingleQuestionPrompt(
    systemPrompt: String,
    question: Question,
    userAnswer: List<String>,
    knowledgeSnippets: List<String>
): String {
    // 兼容两代模板：旧模板用单括号中文 {题干}/{知识片段}，v3 模板用双括号英文 {{question}}/{{snippets}}。
    // 两种占位符都不存在才早退——否则 v3 模板会被原样返回，知识片段从没进提示词。
    val hasCn = systemPrompt.contains("{题干}") || systemPrompt.contains("{选项}") ||
        systemPrompt.contains("{正确答案}") || systemPrompt.contains("{你的作答}") ||
        systemPrompt.contains("{知识片段}")
    val hasEn = systemPrompt.contains("{{question}}") || systemPrompt.contains("{{snippets}}") ||
        systemPrompt.contains("{{optionsJson}}") || systemPrompt.contains("{{answer}}")
    if (!hasCn && !hasEn) return systemPrompt
    val snippetsText = knowledgeSnippets.joinToString("\n\n")
    val values = mapOf(
        "题干" to question.question,
        "选项" to question.options.joinToString(separator = "\n") { "${it.key}. ${it.text}" },
        "正确答案" to question.answer.joinToString(", "),
        "你的作答" to userAnswer.joinToString(", "),
        "知识片段" to snippetsText
    )
    var result = systemPrompt
    for ((key, value) in values) {
        val placeholder = "{$key}"
        if (placeholder in result) result = result.replace(placeholder, value)
    }
    // v3 模板的双括号英文占位符
    val optionsJson = question.options.joinToString(separator = "\n") { "${it.key}. ${it.text}" }
    val valuesEn = mapOf(
        "question" to question.question,
        "optionsJson" to optionsJson,
        "options" to optionsJson,
        "answer" to question.answer.joinToString(", "),
        "userAnswer" to userAnswer.joinToString(", "),
        "snippets" to snippetsText,
        "type" to question.type.name,
        "chapter" to question.category.orEmpty(),
        "questionId" to question.id
    )
    for ((key, value) in valuesEn) {
        result = result.replace("{{$key}}", value)
    }
    return result
}

data class AiReviewSuggestion(
    val questionId: String,
    val status: String,
    val issueTypes: List<String>,
    val reason: String,
    val suggestion: String,
    val suggestedType: String?,
    val suggestedAnswer: List<String>,
    val suggestedQuestion: String?,
    val suggestedOptions: List<Option>,
    val suggestedAnalysis: String?,
    val riskLevel: String,
    val canApply: Boolean,
    val needHumanReview: Boolean,
    val confidence: Double
)

data class AiAnalysisSuggestion(
    val questionId: String,
    val analysis: String,
    val needHumanReview: Boolean,
    val confidence: Double
)

data class AiSingleQuestionAnalysis(
    val questionId: String,
    val suggestedAnswer: String,
    val matchesLocalAnswer: Boolean?,
    val analysis: String,
    val confidence: String,
    val needsReview: Boolean,
    val warning: String,
    /** 结构化字段缺失（JSON 解析失败/截断降级）：UI 不得渲染参考答案、置信度、需审核等占位行。 */
    val structuredMissing: Boolean = false,
    /** 响应被长度截断（finish_reason=length）：UI 提示语需体现。 */
    val truncated: Boolean = false
)

data class AiSingleQuestionConversationMessage(
    val role: String,
    val content: String
)

data class AiSingleQuestionFollowUpResult(
    val reply: String,
    val revisedAnalysis: String,
    val confidence: String,
    val needsReview: Boolean,
    val warning: String
)

data class AiRefactorResult(
    val mode: String,
    val cleanedText: String?,
    val cleanedAnswerText: String?,
    val questions: List<Question>,
    val notes: List<String>,
    val structuredUsable: Boolean = false,
    val structuredValidationIssues: List<String> = emptyList(),
    val usedCleanTextFallback: Boolean = false
)

object ShirohaAiClient {
    fun testConnection(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): String {
        validateConfig(apiBaseUrl, apiKey, modelName)
        val content = requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = "你是 Shiroha Quiz 的接口连通性测试助手，只返回简短确认。",
            userPayload = "请只回复 JSON：{\"ok\":true,\"message\":\"connected\"}",
            timeoutSeconds = timeoutSeconds.coerceIn(15, 180),
            maxTokens = 64
        )
        return if (content.isBlank()) "连接成功。" else "连接成功：${content.take(40)}"
    }

    fun reviewQuestions(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        questions: List<Question>,
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): List<AiReviewSuggestion> {
        validateConfig(apiBaseUrl, apiKey, modelName)
        if (questions.isEmpty()) return emptyList()
        val content = requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = com.yiqiu.shirohaquiz.state.QuizRepository.aiPromptOverride("review") ?: AiPrompts.AI_REVIEW_SYSTEM_PROMPT,
            userPayload = JSONObject()
                .put("task", "review_questions")
                .put("outputFormat", reviewOutputContract())
                .put("questions", questionsToJson(questions))
                .toString(),
            timeoutSeconds = timeoutSeconds.coerceIn(15, 180)
        )
        return parseReviewSuggestions(content)
    }

    fun generateAnalysis(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        questions: List<Question>,
        knowledgeSnippets: List<String> = emptyList(),
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): List<AiAnalysisSuggestion> {
        validateConfig(apiBaseUrl, apiKey, modelName)
        if (questions.isEmpty()) return emptyList()
        val content = requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = com.yiqiu.shirohaquiz.state.QuizRepository.aiPromptOverride("analysis") ?: AiPrompts.AI_ANALYSIS_SYSTEM_PROMPT,
            userPayload = JSONObject()
                .put("task", "generate_analysis")
                .put("outputFormat", analysisOutputContract())
                .put("questions", questionsToJson(questions))
                .put("knowledgeSnippets", JSONArray().also { array -> knowledgeSnippets.forEach { array.put(it) } })
                .toString(),
            timeoutSeconds = timeoutSeconds.coerceIn(15, 180)
        )
        return parseAnalysisSuggestions(content)
    }

    fun analyzeSingleQuestion(
        context: Context,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        question: Question,
        userAnswer: List<String> = emptyList(),
        knowledgeSnippets: List<String> = emptyList(),
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): AiSingleQuestionAnalysis {
        validateConfig(apiBaseUrl, apiKey, modelName)
        val finishReason = mutableListOf<String?>()
        val t0 = System.currentTimeMillis()
        val content = requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = renderSingleQuestionPrompt(
                com.yiqiu.shirohaquiz.state.QuizRepository.aiPromptOverride("single") ?: AiPrompts.AI_SINGLE_QUESTION_ANALYSIS_SYSTEM_PROMPT,
                question, userAnswer, knowledgeSnippets
            ),
            userPayload = buildUserContent(
                JSONObject()
                    .put("task", "single_question_analysis")
                    .put("outputFormat", singleQuestionAnalysisOutputContract())
                    .put("question", questionsToJson(listOf(question)).optJSONObject(0))
                    .put("userAnswer", JSONArray().also { array -> userAnswer.forEach { array.put(it) } })
                    .put("knowledgeSnippets", JSONArray().also { array -> knowledgeSnippets.forEach { array.put(it) } })
                    .put("note", "AI 结果只用于练习复盘参考，不会自动修改题库答案或解析。")
                    .toString(),
                question.images
            ),
            timeoutSeconds = timeoutSeconds.coerceIn(15, 480),
            finishReasonOut = finishReason
        )
        val dt = System.currentTimeMillis() - t0
        Log.i("AiAnalysis", "single ${question.id}: request ${dt}ms, rawLen=${content.length}, finishReason=${finishReason.firstOrNull() ?: "null"}")
        // 临时诊断：把原始 AI 响应与解析元数据落盘，供取证（失败不影响主流程，文件不含 API Key）
        try {
            writeAiDiagnosis(
                context = context,
                finishReason = finishReason.firstOrNull(),
                maxTokens = -1,
                rawLen = content.length,
                extractStep = lastExtractStep,
                rawText = content
            )
        } catch (e: Exception) {
            // 诊断写入失败不影响主流程
        }
        return parseSingleQuestionAnalysis(content, question.id, finishReason.firstOrNull())
    }

    private fun writeAiDiagnosis(
        context: Context,
        finishReason: String?,
        maxTokens: Int,
        rawLen: Int,
        extractStep: Int?,
        rawText: String
    ) {
        val dir = context.getExternalFilesDir(null) ?: return
        val file = File(dir, "ai-last-response.txt")
        val sb = StringBuilder()
        sb.append("finish_reason=").append(finishReason ?: "null").append('\n')
        sb.append("maxTokens=").append(maxTokens).append('\n')
        sb.append("raw_len=").append(rawLen).append('\n')
        sb.append("extract_step=").append(extractStep ?: "null").append('\n')
        sb.append(rawText.take(4000))
        file.writeText(sb.toString())
    }

    fun followUpSingleQuestion(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        question: Question,
        userAnswer: List<String> = emptyList(),
        initialAnalysis: AiSingleQuestionAnalysis,
        currentAnalysisDraft: String,
        conversation: List<AiSingleQuestionConversationMessage>,
        followUp: String,
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): AiSingleQuestionFollowUpResult {
        validateConfig(apiBaseUrl, apiKey, modelName)
        val normalizedFollowUp = followUp.trim()
        checkAiInput(normalizedFollowUp.isNotBlank()) { "追问内容不能为空。" }
        val history = JSONArray().also { array ->
            conversation.forEach { message ->
                val normalizedRole = when (message.role.trim().lowercase()) {
                    "assistant" -> "assistant"
                    else -> "user"
                }
                val content = message.content.trim()
                if (content.isNotBlank()) {
                    array.put(
                        JSONObject()
                            .put("role", normalizedRole)
                            .put("content", content)
                    )
                }
            }
        }
        val initialAnalysisJson = JSONObject()
            .put("questionId", initialAnalysis.questionId)
            .put("suggestedAnswer", initialAnalysis.suggestedAnswer)
            .put("matchesLocalAnswer", initialAnalysis.matchesLocalAnswer)
            .put("analysis", initialAnalysis.analysis)
            .put("confidence", initialAnalysis.confidence)
            .put("needsReview", initialAnalysis.needsReview)
            .put("warning", initialAnalysis.warning)
        val content = requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = renderSingleQuestionPrompt(
                com.yiqiu.shirohaquiz.state.QuizRepository.aiPromptOverride("follow_up") ?: AiPrompts.AI_SINGLE_QUESTION_FOLLOW_UP_SYSTEM_PROMPT,
                question, userAnswer, emptyList()
            ),
            userPayload = JSONObject()
                .put("task", "follow_up_single_question")
                .put("outputFormat", singleQuestionFollowUpOutputContract())
                .put("question", questionsToJson(listOf(question)).optJSONObject(0))
                .put("userAnswer", JSONArray().also { array -> userAnswer.forEach { array.put(it) } })
                .put("initialAnalysis", initialAnalysisJson)
                .put("currentAnalysisDraft", currentAnalysisDraft.trim())
                .put("conversation", history)
                .put("followUp", normalizedFollowUp)
                .put("note", "reply 用于继续对话；revisedAnalysis 必须是可独立保存到题库的完整解析。")
                .toString(),
            timeoutSeconds = timeoutSeconds.coerceIn(15, 180)
        )
        return parseSingleQuestionFollowUp(content, currentAnalysisDraft)
    }

    fun refactorQuestions(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        rawText: String,
        answerText: String,
        currentQuestions: List<Question>,
        warnings: List<String>,
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): AiRefactorResult {
        validateConfig(apiBaseUrl, apiKey, modelName)
        checkAiInput(rawText.trim().isNotBlank()) { "AI 重构需要原始文本。" }

        fun request(mode: String, fallbackReason: String = ""): String {
            return requestChatCompletion(
                apiBaseUrl = apiBaseUrl,
                apiKey = apiKey,
                modelName = modelName,
                systemPrompt = com.yiqiu.shirohaquiz.state.QuizRepository.aiPromptOverride("refactor") ?: AiPrompts.AI_REFACTOR_SYSTEM_PROMPT,
                userPayload = JSONObject()
                    .put("task", "refactor_questions")
                    .put("requestedMode", mode)
                    .put("fallbackReason", fallbackReason)
                    .put("outputFormat", refactorOutputContract(mode))
                    .put("sourceText", rawText)
                    .put("answerText", answerText)
                    .put("currentQuestionCount", currentQuestions.size)
                    .put("currentQuestions", questionsToJson(currentQuestions))
                    .put("warnings", JSONArray().also { array -> warnings.forEach { array.put(it) } })
                    .toString(),
                timeoutSeconds = timeoutSeconds.coerceIn(15, 180)
            )
        }

        var primaryParseError: String? = null
        val primary = runCatching {
            parseRefactorResult(request("direct_questions"))
        }.getOrElse { error ->
            primaryParseError = error.message ?: "结构化 JSON 无法解析"
            null
        }

        if (primary != null && primary.structuredUsable) {
            return primary.copy(
                mode = "direct_questions",
                usedCleanTextFallback = false
            )
        }

        if (primary != null && !primary.cleanedText.isNullOrBlank()) {
            val reason = buildList {
                addAll(primary.structuredValidationIssues)
                if (primary.questions.isEmpty()) add("AI 未返回可用结构化题目")
            }.distinct()
            return primary.copy(
                mode = "clean_text",
                questions = emptyList(),
                notes = (primary.notes + reason.map { "结构化校验：$it" }).distinct(),
                usedCleanTextFallback = true
            )
        }

        val fallbackReason = buildList {
            primaryParseError?.takeIf { it.isNotBlank() }?.let { add(it) }
            primary?.structuredValidationIssues?.let(::addAll)
            if (primary != null && primary.questions.isEmpty()) add("AI 未返回可用结构化题目")
        }.distinct().joinToString("；").ifBlank { "结构化结果不可用" }

        val fallback = runCatching {
            parseRefactorResult(request("clean_text", fallbackReason))
        }.getOrElse { error ->
            throw IllegalStateException(
                "AI 结构化结果不可用，文本兜底也失败：${error.message ?: fallbackReason}",
                error
            )
        }
        if (fallback.cleanedText.isNullOrBlank()) {
            throw IllegalStateException("AI 结构化结果不可用，文本兜底未返回 cleanedText：$fallbackReason")
        }
        return fallback.copy(
            mode = "clean_text",
            questions = emptyList(),
            notes = (
                fallback.notes +
                    listOf("已自动从结构化 JSON 切换到 clean_text 兜底。") +
                    listOf("结构化失败原因：$fallbackReason")
                ).distinct(),
            structuredUsable = false,
            usedCleanTextFallback = true
        )
    }

    /** 调用 OpenAI 兼容的 /embeddings 接口，按批请求向量。 */
    fun embedTexts(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        texts: List<String>,
        inputType: String? = null,
        batchSize: Int = 8,
        timeoutSeconds: Int = 30
    ): List<FloatArray> {
        validateConfig(apiBaseUrl, apiKey, modelName)
        if (texts.isEmpty()) return emptyList()
        val chatUrl = AiEndpointPolicy.endpoint(apiBaseUrl)
        val embedPath = chatUrl.encodedPath.replace("/chat/completions", "/embeddings")
        val url = chatUrl.newBuilder().encodedPath(embedPath).build()
        // embedding 专用短超时：30 秒，失败即快速返回空列表走 bigram 回退
        val client = AiEndpointPolicy.client(url, timeoutSeconds.coerceIn(15, 30) * 1000L)
            .newBuilder()
            .callTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .build()
        val out = ArrayList<FloatArray>(texts.size)
        val batches = texts.chunked(batchSize)
        batches.forEachIndexed { batchIndex, batch ->
            val batchNo = batchIndex + 1
            val totalBatches = batches.size
            val batchVecs: List<FloatArray> = runCatching {
                try {
                    val body = JSONObject()
                        .put("model", modelName.trim())
                        .put("input", JSONArray().also { arr -> batch.forEach { arr.put(it) } })
                    if (inputType != null && modelName.trim().startsWith("nvidia/")) body.put("input_type", inputType)
                    val request = AiEndpointPolicy.request(url, apiKey)
                        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    val (code, text) = client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
                    if (code !in 200..299) throw IllegalStateException(formatHttpError(code, text))
                    val arr = JSONObject(text).optJSONArray("data")
                        ?: throw IllegalStateException("向量接口没有返回 data，请确认模型支持 /embeddings。")
                    val vecs = ArrayList<FloatArray>(batch.size)
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val vec = obj.optJSONArray("embedding") ?: continue
                        val f = FloatArray(vec.length()) { idx -> vec.optDouble(idx, 0.0).toFloat() }
                        vecs.add(f)
                    }
                    vecs
                } catch (e: Exception) {
                    // embedding 失败直接抛出，上层 catch 会返回空列表触发 bigram 回退
                    throw IllegalStateException("embedding 第 $batchNo/$totalBatches 批失败：${e.message}", e)
                }
            }.getOrElse {
                // 任意批次失败 → 全部回退 bigram（返回空列表）
                Log.w("AiAnalysis", "embedding 批次 $batchNo/$totalBatches 失败，回退 bigram：${it.message}")
                return@embedTexts emptyList()
            }
            out.addAll(batchVecs)
        }
        return out
    }

    /** 调用 OpenAI 兼容的 /models 接口，获取可用模型列表。 */
    fun listModels(
        apiBaseUrl: String,
        apiKey: String,
        timeoutSeconds: Int = 20
    ): List<String> {
        checkAiInput(apiBaseUrl.isNotBlank()) { "请先填写 API 地址。" }
        val chatUrl = AiEndpointPolicy.endpoint(apiBaseUrl)
        val modelsPath = chatUrl.encodedPath.replace("/chat/completions", "/models")
        val url = chatUrl.newBuilder().encodedPath(modelsPath).build()
        val client = AiEndpointPolicy.client(url, timeoutSeconds.coerceIn(15, 60) * 1000L)
        val request = AiEndpointPolicy.request(url, apiKey).get().build()
        val (code, text) = client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        if (code !in 200..299) throw IllegalStateException(formatHttpError(code, text))
        val arr = JSONObject(text).optJSONArray("data")
            ?: throw IllegalStateException("模型接口没有返回 data 字段，请确认地址以 /v1 结尾且服务商支持 GET /models。")
        val ids = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optString("id").orEmpty().trim()
            if (id.isNotEmpty()) ids.add(id)
        }
        if (ids.isEmpty()) throw IllegalStateException("接口返回的模型列表为空。")
        return ids.toList()
    }

    /**
     * 保存后润色：在保持结论不变的前提下补机制与鉴别点，返回纯文本正文。
     * 仅当用户在设置里填了「润色模型」时才会被调用。
     */
    fun polishAnalysis(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        questionText: String,
        optionsText: String,
        answerText: String,
        draft: String,
        timeoutSeconds: Int = 120
    ): String {
        validateConfig(apiBaseUrl, apiKey, modelName)
        val system = """
你是医学考试解析的润色助手。输入是一道题与一份已有解析草稿，你要在【不改变结论】的前提下把它写得更清楚。
要求：
1. 每个选项单独占一行，格式「A. 选项：对/错 — 理由」；不要把选项连成一段。
2. 补充：机制的靶点或通路、临床用途或禁忌、以及最容易被混淆的点。
3. 与草稿结论冲突时以草稿结论为准，不要自行改答案。
4. 180–360 字，纯文本，禁止 LaTeX 标记，不写套话与免责声明。
5. 只输出解析正文本身，不要输出 JSON、标题或解释。
"""
        val payload = JSONObject()
            .put("question", questionText)
            .put("options", optionsText)
            .put("answer", answerText)
            .put("draft", draft)
            .toString()
        return requestChatCompletion(
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            systemPrompt = system.trimIndent(),
            userPayload = payload,
            timeoutSeconds = timeoutSeconds.coerceIn(15, 180),
            maxTokens = 1200
        ).trim()
    }

    /**
     * 解析标注：模型通读全文，输出「类别|词」清单，失败返回空列表。
     * 每项：(词, 类别, 标记)，类别为 术语/机制/易混/书本外，分别映射 星/下/波/加 标记。
     * 失败返回空列表，不抛异常。
     */
    fun annotateKeyTerms(
        context: Context,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        analysisText: String,
        timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
    ): List<Triple<String, String, String>> {
        validateConfig(apiBaseUrl, apiKey, modelName)
        val system = """
        你是复习助手。读下面这段题目解析，挑出学生真正需要记住的重点词，并判断它属于哪一类。只输出清单，每行一条，格式：类别|词
        类别只能是：术语、机制、易混、书本外
        - 术语：药名、药物类别、疾病名
        - 机制：靶点/受体/离子/酶、作用环节、机制短语
        - 易混：容易混淆的判断词、对比性短语（如「首选」「禁用」「不宜」）
        - 书本外：知识库片段里查不到的内容
        要求：共 20–35 行；词必须是原文逐字出现的片段（2–16 字）；不要挑段落标题，也不要挑「非本题答案/正确答案/陈述错误」这类判定词；你自己判断每个词该归哪类，不要机械套。
        只输出清单。
        """.trimIndent()
        return runCatching {
            val raw = requestChatCompletion(
                apiBaseUrl = apiBaseUrl,
                apiKey = apiKey,
                modelName = modelName,
                systemPrompt = system,
                userPayload = analysisText,
                timeoutSeconds = timeoutSeconds.coerceIn(15, 180),
                maxTokens = 800
            ).trim()
            // 第一次解析：兼容多种分隔符，只保留原文包含的词
            val words1 = raw.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { parseWordLine(it) }
                .map { (cat, w) -> Triple(w, cat, markerFor(cat)) }
                .filter { (w, _, _) -> analysisText.contains(w) }
                .filter { (w, _, _) -> !listOf("正确答案", "非本题答案", "陈述错误", "掌握要点", "典型原因").any { w.contains(it) } }
                .take(35)
            Log.w("AiAnnotate", "raw=${raw.take(200)} parsed=${words1.size}")
            if (words1.size >= 10) words1 else {
                // 二次兜底：宽松 prompt，只输出词组，每行一个，类别统一按术语
                val raw2 = requestChatCompletion(
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = modelName,
                    systemPrompt = "只输出词组，每行一个，不要类别、不要编号、不要标点。\n" + system,
                    userPayload = analysisText,
                    timeoutSeconds = timeoutSeconds.coerceIn(15, 180),
                    maxTokens = 800
                ).trim()
                Log.w("AiAnnotate", "raw2=${raw2.take(200)}")
                val words2 = raw2.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .map { s -> s.replace(Regex("^[-*＊•]\\s*"), "") }
                    .map { s -> s.replace(Regex("^\\d+[.、]\\s*"), "") }
                    .map { s -> s.replace("`", "").replace("\"", "").replace("'", "") }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it.length in 2..16 }
                    .map { Triple(it, "术语", "**") }
                    .filter { (w, _, _) -> analysisText.contains(w) }
                    .filter { (w, _, _) -> !listOf("正确答案", "非本题答案", "陈述错误", "掌握要点", "典型原因").any { w.contains(it) } }
                    .take(35)
                if (words2.size >= 10) words2 else emptyList()
            }
        }.getOrElse { emptyList() }
    }

    /** 按类别返回对应标记：术语→**、机制→__、易混→~~、书本外→++；无法识别返回空字符串（调用侧会丢弃）。 */
    private fun markerFor(category: String): String = when (category.trim()) {
        "术语" -> "**"
        "机制" -> "__"
        "易混" -> "~~"
        "书本外" -> "++"
        else -> ""
    }

    /** 类别归一化：常见近义映射到四类，识别不了返回 null。 */
    private fun normalizeCategory(cat: String): String? = when (cat.trim()) {
        "术语", "药名", "药物", "药理作用", "靶点", "受体", "离子", "酶", "疾病名", "药物类别" -> "术语"
        "机制", "作用环节", "机制短语" -> "机制"
        "易混", "混淆", "对比", "判断词" -> "易混"
        "书本外", "外部", "补充" -> "书本外"
        else -> null
    }

    /** 解析单行「类别 分隔符 词」，兼容 | ｜ : ： tab 全角空格；返回 (类别, 词)。 */
    private fun parseWordLine(line: String): Pair<String, String>? {
        var s = line.trim()
        // 去行首装饰：- * ＊ • 序号 反引号
        s = s.replace(Regex("^[-*＊•]\\s*"), "")
        s = s.replace(Regex("^\\d+[.、]\\s*"), "")
        if (s.startsWith("`") && s.endsWith("`") && s.length > 2) {
            s = s.substring(1, s.length - 1)
        }
        s = s.trim()
        if (s.isEmpty()) return null
        // 依次尝试分隔符：| ｜ : ： tab 全角空格
        val seps = listOf("|", "｜", ":", "：", "\t", "　")
        for (sep in seps) {
            val parts = s.split(sep, limit = 2)
            if (parts.size == 2 && parts[0].trim().isNotEmpty() && parts[1].trim().isNotEmpty()) {
                val cat = normalizeCategory(parts[0])
                if (cat != null) {
                    return Pair(cat, parts[1].trim())
                }
            }
        }
        return null
    }

    private fun requestChatCompletion(
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userPayload: Any,
        timeoutSeconds: Int,
        maxTokens: Int? = null,
        finishReasonOut: MutableList<String?>? = null,
        enableStream: Boolean = false
    ): String {
        val endpoint = AiEndpointPolicy.endpoint(apiBaseUrl)
        val timeoutMillis = timeoutSeconds.coerceIn(15, 180) * 1000L
        val client = AiEndpointPolicy.client(endpoint, timeoutMillis)

        val body = JSONObject()
            .put("model", modelName.trim())
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt.trim()))
                    .put(JSONObject().put("role", "user").put("content", userPayload))
            )
        // userPayload 可能是 String（纯文本）或 JSONArray（多模态），直接透传
        if (maxTokens != null) body.put("max_tokens", maxTokens)
        if (enableStream) body.put("stream", true)
        // nemotron 系列模型关闭推理链，避免推理链吃掉 max_tokens 并导致截断；其它模型不加（避免不支持的模型报 400）
        if (modelName.lowercase().contains("nemotron")) {
            body.put("chat_template_kwargs", JSONObject().put("thinking", false))
        }

        val request = AiEndpointPolicy.request(endpoint, apiKey)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        if (!enableStream) {
            return executeNonStream(client, request, finishReasonOut, timeoutSeconds)
        }

        return executeStream(client, request, timeoutSeconds, finishReasonOut)
    }

    private fun executeNonStream(
        client: okhttp3.OkHttpClient,
        request: okhttp3.Request,
        finishReasonOut: MutableList<String?>?,
        timeoutSeconds: Int
    ): String {
        return try {
            val (code, responseText) = client.newCall(request).execute().use {
                it.code to it.body?.string().orEmpty()
            }

            if (code !in 200..299) {
                throw IllegalStateException(formatHttpError(code, responseText))
            }

            val response = JSONObject(responseText)
            val choices = response.getJSONArray("choices")
            val first = choices.getJSONObject(0)
            val message = first.getJSONObject("message")
            var content = message.optString("content").ifBlank { null }
            // 回退：content 为空时尝试用 reasoning_content
            if (content.isNullOrBlank()) {
                content = message.optString("reasoning_content").ifBlank { null }
            }
            content = content ?: ""
            finishReasonOut?.add(
                first.optString("finish_reason").takeIf { it.isNotBlank() }
                    ?: message?.optString("finish_reason")?.takeIf { it.isNotBlank() }
            )
            if (content.isBlank()) {
                throw IllegalStateException("AI 接口返回内容为空，请检查模型是否支持 chat/completions。")
            }
            content
        } catch (error: IllegalStateException) {
            throw error
        } catch (error: SocketTimeoutException) {
            throw IllegalStateException("AI 生成超时（>${timeoutSeconds}s），可能是网络慢或提示词过长。", error)
        } catch (error: UnknownHostException) {
            throw IllegalStateException("无法连接 AI 接口域名：${error.message.orEmpty()}。请检查地址或网络；HTTP 仅支持回环或内网。", error)
        } catch (error: IOException) {
            throw IllegalStateException("AI 网络请求失败：${error.message ?: "请检查接口地址和网络"}", error)
        } catch (error: JSONException) {
            throw IllegalStateException("AI 接口返回格式无法解析，请确认接口是否兼容 OpenAI chat/completions。", error)
        }
    }

    private fun executeStream(
        client: okhttp3.OkHttpClient,
        request: okhttp3.Request,
        timeoutSeconds: Int,
        finishReasonOut: MutableList<String?>?
    ): String {
        var state = StreamState.STREAMING
        var accumulatedText = StringBuilder()
        var jsonBuffer = StringBuilder()
        var lastDeltaTime = System.currentTimeMillis()
        var fallbackTriggered = false
        var abortCalled = false

        val timeoutMs = 5000L

        try {
            client.newCall(request).execute().use { response ->
                if (response.code !in 200..299) {
                    throw IllegalStateException(formatHttpError(response.code, response.body?.string().orEmpty()))
                }

                val contentType = response.header("Content-Type") ?: ""
                if (!contentType.startsWith("text/event-stream")) {
                    return executeFallback(client, request, "响应非 SSE: $contentType", finishReasonOut, timeoutSeconds)
                }

                val body = response.body ?: throw IllegalStateException("响应体为空")
                val source = body.source()

                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue

                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data == "[DONE]") {
                        if (state == StreamState.WAITING_DONE) {
                            state = StreamState.DONE
                            break
                        } else if (state == StreamState.JSON_BUFFERING) {
                            state = StreamState.DONE
                            break
                        }
                        continue
                    }

                    lastDeltaTime = System.currentTimeMillis()

                    val sseJson = try { JSONObject(data) } catch (e: JSONException) { continue }
                    val choices = sseJson.getJSONArray("choices")
                    val first = choices.getJSONObject(0)
                    val delta = first.getJSONObject("delta")
                    var content = delta.optString("content").ifBlank { null }
                    // 回退：content 为空时尝试用 reasoning_content
                    if (content.isNullOrBlank()) {
                        content = delta.optString("reasoning_content").ifBlank { null }
                    }
                    if (content.isNullOrBlank()) continue

                    when (state) {
                        StreamState.STREAMING -> {
                            if (content == "<<<JSON>>>") {
                                state = StreamState.JSON_BUFFERING
                                jsonBuffer.clear()
                            } else {
                                accumulatedText.append(content)
                            }
                        }
                        StreamState.JSON_BUFFERING -> {
                            jsonBuffer.append(content)
                            if (content.contains("<<<END>>>")) {
                                state = StreamState.WAITING_DONE
                            }
                        }
                        StreamState.WAITING_DONE -> {
                        }
                        StreamState.IDLE, StreamState.DONE, StreamState.ERROR, StreamState.FAILED -> {
                            // 这些状态下不应收到 delta，忽略或记录
                        }
                    }
                }

                if (state == StreamState.DONE) {
                    val jsonStr = jsonBuffer.toString().trim()
                        .removePrefix("<<<JSON>>>")
                        .removeSuffix("<<<END>>>")
                        .trim()
                    val jsonObj = try { JSONObject(jsonStr) } catch (e: JSONException) { null }
                    if (jsonObj != null) {
                        finishReasonOut?.add(jsonObj.optString("finish_reason").takeIf { it.isNotBlank() })
                        return jsonObj.toString()
                    }
                    return accumulatedText.toString()
                }

                if (state != StreamState.DONE && !fallbackTriggered) {
                    fallbackTriggered = true
                    throw IllegalStateException("流式异常终止: state=$state, 触发降级")
                }
                return accumulatedText.toString()
            }
        } catch (error: IllegalStateException) {
            if (error.message?.contains("流式异常") == true || error.message?.contains("触发降级") == true) {
                if (!fallbackTriggered) {
                    fallbackTriggered = true
                    return executeFallback(client, request, error.message ?: "流式异常", finishReasonOut, timeoutSeconds)
                }
            }
            throw error
        } catch (error: SocketTimeoutException) {
            return executeFallback(client, request, "流式超时: ${error.message}", finishReasonOut, timeoutSeconds)
        } catch (error: IOException) {
            return executeFallback(client, request, "流式 IO 错误: ${error.message}", finishReasonOut, timeoutSeconds)
        }
    }

    private fun executeFallback(
        client: okhttp3.OkHttpClient,
        originalRequest: okhttp3.Request,
        reason: String,
        finishReasonOut: MutableList<String?>?,
        timeoutSeconds: Int
    ): String {
        val originalBody = originalRequest.body?.let { body ->
            val buffer = okio.Buffer()
            body.writeTo(buffer)
            buffer.readUtf8()
        } ?: "{}"
        val jsonBody = try { JSONObject(originalBody) } catch (e: JSONException) { JSONObject() }
        jsonBody.remove("stream")
        jsonBody.put("stream", false)

        val fallbackRequest = originalRequest.newBuilder()
            .post(jsonBody.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return executeNonStream(client, fallbackRequest, finishReasonOut, timeoutSeconds)
    }

    private fun validateConfig(apiBaseUrl: String, apiKey: String, modelName: String) {
        checkAiInput(apiBaseUrl.trim().isNotBlank()) { "请先填写 API 地址。" }
        checkAiInput(!AiEndpointPolicy.requiresApiKey(apiBaseUrl) || apiKey.trim().isNotBlank()) { "请先填写 API Key；HTTP 内网模型可留空。" }
        checkAiInput(modelName.trim().isNotBlank()) { "请先填写模型名称。" }
    }

    private inline fun checkAiInput(condition: Boolean, message: () -> String) {
        if (!condition) throw IllegalStateException(message())
    }

    private fun formatHttpError(code: Int, responseText: String): String {
        val apiMessage = extractApiErrorMessage(responseText)
        val hint = when (code) {
            in 300..399 -> "接口重定向已阻止，请直接填写最终的 HTTPS 或内网接口地址"
            400 -> "请求格式或模型参数不被接口接受"
            401, 403 -> "API Key 无效、余额不足或无权限"
            404 -> "API 地址或模型路径不正确"
            429 -> "请求过于频繁或额度受限"
            in 500..599 -> "服务商接口暂时异常"
            else -> "接口返回异常"
        }
        return "AI 接口请求失败：HTTP $code，$hint${if (apiMessage.isNotBlank()) "：$apiMessage" else ""}"
    }

    private fun extractApiErrorMessage(responseText: String): String {
        if (responseText.isBlank()) return ""
        val parsed = runCatching { JSONObject(responseText) }.getOrNull() ?: return responseText.take(160)
        val error = parsed.optJSONObject("error")
        val message = error?.optString("message").orEmpty().ifBlank { parsed.optString("message") }
        return message.take(160)
    }

    private fun questionsToJson(questions: List<Question>): JSONArray {
        val array = JSONArray()
        questions.forEachIndexed { index, question ->
            val options = JSONArray()
            question.options.forEach { option ->
                options.put(
                    JSONObject()
                        .put("key", option.key)
                        .put("text", option.text)
                )
            }

            val answers = JSONArray()
            question.answer.forEach { answers.put(it) }
            val blankAnswers = JSONArray()
            question.blankAnswers.forEach { group -> blankAnswers.put(JSONArray(group)) }

            array.put(
                JSONObject()
                    .put("index", index)
                    .put("questionId", question.id)
                    .put("number", question.number)
                    .put("type", question.type.name.lowercase())
                    .put("question", question.question)
                    .put("options", options)
                    .put("answer", answers)
                    .put("blankAnswers", blankAnswers)
                    .put("analysis", question.analysis)
                    .put("category", question.category)
                    .put("score", question.score ?: JSONObject.NULL)
                    .put("subject", question.subject)
                    .put("grade", question.grade)
                    .put("difficulty", question.difficulty)
                    .put("knowledgePoints", JSONArray(question.knowledgePoints))
                    .put("tags", JSONArray(question.tags))
                    .put("source", question.source)
            )
        }
        return array
    }

    /**
     * 将图片列表编码为 Base64 字符串列表
     * - 跳过不存在或读取失败的图片
     * - 单图超过 1.5MB 时降采样
     * - 最多取前 4 张
     */
    private fun encodeImages(images: List<QuestionImage>): List<String> {
        val base64List = mutableListOf<String>()
        var count = 0
        for (image in images) {
            if (count >= 2) break
            val path = image.localPath
            val file = File(path)
            if (!file.exists()) continue
            var bitmap: Bitmap? = null
            try {
                bitmap = BitmapFactory.decodeFile(path)
                if (bitmap == null) continue
                // 按最长边 800px 等比缩放（降低内存峰值）
                val maxSide = maxOf(bitmap.width, bitmap.height)
                if (maxSide > 800) {
                    val scale = 800.0 / maxSide
                    bitmap = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
                }
                // 编码为 Base64，超 400_000 字节时降质到 50 重编一次
                var quality = 70
                val outputStream = java.io.ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
                var bytes = outputStream.toByteArray()
                if (bytes.size > 400_000) {
                    quality = 50
                    outputStream.reset()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
                    bytes = outputStream.toByteArray()
                }
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                base64List.add(base64)
                count++
            } catch (e: Exception) {
                // 跳过读取/编码失败的图片
                continue
            } finally {
                bitmap?.recycle() // 及时释放 Bitmap 内存
            }
        }
        return base64List
    }

    /**
     * 构建 user 消息内容：支持纯文本或多模态（文本 + 图片）
     */
    private fun buildUserContent(userPayload: String, images: List<QuestionImage>): Any {
        val base64Images = encodeImages(images)
        if (base64Images.isEmpty()) {
            // 无图片：保持原有字符串格式，兼容旧逻辑
            return userPayload
        }
        // 有图片：构造多模态 content 数组
        val contentArray = JSONArray()
        // 先放文本
        contentArray.put(JSONObject().put("type", "text").put("text", userPayload))
        // 依次追加图片
        for (base64 in base64Images) {
            contentArray.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64"))
            )
        }
        return contentArray
    }

    private fun parseReviewSuggestions(content: String): List<AiReviewSuggestion> {
        val root = extractJsonObjectOrNull(content)?.let { JSONObject(it) } ?: return emptyList()
        val items = root.optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val issueTypesJson = item.optJSONArray("issueTypes") ?: JSONArray()
            val suggestedAnswerJson = item.optJSONArray("suggestedAnswer") ?: JSONArray()
            val suggestedOptionsJson = item.optJSONArray("suggestedOptions") ?: JSONArray()
            val suggestedQuestion = item.optString("suggestedQuestion").nullIfBlankOrLiteralNull()
            val suggestedType = item.optString("suggestedType").nullIfBlankOrLiteralNull()
            val suggestedAnswer = (0 until suggestedAnswerJson.length())
                .map { suggestedAnswerJson.optString(it).trim().uppercase() }
                .filter { it.isNotBlank() }
            val suggestedOptions = (0 until suggestedOptionsJson.length()).mapNotNull { optionIndex ->
                val option = suggestedOptionsJson.optJSONObject(optionIndex) ?: return@mapNotNull null
                val key = option.optString("key").trim().uppercase()
                val value = option.optString("text").trim()
                if (key.isBlank() && value.isBlank()) null else Option(key, value)
            }
            val suggestedAnalysis = item.optString("suggestedAnalysis").nullIfBlankOrLiteralNull()
            val status = item.optString("status", "warning").ifBlank { "warning" }
            val issueTypes = (0 until issueTypesJson.length())
                .map { issueTypesJson.optString(it) }
                .filter { it.isNotBlank() }
            val riskLevel = item.optString("riskLevel", "needs_confirm").ifBlank { "needs_confirm" }
            val hasStructuredSuggestion = suggestedType != null ||
                suggestedAnswer.isNotEmpty() ||
                suggestedQuestion != null ||
                suggestedOptions.isNotEmpty() ||
                suggestedAnalysis != null
            val defaultCanApply = hasStructuredSuggestion && !riskLevel.equals("hard_error", ignoreCase = true)
            val canApply = item.optBoolean("canApply", defaultCanApply) &&
                !riskLevel.equals("hard_error", ignoreCase = true)
            val defaultNeedHumanReview = !status.equals("ok", ignoreCase = true) ||
                issueTypes.isNotEmpty() ||
                riskLevel.equals("hard_error", ignoreCase = true) ||
                hasStructuredSuggestion
            val needHumanReview = item.optBoolean("needHumanReview", defaultNeedHumanReview)
            AiReviewSuggestion(
                questionId = item.optString("questionId"),
                status = status,
                issueTypes = issueTypes,
                reason = item.optString("reason"),
                suggestion = item.optString("suggestion"),
                suggestedType = suggestedType,
                suggestedAnswer = suggestedAnswer,
                suggestedQuestion = suggestedQuestion,
                suggestedOptions = suggestedOptions,
                suggestedAnalysis = suggestedAnalysis,
                riskLevel = riskLevel,
                canApply = canApply,
                needHumanReview = needHumanReview,
                confidence = item.optDouble("confidence", 0.0)
            ).takeIf { it.questionId.isNotBlank() }
        }
    }

    private fun parseAnalysisSuggestions(content: String): List<AiAnalysisSuggestion> {
        val root = extractJsonObjectOrNull(content)?.let { JSONObject(it) } ?: return emptyList()
        val items = root.optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            AiAnalysisSuggestion(
                questionId = item.optString("questionId"),
                analysis = normalizeJsonEscapedText(item.optString("analysis")),
                needHumanReview = item.optBoolean("needHumanReview", false),
                confidence = item.optDouble("confidence", 0.0)
            ).takeIf { it.questionId.isNotBlank() && it.analysis.isNotBlank() }
        }
    }

    private fun parseSingleQuestionAnalysis(content: String, fallbackQuestionId: String, finishReason: String?): AiSingleQuestionAnalysis {
        // 处理 content 为字面 "null" 的情况（模型返回 null 被序列化为字符串）
        val effectiveContent = if (content.trim().equals("null", ignoreCase = true)) "" else content
        val root = extractJsonObjectOrNull(effectiveContent)?.let { JSONObject(it) } ?: return AiSingleQuestionAnalysis(
            questionId = fallbackQuestionId,
            suggestedAnswer = "",
            matchesLocalAnswer = null,
            analysis = effectiveContent.trim().ifBlank { "AI 未返回有效解析。" } + "\n（结构化字段缺失，仅正文可用）",
            confidence = "MEDIUM",
            needsReview = true,
            warning = if (finishReason == "length") "输出被截断，请重试" else "AI 返回非 JSON，仅正文可用",
            structuredMissing = true,
            truncated = finishReason == "length"
        )
        val answerJson = root.optJSONArray("suggestedAnswer")
        val suggestedAnswer = if (answerJson != null) {
            (0 until answerJson.length())
                .map { answerJson.optString(it).trim() }
                .filter { it.isNotBlank() }
                .joinToString(" / ")
        } else {
            root.optString("suggestedAnswer").trim()
        }
        val missing = suggestedAnswer.isBlank()
        val hasMatchField = root.has("matchesLocalAnswer") && !root.isNull("matchesLocalAnswer")
        val matchesLocalAnswer = if (hasMatchField) root.optBoolean("matchesLocalAnswer") else null
        val confidence = root.optString("confidence", "MEDIUM").trim().uppercase().ifBlank { "MEDIUM" }
        var analysisText = normalizeJsonEscapedText(root.optString("analysis").trim().ifBlank { "AI 未返回有效解析。" })
        // 兜底：把不可定位的知识库出处标签统一替换为“出处待补”，其余括号内容不动
        analysisText = sanitizeAnalysisOutcome(analysisText)
        if (!analysisText.contains("〔") && !analysisText.contains("未引用知识库")) {
            analysisText = analysisText + "（本次未引用知识库）"
        }
        if (!analysisText.contains("口诀：")) {
            // 口诀由模型按提示词决定，不再在此处硬拼占位
        }
        return AiSingleQuestionAnalysis(
            questionId = root.optString("questionId", fallbackQuestionId).ifBlank { fallbackQuestionId },
            suggestedAnswer = suggestedAnswer.takeIf { it.isNotBlank() }.orEmpty(),
            matchesLocalAnswer = matchesLocalAnswer,
            analysis = analysisText,
            confidence = confidence,
            needsReview = root.optBoolean("needsReview", confidence == "LOW"),
            warning = root.optString("warning").trim(),
            structuredMissing = missing,
            truncated = false
        )
    }

    /** 把不可定位的知识库出处标签统一替换为“出处待补”，其余括号内容不动。 */
    internal fun sanitizeAnalysisOutcome(text: String): String {
        var t = text
        // 先把 〔...〕 内的 .md 后缀去掉，避免书名带 .md（如“药理学第4版-终稿.md”）被整条误杀为出处待补
        t = t.replace(Regex("""〔[^〕]*〕""")) { m ->
            val inner = m.value.substring(1, m.value.length - 1)
            "〔${inner.replace(".md", "")}〕"
        }
        // 〔文件名.md·...〕（规范化后合法出处已无 .md，不会再命中；对真垃圾写法仍生效）
        t = t.replace(Regex("""〔[^〕]*\.md[^〕]*〕"""), "（出处待补）")
        // 〔...·药理/药剂/化学...〕：只替换"没有章/节定位"的假出处。
        // 书名本身常含"药理/化学"（如〔药理学第十版全书复习笔记·第15章 第1节〕），
        // 这是合法定位，必须放过——否则会把带书名的真出处全冲成（出处待补）。
        t = t.replace(Regex("""〔[^〕]*·(药理|药剂|化学)[^〕]*〕""")) { m ->
            val body = m.value
            if (body.contains(Regex("""第[0-9一二三四五六七八九十百千]+[章节]"""))) body else "（出处待补）"
        }
        // （知识库…）
        t = t.replace(Regex("""（知识库[^）]*）"""), "（出处待补）")
        // 自造标签（题库解析及常规药理知识）属非法出处，替换为（出处待补）
        t = t.replace(Regex("""（题库解析及常规药理知识）"""), "（出处待补）")
        // 〔...〕 若仍不含章/节定位，视为不可定位出处，替换为（出处待补）（防止 .md 规范化后漏掉，如〔某本书〕）
        // 〔常规学科知识〕与〔常规药理知识〕是仅允许的非片段来源标注，原样保留，不替换。
        t = t.replace(Regex("""〔[^〕]*〕""")) { m ->
            val body = m.value
            val inner = body.substring(1, body.length - 1)
            if (inner == "常规学科知识" || inner == "常规药理知识") body
            else if (body.contains(Regex("""第[0-9一二三四五六七八九十百千]+[章节]"""))) body
            else "（出处待补）"
        }
        return t
    }

    private fun parseSingleQuestionFollowUp(
        content: String,
        fallbackAnalysis: String
    ): AiSingleQuestionFollowUpResult {
        val root = extractJsonObjectOrNull(content)?.let { JSONObject(it) } ?: return AiSingleQuestionFollowUpResult(
            reply = content.trim().ifBlank { "AI 未返回有效追问回复。" } + "\n（结构化字段缺失，仅正文可用）",
            revisedAnalysis = fallbackAnalysis.trim(),
            confidence = "LOW",
            needsReview = true,
            warning = "AI 返回非 JSON，仅正文可用"
        )
        val confidence = root.optString("confidence", "MEDIUM").trim().uppercase().let { value ->
            if (value in setOf("HIGH", "MEDIUM", "LOW")) value else "MEDIUM"
        }
        return AiSingleQuestionFollowUpResult(
            reply = root.optString("reply").trim().ifBlank { "AI 未返回有效追问回复。" },
            revisedAnalysis = normalizeJsonEscapedText(root.optString("revisedAnalysis").trim().ifBlank { fallbackAnalysis.trim() }),
            confidence = confidence,
            needsReview = root.optBoolean("needsReview", confidence == "LOW"),
            warning = root.optString("warning").trim()
        )
    }

    private fun parseRefactorResult(content: String): AiRefactorResult {
        val root = extractJsonObjectOrNull(content)?.let { JSONObject(it) } ?: return AiRefactorResult(
            mode = "clean_text",
            cleanedText = null,
            cleanedAnswerText = null,
            questions = emptyList(),
            notes = listOf("AI 返回非 JSON，仅正文可用")
        )
        val questionsJson = root.optJSONArray("questions") ?: root.optJSONArray("items") ?: JSONArray()
        val notesJson = root.optJSONArray("notes") ?: JSONArray()
        val notes = (0 until notesJson.length())
            .map { notesJson.optString(it).trim() }
            .filter { it.isNotBlank() }

        val mode = root.optString("mode").trim().lowercase().let { raw ->
            when (raw) {
                "direct_questions", "structured_questions", "structured" -> "direct_questions"
                "clean_text", "cleantext" -> "clean_text"
                else -> if (questionsJson.length() > 0) "direct_questions" else "clean_text"
            }
        }
        val structuredIssues = mutableListOf<String>()
        val questions = mutableListOf<Question>()

        for (index in 0 until questionsJson.length()) {
            val item = questionsJson.optJSONObject(index)
            if (item == null) {
                structuredIssues += "第${index + 1}项不是题目对象"
                continue
            }
            val questionText = item.optString("question").trim()
            if (questionText.isBlank()) {
                structuredIssues += "第${index + 1}题题干为空"
                continue
            }
            val type = parseRefactorQuestionType(item.optString("type"))
            if (type == null) {
                structuredIssues += "第${index + 1}题题型无效：${item.optString("type").take(24)}"
                continue
            }

            val optionsJson = item.optJSONArray("options") ?: JSONArray()
            val options = mutableListOf<Option>()
            val seenOptionKeys = mutableSetOf<String>()
            var optionStructureInvalid = false
            for (optionIndex in 0 until optionsJson.length()) {
                val option = optionsJson.optJSONObject(optionIndex)
                if (option == null) {
                    structuredIssues += "第${index + 1}题第${optionIndex + 1}个选项不是对象"
                    optionStructureInvalid = true
                    continue
                }
                val key = option.optString("key").trim().uppercase()
                val text = option.optString("text").trim()
                when {
                    !Regex("""^[A-H]$""").matches(key) -> {
                        structuredIssues += "第${index + 1}题存在非法选项键：${key.ifBlank { "空" }}"
                        optionStructureInvalid = true
                    }
                    text.isBlank() -> {
                        structuredIssues += "第${index + 1}题选项${key}内容为空"
                        optionStructureInvalid = true
                    }
                    !seenOptionKeys.add(key) -> {
                        structuredIssues += "第${index + 1}题选项${key}重复"
                        optionStructureInvalid = true
                    }
                    else -> options += Option(key, text)
                }
            }
            if (optionStructureInvalid) continue

            val blankAnswersJson = item.optJSONArray("blankAnswers")
            val blankAnswers = if (blankAnswersJson != null) {
                (0 until blankAnswersJson.length()).map { blankIndex ->
                    val group = blankAnswersJson.optJSONArray(blankIndex)
                    if (group != null) {
                        (0 until group.length())
                            .map { answerIndex -> group.optString(answerIndex).trim() }
                            .filter { it.isNotBlank() }
                            .distinct()
                    } else {
                        blankAnswersJson.optString(blankIndex).trim()
                            .takeIf { it.isNotBlank() }
                            ?.let(::listOf)
                            .orEmpty()
                    }
                }
            } else {
                emptyList()
            }

            val answerJson = item.optJSONArray("answer")
            val rawAnswers = if (answerJson != null) {
                (0 until answerJson.length())
                    .map { answerJson.optString(it).trim() }
                    .filter { it.isNotBlank() }
            } else {
                item.optString("answer").trim()
                    .takeIf { it.isNotBlank() }
                    ?.let(::listOf)
                    .orEmpty()
            }

            val optionKeys = options.map { it.key }
            val answers = when (type) {
                QuestionType.SINGLE, QuestionType.MULTIPLE -> {
                    AnswerTokenParser.parseObjectiveAnswers(rawAnswers.joinToString(","))
                }
                QuestionType.JUDGE -> {
                    AnswerTokenParser.parseJudgeAnswer(rawAnswers.joinToString(" "))
                }
                QuestionType.CLOZE -> rawAnswers.map { it.trim() }.filter { it.isNotBlank() }
                QuestionType.BLANK -> {
                    if (blankAnswers.isNotEmpty()) {
                        MultiBlankSupport.compatibilityAnswer(blankAnswers)
                    } else {
                        rawAnswers.map { it.trim() }.filter { it.isNotBlank() }
                    }
                }
                QuestionType.SHORT -> rawAnswers.map { it.trim() }.filter { it.isNotBlank() }
            }

            var semanticStructureInvalid = false
            if (type == QuestionType.SINGLE && answers.size > 1) {
                structuredIssues += "第${index + 1}题为单选题但返回多个答案"
                semanticStructureInvalid = true
            }
            if (type in setOf(QuestionType.SINGLE, QuestionType.MULTIPLE) && options.isNotEmpty()) {
                val unknownAnswers = answers.filter { it !in optionKeys }
                if (unknownAnswers.isNotEmpty()) {
                    structuredIssues += "第${index + 1}题答案超出已有选项：${unknownAnswers.joinToString(",")}"
                    semanticStructureInvalid = true
                }
            }
            if (type in setOf(QuestionType.SINGLE, QuestionType.MULTIPLE) && options.size == 1) {
                structuredIssues += "第${index + 1}题选择题仅有一个有效选项"
            }
            if (type == QuestionType.JUDGE && answers.size > 1) {
                structuredIssues += "第${index + 1}题判断题返回多个答案"
                semanticStructureInvalid = true
            }
            if (semanticStructureInvalid) continue

            fun stringArray(field: String): List<String> {
                val array = item.optJSONArray(field) ?: return emptyList()
                return (0 until array.length())
                    .map { valueIndex -> array.optString(valueIndex).trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
            }
            val score = item.takeIf { it.has("score") && !it.isNull("score") }
                ?.optDouble("score")
                ?.takeIf { !it.isNaN() && !it.isInfinite() }

            questions += Question(
                number = item.optString("number", (index + 1).toString()).trim().ifBlank { (index + 1).toString() },
                type = type,
                question = questionText,
                options = options,
                answer = answers,
                blankAnswers = if (type == QuestionType.BLANK) blankAnswers else emptyList(),
                analysis = normalizeJsonEscapedText(item.optString("analysis").trim()),
                category = item.optString("category").trim(),
                score = score,
                subject = item.optString("subject").trim(),
                grade = item.optString("grade").trim(),
                difficulty = item.optString("difficulty").trim(),
                knowledgePoints = stringArray("knowledgePoints"),
                tags = stringArray("tags"),
                source = item.optString("source").trim()
            )
        }

        val cleanedText = root.optString("cleanedText").nullIfBlankOrLiteralNull()
        val cleanedAnswerText = root.optString("cleanedAnswerText").nullIfBlankOrLiteralNull()
        val structuredUsable =
            mode == "direct_questions" &&
                questionsJson.length() > 0 &&
                questions.size == questionsJson.length()

        return AiRefactorResult(
            mode = mode,
            cleanedText = cleanedText,
            cleanedAnswerText = cleanedAnswerText,
            questions = questions,
            notes = notes,
            structuredUsable = structuredUsable,
            structuredValidationIssues = structuredIssues.distinct(),
            usedCleanTextFallback = false
        )
    }

    private fun parseRefactorQuestionType(value: String): QuestionType? {
        return when (value.trim().lowercase()) {
            "single", "single_choice", "choice", "单选", "单选题" -> QuestionType.SINGLE
            "multiple", "multiple_choice", "multi", "多选", "多选题" -> QuestionType.MULTIPLE
            "judge", "true_false", "判断", "判断题" -> QuestionType.JUDGE
            "blank", "fill_blank", "填空", "填空题" -> QuestionType.BLANK
            "short", "essay", "subjective", "简答", "简答题", "问答", "问答题", "面试题" -> QuestionType.SHORT
            else -> null
        }
    }

    private fun parseQuestionType(value: String): QuestionType {
        return when (value.trim().lowercase()) {
            "single", "single_choice", "choice", "单选", "单选题" -> QuestionType.SINGLE
            "multiple", "multiple_choice", "multi", "多选", "多选题" -> QuestionType.MULTIPLE
            "judge", "true_false", "判断", "判断题" -> QuestionType.JUDGE
            "blank", "fill_blank", "填空", "填空题" -> QuestionType.BLANK
            "short", "essay", "subjective", "简答", "简答题", "问答", "问答题", "面试题" -> QuestionType.SHORT
            else -> QuestionType.SHORT
        }
    }

    private fun String.nullIfBlankOrLiteralNull(): String? {
        val clean = trim()
        return clean.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }

    /**
     * 规范化 JSON 字符串中的转义字符：
     * - 字面 "\\n"（反斜杠+n 两字符）-> 真换行
     * - 字面 "\\t" -> 制表符
     * - 字面 "\\r" -> 回车符
     * org.json 库会自动解码标准 JSON 转义（\n \t \r \\ \" 等），但模型偶尔输出双重转义（\\n），导致拿到字面 \n。
     * 此函数兼容两种情况：若已有真换行则保留；若有字面 \\n 则再解码一次。
     */
    private fun normalizeJsonEscapedText(value: String): String {
        return value
            .replace("\\n", "\n")   // 字面 \n -> 真换行
            .replace("\\t", "\t")   // 字面 \t -> 制表
            .replace("\\r", "\r")   // 字面 \r -> 回车
    }

    private fun extractJsonObjectOrNull(content: String): String? {
        val clean = content.trim()
        // ① 原文直接可解析
        return runCatching {
            JSONObject(clean); lastExtractStep = 1; clean
        }.getOrNull()
            // ② 去掉 ```json / ``` 围栏再解析
            ?: runCatching {
                val c = clean.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                JSONObject(c); lastExtractStep = 2; c
            }.getOrNull()
            // ③ 从第一个 { 做花括号配对，取第一个完整 JSON 对象；若不闭合，末尾补足缺失的 } 再尝试（只补括号，不臆造字段）
            ?: runCatching {
                val start = clean.indexOf('{')
                if (start < 0) {
                    lastExtractStep = null
                    return@runCatching null
                }
                var depth = 0
                var lastOpen = -1
                for (i in start until clean.length) {
                    when (clean[i]) {
                        '{' -> { depth++; lastOpen = i }
                        '}' -> depth--
                        else -> {}
                    }
                    if (depth == 0) {
                        lastExtractStep = 3
                        return@runCatching clean.substring(start, i + 1)
                    }
                }
                if (depth > 0) {
                    val completed = clean.substring(start) + "}".repeat(depth)
                    JSONObject(completed); lastExtractStep = 3; completed
                } else {
                    lastExtractStep = null
                    null
                }
            }.getOrNull()
            // ④ 失败：返回 null，由调用点降级为纯文本展示，不再整体报错
            ?: runCatching { lastExtractStep = null; null }.getOrNull()
    }

    private fun reviewOutputContract(): JSONObject {
        return JSONObject()
            .put(
                "items",
                JSONArray().put(
                    JSONObject()
                        .put("questionId", "题目ID")
                        .put("status", "ok / warning / error")
                        .put("issueTypes", JSONArray().put("answer_mismatch"))
                        .put("reason", "发现问题的原因")
                        .put("suggestion", "建议如何人工核对或修改")
                        .put("riskLevel", "auto_safe / needs_confirm / hard_error")
                        .put("canApply", true)
                        .put("suggestedType", "single / multiple / judge / blank / short / null")
                        .put("suggestedAnswer", JSONArray().put("A"))
                        .put("suggestedQuestion", "建议题干；无建议时返回 null")
                        .put(
                            "suggestedOptions",
                            JSONArray().put(JSONObject().put("key", "A").put("text", "建议选项文本"))
                        )
                        .put("suggestedAnalysis", "建议解析；无建议时返回 null")
                        .put("needHumanReview", true)
                        .put("confidence", 0.82)
                )
            )
    }

    private fun analysisOutputContract(): JSONObject {
        return JSONObject()
            .put(
                "items",
                JSONArray().put(
                    JSONObject()
                        .put("questionId", "题目ID")
                        .put("analysis", "生成的解析内容；简答/面试题可返回参考作答或答题思路")
                        .put("needHumanReview", false)
                        .put("confidence", 0.86)
                )
            )
    }

    private fun singleQuestionAnalysisOutputContract(): JSONObject {
        return JSONObject()
            .put("questionId", "题目ID")
            .put("suggestedAnswer", "AI 独立判断的参考答案")
            .put("matchesLocalAnswer", true)
            .put("analysis", "AI 解析、排除依据或简答题参考要点")
            .put("confidence", "HIGH / MEDIUM / LOW")
            .put("needsReview", false)
            .put("warning", "不确定或疑似题库答案异常时填写；否则为空")
    }

    private fun singleQuestionFollowUpOutputContract(): JSONObject {
        return JSONObject()
            .put("reply", "直接回答用户本次追问")
            .put("revisedAnalysis", "结合追问完善后的完整题库解析；必须可脱离对话独立阅读")
            .put("confidence", "HIGH / MEDIUM / LOW")
            .put("needsReview", false)
            .put("warning", "不确定、题库答案疑似异常或追问与题目无关时填写；否则为空")
    }

    private fun refactorOutputContract(requestedMode: String): JSONObject {
        return JSONObject()
            .put("mode", requestedMode)
            .put(
                "cleanedText",
                if (requestedMode == "clean_text") {
                    "结构化结果不可用时的标准题库文本兜底；此模式必须返回"
                } else {
                    "direct_questions 主模式通常为空；只有无法可靠结构化时才可提供兼容兜底文本"
                }
            )
            .put(
                "cleanedAnswerText",
                if (requestedMode == "clean_text") {
                    "如仍需双文件解析可返回清洗后的答案文本；否则为空"
                } else {
                    "通常为空"
                }
            )
            .put(
                "questions",
                JSONArray().put(
                    JSONObject()
                        .put("number", "1")
                        .put("type", "single / multiple / judge / blank / short")
                        .put("question", "原题干；保留图片占位标记")
                        .put("options", JSONArray().put(JSONObject().put("key", "A").put("text", "原选项文本")))
                        .put("answer", JSONArray().put("A"))
                        .put("blankAnswers", JSONArray().put(JSONArray().put("第1空主答案").put("第1空备选答案")))
                        .put("analysis", "原文解析；没有可靠来源时为空")
                        .put("category", "原章节或分区；没有可为空")
                        .put("score", JSONObject.NULL)
                        .put("subject", "原科目；没有可为空")
                        .put("grade", "原年级；没有可为空")
                        .put("difficulty", "原难度；没有可为空")
                        .put("knowledgePoints", JSONArray())
                        .put("tags", JSONArray())
                        .put("source", "原来源；没有可为空")
                )
            )
            .put("notes", JSONArray().put("只记录清洗说明和需要人工确认的点"))
    }
}
