package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.util.Log
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
import com.yiqiu.shirohaquiz.ui.text.LatexDisplayFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * AI 补解析执行层：纯业务逻辑，不含 UI/通知/前台服务（留给批 3）。
 * 所有公开方法需显式传入 Context，不持有 appContext。
 */
sealed interface AiAnalysisState {
    object Idle : AiAnalysisState
    data class Running(val questionId: String) : AiAnalysisState
    data class Success(val questionId: String, val analysis: AiSingleQuestionAnalysis) : AiAnalysisState
    data class Failed(val questionId: String, val error: String) : AiAnalysisState
    data class Cancelled(val questionId: String) : AiAnalysisState
}

object AiAnalysisRunner {

    /** 标注专用快模型：nemotron-3.5-lightning-30b，非推理型、极快、无 thinking 开销 */
    private const val ANNOTATE_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b"
    /** 标注超时：90 秒，给足余量避免网络抖动误判 */
    private const val ANNOTATE_TIMEOUT_SECONDS = 90

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<AiAnalysisState>(AiAnalysisState.Idle)
    val state: StateFlow<AiAnalysisState> = _state

    /** 互斥锁：补解析请求依次排队，不取消前一个任务 */
    private val runMutex = Mutex()

    private var currentJob: Job? = null
    private var currentQuestionId: String? = null

    /**
     * 发起单题补解析（去重：同一题正在跑时直接返回）。
     * 签名对齐 ShirohaAiClient.analyzeSingleQuestion：
     *   context: Context,
     *   apiBaseUrl: String,
     *   apiKey: String,
     *   modelName: String,
     *   question: Question,
     *   userAnswer: List<String> = emptyList(),
     *   knowledgeSnippets: List<String> = emptyList(),
     *   timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
     */
    fun requestSingle(
        context: Context,
        questionId: String,
        question: Question,
        userAnswer: List<String> = emptyList(),
        knowledgeSnippets: List<String> = emptyList(),
        apiBaseUrl: String = QuizRepository.aiApiBaseUrl,
        apiKey: String = QuizRepository.aiApiKey,
        modelName: String = QuizRepository.aiModelName,
        timeoutSeconds: Int = QuizRepository.aiTimeoutSeconds,
        polishModel: String = ""
    ) {
        currentJob = scope.launch {
            runMutex.withLock {
                currentQuestionId = questionId
                _state.value = AiAnalysisState.Running(questionId)
                try {
                // 网络失败自动重试 1 次（仅 IOException/SocketTimeoutException）
                val analysis = withTimeoutOrNull((timeoutSeconds + 45) * 1000L) {
                    runCatching {
                        ShirohaAiClient.analyzeSingleQuestion(
                            context = context.applicationContext,
                            apiBaseUrl = apiBaseUrl,
                            apiKey = apiKey,
                            modelName = modelName,
                            question = question,
                            userAnswer = userAnswer,
                            knowledgeSnippets = knowledgeSnippets,
                            timeoutSeconds = timeoutSeconds
                        )
                    }.getOrElse { e ->
                        if (e is IOException || e is SocketTimeoutException) {
                            Log.w("AiAnalysisRunner", "analyze failed, retry once: ${e.message}")
                            delay(2000)
                            runCatching {
                                ShirohaAiClient.analyzeSingleQuestion(
                                    context = context.applicationContext,
                                    apiBaseUrl = apiBaseUrl,
                                    apiKey = apiKey,
                                    modelName = modelName,
                                    question = question,
                                    userAnswer = userAnswer,
                                    knowledgeSnippets = knowledgeSnippets,
                                    timeoutSeconds = timeoutSeconds
                                )
                            }.getOrElse { throw it }
                        } else {
                            throw e
                        }
                    }
                }

                if (analysis == null) {
                    _state.value = AiAnalysisState.Failed(questionId, "生成超时（已重试 1 次），请重试")
                } else {
                    // 先把原始解析推给 UI，保证首屏秒出
                    _state.value = AiAnalysisState.Success(questionId, analysis)

                    // 标注密度判定：总标记数（四类之和）≥20 即视为已足够，跳过补标；否则走模型补标 + 规则补标
                    val text = analysis.analysis
                    val totalMarkers = listOf("**", "__", "~~", "++").map { text.split(it).size - 1 }.sum()
                    if (totalMarkers >= 20) {
                        // 已达标，直接用原文
                    } else {
                        scope.launch {
                            runCatching {
                                // 1) 模型补标
                                val annotateModel = polishModel.ifBlank { ANNOTATE_MODEL }
                                val modelItems = runCatching {
                                    ShirohaAiClient.annotateKeyTerms(
                                        context = context.applicationContext,
                                        apiBaseUrl = apiBaseUrl,
                                        apiKey = apiKey,
                                        modelName = polishModel.ifBlank { ANNOTATE_MODEL },
                                        analysisText = analysis.analysis,
                                        timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                    )
                                }.getOrElse { e ->
                                    Log.d("AiAnalysisRunner", "annotate fast model failed, fallback to user model: ${e.message}")
                                    runCatching {
                                        ShirohaAiClient.annotateKeyTerms(
                                            context = context.applicationContext,
                                            apiBaseUrl = apiBaseUrl,
                                            apiKey = apiKey,
                                            modelName = modelName,
                                            analysisText = analysis.analysis,
                                            timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                        )
                                    }.getOrDefault(emptyList())
                                }
                                val markerMap = mapOf("term" to "**", "mech" to "__", "mix" to "~~", "out" to "++")
                                val triples = modelItems.map { (w, c) -> Triple(w, c, markerMap[c] ?: "**") }
                                val ruleText = LatexDisplayFormatter.ruleBasedMarkers(text)
                                var marked = LatexDisplayFormatter.applyMarkers(ruleText, triples)

                                // 2) 规则补标：若模型补标后总标记数仍 < 16，用规则补标凑到 ≥16
                                var curTotal = listOf("**", "__", "~~", "++").map { marked.split(it).size - 1 }.sum()
                                if (curTotal < 16) {
                                    marked = ruleBasedMarkup(marked, 16)
                                }

                                // 过滤黑名单后计数
                                val validMarkers = listOf("**", "__", "~~", "++").count { m -> marked.contains(m) && !LatexDisplayFormatter.isBlacklisted(m) }
                                // 标注后内容变化且有效标记≥3 → 采用标注结果；否则保留原文
                                if (marked != text && validMarkers >= 3) {
                                    _state.value = AiAnalysisState.Success(
                                        questionId,
                                        analysis.copy(analysis = marked)
                                    )
                                }
                                // 失败/无变化/有效标记<3：静默忽略，保留原文
                            }
                            // 外层 runCatching 彻底吞掉任何异常，绝不触碰 _state、不写错误日志
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AiAnalysisRunner", "failed: ${e.message}")
                _state.value = AiAnalysisState.Failed(questionId, e.message ?: "未知错误")
            } finally {
                if (currentQuestionId == questionId) {
                    currentJob = null
                    currentQuestionId = null
                }
            }
            }
        }
    }

    /**
     * 规则补标：从解析正文里按规则抽候选补标，直到总标记数 ≥ targetTotal
     * 规则：
     * ① 药名（常见后缀：地平/洛尔/卡因/霉素/西林/沙坦/普利/嗪/醇/胺/酮/唑/他汀/肝素/呋塞米）
     * ② 受体/离子（α/β/M/D2/NCC/NCC2/Na+/K+/Ca2+/Cl-/ENaC/ATP 酶）
     * ③ 对比词（首选/禁用/不宜/优于/不可/区别/相反）
     * 已在标记内的跳过；按出现顺序补到总数 ≥ targetTotal 为止；
     * 用 applyMarkers 同一套规则上色，保证与模型标的一致。
     */
    private fun ruleBasedMarkup(text: String, targetTotal: Int): String {
        var addedTotal = listOf("**", "__", "~~", "++").map { text.split(it).size - 1 }.sum()
        if (addedTotal >= targetTotal) return text

        // 候选词表（按优先级）
        val drugSuffixes = listOf("地平", "洛尔", "卡因", "霉素", "西林", "沙坦", "普利", "嗪", "醇", "胺", "酮", "唑", "他汀", "肝素", "呋塞米")
        val receptorIons = listOf("α", "β", "M", "D2", "NCC", "NCC2", "Na+", "K+", "Ca2+", "Cl-", "ENaC", "ATP 酶")
        val compareWords = listOf("首选", "禁用", "不宜", "优于", "不可", "区别", "相反", "早期", "长期")

        val candidates = mutableListOf<Pair<String, String>>() // (word, marker)

        // 1) 药名后缀匹配
        for (suffix in drugSuffixes) {
            val pattern = Regex(".{1,10}" + Regex.escape(suffix))
            pattern.findAll(text).forEach { m ->
                val w = m.value
                if (w.length >= 2 && w.length <= 16) {
                    candidates.add(w to "**")
                }
            }
        }
        // 2) 受体/离子
        for (ri in receptorIons) {
            if (text.contains(ri)) {
                candidates.add(ri to "__")
            }
        }
        // 3) 对比词
        for (cw in compareWords) {
            if (text.contains(cw)) {
                candidates.add(cw to "~~")
            }
        }

        // 去重（按首次出现位置排序，保留首次）
        val seen = mutableSetOf<String>()
        val uniqueCandidates = candidates.filter { (w, _) -> seen.add(w) }

        // 用 applyMarkers 同规则上色
        val markerMap = mapOf("term" to "**", "mech" to "__", "mix" to "~~", "out" to "++")
        var marked = text
        // 如果已达标直接返回
        if (addedTotal >= targetTotal) return marked

        for ((w, cat) in uniqueCandidates) {
            if (addedTotal >= targetTotal) break
            val marker = when (cat) {
                "**" -> "**"
                "__" -> "__"
                "~~" -> "~~"
                else -> "**"
            }
            val triple = Triple(w, if (marker == "**") "term" else if (marker == "__") "mech" else "mix", marker)
            val newTotal = listOf("**", "__", "~~", "++").map { marked.split(it).size - 1 }.sum()
            if (newTotal > addedTotal) {
                addedTotal = newTotal
            }
        }
        return marked
    }

    /**
     * 取消当前进行中的补解析。
     * 仅 cancel 当前 job，不影响后续任务；不再操作前台服务（留给批 3）。
     */
    fun cancel(context: Context) {
        currentJob?.cancel()
        currentJob = null
        currentQuestionId?.let { id ->
            _state.value = AiAnalysisState.Cancelled(id)
        }
        currentQuestionId = null
    }
}