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
    private const val ANNOTATE_TIMEOUT_SECONDS = 180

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

                    // 标注密度判定：总标记数（四类之和）≥35 即视为已足够，跳过补标；否则走模型补标 + 规则补标
                    val text = analysis.analysis
                    val totalMarkers = listOf("**", "__", "~~", "++").map { text.split(it).size - 1 }.sum()
                    if (totalMarkers >= 35) {
                        // 已达标，直接用原文
                    } else {
                        scope.launch {
                            runCatching {
                                // 1) 模型补标（带重试与日志）
                                val annotateModel = polishModel.ifBlank { ANNOTATE_MODEL }
                                val wordList = runCatching {
                                    ShirohaAiClient.annotateKeyTerms(
                                        context = context.applicationContext,
                                        apiBaseUrl = apiBaseUrl,
                                        apiKey = apiKey,
                                        modelName = annotateModel,
                                        analysisText = analysis.analysis,
                                        timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                    )
                                }.getOrElse { e ->
                                    Log.w("AiAnnotate", "fast model failed, fallback: ${e.message}")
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
                                // 1) 模型补标（带重试与日志）—— 类别由模型判定，代码只按类别上色
                                val triples = runCatching {
                                    ShirohaAiClient.annotateKeyTerms(
                                        context = context.applicationContext,
                                        apiBaseUrl = apiBaseUrl,
                                        apiKey = apiKey,
                                        modelName = annotateModel,
                                        analysisText = analysis.analysis,
                                        timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                    )
                                }.getOrElse { e ->
                                    Log.w("AiAnnotate", "fast model failed, fallback: ${e.message}")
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
                                var marked = LatexDisplayFormatter.applyMarkers(text, triples)
                                val markers1 = listOf("**", "__", "~~", "++").map { marked.split(it).size - 1 }.sum()
                                Log.w("AiAnnotate", "markers=${markers1} len=${marked.length}")

                                // 3) 不足则二次标注：总标记 < 15 再跑一次，取并集
                                var curTotal = listOf("**", "__", "~~", "++").map { marked.split(it).size - 1 }.sum()
                                if (curTotal < 15) {
                                    val items2 = runCatching {
                                        ShirohaAiClient.annotateKeyTerms(
                                            context = context.applicationContext,
                                            apiBaseUrl = apiBaseUrl,
                                            apiKey = apiKey,
                                            modelName = modelName,
                                            analysisText = text,
                                            timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                        )
                                    }.getOrDefault(emptyList())
                                    val marked2 = LatexDisplayFormatter.applyMarkers(text, items2)
                                    // 合并：对 marked2 中的标记，若 marked 中未标记则加上
                                    val merged = mergeMarks(marked, marked2)
                                    marked = merged
                                    curTotal = listOf("**", "__", "~~", "++").map { marked.split(it).size - 1 }.sum()
                                    Log.w("AiAnnotate", "2nd markers=${curTotal} len=${marked.length}")
                                }

                                // 过滤黑名单后计数
                                val validMarkers = listOf("**", "__", "~~", "++").count { m -> marked.contains(m) && !LatexDisplayFormatter.isBlacklisted(m) }
                                // 标注后内容变化且有效标记≥1 → 采用标注结果；否则保留原文
                                if (marked != text && validMarkers >= 1) {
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
     * 合并两次标注结果：以 original 为底，把 marked2 中有、original 中无的标记补上
     */
    private fun mergeMarks(original: String, marked2: String): String {
        val markers = listOf("**", "__", "~~", "++")
        var merged = original
        for (m in markers) {
            val pattern = Regex("${Regex.escape(m)}([^${m}]+?)${Regex.escape(m)}")
            val matches2 = pattern.findAll(marked2).map { it.groupValues[1] }.toSet()
            val matches1 = pattern.findAll(original).map { it.groupValues[1] }.toSet()
            val toAdd = matches2 - matches1
            for (w in toAdd) {
                if (original.contains(m + w + m)) continue
                // 在第一次出现处插入标记
                val idx = original.indexOf(w)
                if (idx >= 0) {
                    merged = merged.substring(0, idx) + m + w + m + merged.substring(idx + w.length)
                }
            }
        }
        return merged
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