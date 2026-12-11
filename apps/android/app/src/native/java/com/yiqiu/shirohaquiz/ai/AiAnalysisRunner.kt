package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.util.Log
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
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
        timeoutSeconds: Int = QuizRepository.aiTimeoutSeconds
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

                    // 每题都走这个判断：文本已含四类标记任一（**/__/~~/++）→ 跳过独立标注（省时间）；
                    // 否则 → 调 annotateKeyTerms 补标（失败静默，保留原文）
                    val text = analysis.analysis
                    val types = listOf("**", "__", "~~", "++").count { text.contains(it) }
                    if (types >= 3) {
                        // 四类标记已足够，直接用原文
                    } else {
                        scope.launch {
                            runCatching {
                                // 先用快模型
                                val annotated = runCatching {
                                    ShirohaAiClient.annotateKeyTerms(
                                        context = context.applicationContext,
                                        apiBaseUrl = apiBaseUrl,
                                        apiKey = apiKey,
                                        modelName = ANNOTATE_MODEL,
                                        analysisText = analysis.analysis,
                                        timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                                    )
                                }.getOrElse { e ->
                                    // 快模型失败（含 4xx/5xx/超时）→ 回退用户模型重试一次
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
                                    }.getOrDefault(analysis.analysis)
                                }
                                val annotatedTypes = listOf("**", "__", "~~", "++").count { annotated.contains(it) }
                                // 标注后种类数更多且内容变化 → 采用标注结果；否则保留原文
                                if (annotatedTypes > types && annotated != analysis.analysis) {
                                    _state.value = AiAnalysisState.Success(
                                        questionId,
                                        analysis.copy(analysis = annotated)
                                    )
                                }
                                // 失败/无变化/种类数未提升：静默忽略，保留原文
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