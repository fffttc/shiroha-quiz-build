package com.yiqiu.shirohaquiz.state


import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.yiqiu.shirohaquiz.sync.sync.SyncScheduler
import com.yiqiu.shirohaquiz.importer.model.ClozeItem
import com.yiqiu.shirohaquiz.importer.model.ClozeSupport
import com.yiqiu.shirohaquiz.importer.model.InkStroke
import com.yiqiu.shirohaquiz.importer.model.InkPoint
import com.yiqiu.shirohaquiz.importer.model.InkGeometry
import com.yiqiu.shirohaquiz.importer.model.MultiBlankSupport
import com.yiqiu.shirohaquiz.importer.model.Option
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionImage
import com.yiqiu.shirohaquiz.importer.model.QuestionType
import com.yiqiu.shirohaquiz.util.LauncherIconSwitcher
import com.yiqiu.shirohaquiz.ui.components.PracticeAnswerSheetEntry
import com.yiqiu.shirohaquiz.ui.components.PracticeAnswerSheetStatus
import com.yiqiu.shirohaquiz.util.SafeZipReader
import com.yiqiu.shirohaquiz.security.AiApiKeyStore
import com.yiqiu.shirohaquiz.security.AiKeyConfiguration
import com.yiqiu.shirohaquiz.security.SecureSecretStore
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.text.Regex
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.locks.ReentrantLock

const val DEFAULT_BANK_GROUP_NAME = "未分组"

data class QuizBank(
    val id: String,
    val name: String,
    val questions: List<Question>,
    val groupName: String = DEFAULT_BANK_GROUP_NAME,
    /**
     * 书级分组（同一本书下的多章）。空串 = 退化回现在的一级（只有分组）。
     * **刻意不参与 groupName 与 contentHash**：groupName 是云端身份键、contentHash 只哈希 questions。
     */
    val bookName: String = "",
    /** 材料 id → 原文（阅读/完形文章），题干里只留残余。 */
    val materials: Map<String, String> = emptyMap()
)

data class ExamSummary(
    val total: Int,
    val answered: Int,
    val correct: Int,
    val durationSeconds: Int,
    val remainingSeconds: Int,
    val autoSubmitted: Boolean,
    val totalScore: Double = 0.0,
    val earnedScore: Double = 0.0
)

data class WrongQuestionEntry(
    val bankId: String,
    val bankName: String,
    val question: Question,
    val lastAnswer: List<String>,
    val source: String,
    val timestamp: Long,
    val wrongCount: Int = 1,
    val rightCount: Int = 0,
    val reviewRightCount: Int = 0,
    val streakCorrectCount: Int = 0,
    val lastWrongAt: Long = timestamp,
    val lastCorrectAt: Long? = null,
    val status: String = WrongStatus.REVIEWING.label,
    val lastReviewedAt: Long? = null,
    val nextReviewAt: Long? = null,
    val reviewLevel: Int = 0
)

data class SlashedQuestionEntry(
    val bankId: String,
    val questionKey: String,
    val slashedAt: Long
)

data class FavoriteQuestionEntry(
    val bankId: String,
    val bankName: String,
    val question: Question,
    val favoritedAt: Long
)

enum class WrongStatus(val label: String) {
    REVIEWING("复习中"),
    NOT_MASTERED("未掌握"),
    MASTERED("已掌握");

    companion object {
        fun normalize(value: String?): String {
            return values().firstOrNull { it.label == value }?.label ?: NOT_MASTERED.label
        }
    }
}

data class WrongBookSmartReviewSummary(
    val total: Int,
    val notMastered: Int,
    val masteredReview: Int
)

data class StudyQuestionResult(
    val question: Question,
    val userAnswer: List<String>,
    val userBlankAnswers: List<String> = emptyList(),
    val correct: Boolean,
    val answerText: String,
    val earnedScore: Double? = null,
    val maxScore: Double? = null,
    val autoScored: Boolean = true,
    val sourceBankId: String? = null,
    val sourceBankName: String? = null
)

data class PracticeQuestionSource(
    val bankId: String,
    val bankName: String,
    val groupName: String,
    val question: Question
)

data class StudyRecord(
    val id: String,
    val bankId: String?,
    val bankName: String,
    val source: String,
    val title: String,
    val total: Int,
    val correct: Int,
    val timestamp: Long,
    val durationSeconds: Int? = null,
    val autoSubmitted: Boolean = false,
    val startedAt: Long? = null,
    val earnedScore: Double? = null,
    val totalScore: Double? = null,
    val questionResults: List<StudyQuestionResult> = emptyList(),
    val scopeType: String? = null,
    val scopeName: String? = null
)

data class QuestionCheckResult(
    val question: Question,
    val userAnswer: List<String>,
    val userBlankAnswers: List<String> = emptyList(),
    val correct: Boolean,
    val answerText: String,
    val autoScored: Boolean = true
)

object QuizRepository {
    data class JsonImportPreview(
        val banks: List<QuizBank>,
        val kind: String,
        val message: String,
        val importBanksOnly: Boolean = true
    )

    const val PRACTICE_MODE_INSTANT = "instant_feedback"
    const val PRACTICE_MODE_BATCH = "batch_review"
    const val PRACTICE_ORDER_RANDOM = "random"
    const val PRACTICE_ORDER_SEQUENTIAL = "ordered"
    const val SEQUENTIAL_START_LAST = "last"
    const val SEQUENTIAL_START_FIRST = "first"
    const val SEQUENTIAL_START_CUSTOM = "custom"
    const val WRONG_BOOK_SCOPE_CURRENT_BANK = "current_bank"
    const val WRONG_BOOK_SCOPE_ALL_BANKS = "all_banks"
    const val PRACTICE_SCOPE_BANK = "BANK"
    const val PRACTICE_SCOPE_GROUP = "GROUP"

    private const val PREFS_NAME = "shiroha_quiz_native"
    /** 答案覆盖层：Map<questionKey, JSONArray(选项key列表)>。优先级高于题库原答案，不改题库文件。 */
    private const val KEY_ANSWER_OVERRIDES = "answer_overrides_v1"
    private const val KEY_BANKS = "banks"
    private const val KEY_ACTIVE_BANK_ID = "active_bank_id"
    private const val KEY_BANK_INDEX = "bank_index"
    private const val KEY_BANK_STORAGE_VERSION = "bank_storage_version"
    private const val BANK_STORAGE_VERSION = 2
    /** 学习记录保留上限：最近 1500 条 + 每题库保底最近 20 条（并集）。 */
    private const val STUDY_RECORD_KEEP_RECENT = 1500
    private const val STUDY_RECORD_KEEP_PER_BANK = 20
    private const val BANK_STORAGE_PRE_SPLIT_DIR_NAME = "_pre_split"
    private const val BANK_STORAGE_DIR_NAME = "banks"
    private const val BANK_STORAGE_STAGING_DIR_NAME = ".staging"
    private const val BANK_STORAGE_LEGACY_FILE_NAME = "_legacy_banks.json"
    private const val KEY_CUSTOM_BACKGROUND_ENABLED = "custom_background_enabled"
    private const val KEY_CUSTOM_BACKGROUND_VERSION = "custom_background_version"
    private const val KEY_CONTENT_SURFACE_ALPHA = "content_surface_alpha"
    private const val BACKGROUND_DIR_NAME = "background"
    private const val KEY_PRACTICE_SCOPE_TYPE = "practice_scope_type"
    private const val KEY_PRACTICE_SCOPE_VALUE = "practice_scope_value"
    private const val KEY_WRONG_BOOK = "wrong_book"
    private const val KEY_SLASHED_QUESTIONS = "slashed_questions"
    private const val KEY_FAVORITE_QUESTIONS = "favorite_questions"
    private const val KEY_STUDY_RECORDS = "study_records"
    private const val KEY_PRACTICE_NEXT_REQUIRES_RESULT = "practice_next_requires_result"
    private const val KEY_REMEMBER_PRACTICE_SETTINGS = "remember_practice_settings"
    private const val KEY_SWIPE_NAVIGATION_ENABLED = "swipe_navigation_enabled"
    private const val KEY_PRACTICE_AUTO_SUBMIT_ENABLED = "practice_auto_submit_enabled"
    private const val KEY_PRACTICE_AUTO_NEXT_ENABLED = "practice_auto_next_enabled"
    private const val KEY_PRACTICE_BATCH_AUTO_NEXT_ENABLED = "practice_batch_auto_next_enabled"
    private const val KEY_PRACTICE_INLINE_ANSWER_SETTINGS_ENABLED = "practice_inline_answer_settings_enabled"
    private const val KEY_PRACTICE_RECITE_MODE_ENABLED = "practice_recite_mode_enabled"
    private const val KEY_PRACTICE_SLASH_ENABLED = "practice_slash_enabled"
    private const val KEY_PRACTICE_QUICK_EDIT_ENABLED = "practice_quick_edit_enabled"
    private const val KEY_PRACTICE_ANSWERS = "practice_answers"
    private const val KEY_PRACTICE_OPTION_SHUFFLE_ENABLED = "practice_option_shuffle_enabled"
    private const val KEY_PRACTICE_PREFER_UNSEEN_ENABLED = "practice_prefer_unseen_enabled"
    private const val KEY_SCREEN_READER_ASSIST_ENABLED = "screen_reader_assist_enabled"
    private const val KEY_EXAM_AUTO_NEXT_ENABLED = "exam_auto_next_enabled"
    private const val KEY_EXAM_OPTION_SHUFFLE_ENABLED = "exam_option_shuffle_enabled"
    private const val KEY_WRONG_BOOK_SMART_REVIEW_ENABLED = "wrong_book_smart_review_enabled"
    private const val KEY_WRONG_BOOK_SCOPE_MODE = "wrong_book_scope_mode"
    private const val KEY_WRONG_BOOK_ADVANCED_REVIEW_SETTINGS_ENABLED = "wrong_book_advanced_review_settings_enabled"
    private const val KEY_REMEMBER_WRONG_BOOK_STATE = "remember_wrong_book_state"
    private const val KEY_WRONG_BOOK_REMEMBERED_SCOPE_KEY = "wrong_book_remembered_scope_key"
    private const val KEY_WRONG_BOOK_REMEMBERED_FILTER = "wrong_book_remembered_filter"
    private const val KEY_WRONG_BOOK_REMEMBERED_SORT = "wrong_book_remembered_sort"
    private const val KEY_WRONG_BOOK_REMEMBERED_TYPE_NAMES = "wrong_book_remembered_type_names"
    private const val KEY_WRONG_BOOK_REMEMBERED_REVIEW_COUNT_MODE = "wrong_book_remembered_review_count_mode"
    private const val KEY_WRONG_BOOK_REMEMBERED_CUSTOM_COUNT = "wrong_book_remembered_custom_count"
    private const val KEY_PRACTICE_PREFERRED_COUNT_MODE = "practice_preferred_count_mode"
    private const val KEY_PRACTICE_PREFERRED_CUSTOM_COUNT = "practice_preferred_custom_count"
    private const val KEY_PRACTICE_PREFERRED_ORDER_MODE = "practice_preferred_order_mode"
    private const val KEY_PRACTICE_SESSION = "practice_session_snapshots"
    /** 答题即进度：scopeType/scopeValue/contentHash/index/answeredKeys/questionCount/draftSelections/answeredDetails，供恢复逻辑读取。answeredDetails 为每题用户答案与对错，草稿≠已提交，不污染已答集合。 */
    private const val KEY_PRACTICE_PROGRESS = "practice_progress_v1"
    private const val KEY_PRACTICE_SEQUENTIAL_PROGRESS = "practice_sequential_progress"
    private const val KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS = "practice_recite_sequential_progress"
    private const val KEY_PRACTICE_PREFERRED_TYPE_NAMES = "practice_preferred_type_names"
    private const val KEY_PRACTICE_PREFERRED_MODE = "practice_preferred_mode"
    private const val KEY_PRACTICE_PREFERRED_BATCH_SIZE_MODE = "practice_preferred_batch_size_mode"
    private const val KEY_PRACTICE_PREFERRED_BATCH_CUSTOM_SIZE = "practice_preferred_batch_custom_size"
    private const val KEY_REMEMBER_EXAM_SETTINGS = "remember_exam_settings"
    private const val KEY_EXAM_PREFERRED_COUNT_MODE = "exam_preferred_count_mode"
    private const val KEY_EXAM_PREFERRED_CUSTOM_COUNT = "exam_preferred_custom_count"
    private const val KEY_EXAM_PREFERRED_DURATION_MINUTES = "exam_preferred_duration_minutes"
    private const val KEY_EXAM_PREFERRED_GROUP_MODE = "exam_preferred_group_mode"
    private const val KEY_EXAM_PREFERRED_TYPE_COUNTS = "exam_preferred_type_counts"
    private const val KEY_EXAM_PREFERRED_TYPE_SCORES = "exam_preferred_type_scores"
    private const val KEY_STARTUP_SPLASH_ENABLED = "startup_splash_enabled"
    private const val KEY_DARK_THEME_ENABLED = "dark_theme_enabled"
    private const val KEY_CARD_ANIMATION_ENABLED = "card_animation_enabled"
    private const val KEY_SHIROHA_MODE_ENABLED = "shiroha_mode_enabled"
    private const val KEY_TABLET_SIDE_NAVIGATION_ENABLED = "tablet_side_navigation_enabled"
    private const val KEY_PHONE_INK_ANNOTATIONS_ENABLED = "phone_ink_annotations_enabled"
    private const val KEY_LATEX_RENDER_ENABLED = "latex_render_enabled"
    private const val KEY_QUESTION_ID_INTEGRITY_MIGRATION_VERSION = "question_id_integrity_migration_version"
    private const val QUESTION_ID_INTEGRITY_MIGRATION_VERSION = 1
    private const val KEY_QUESTION_FONT_SIZE_MODE = "question_font_size_mode"
    private const val KEY_OPTION_FONT_SIZE_MODE = "option_font_size_mode"
    private const val KEY_COMPACT_OPTIONS_ENABLED = "compact_options_enabled"
    private const val KEY_AI_PROVIDER = "ai_provider"
    private const val KEY_AI_API_BASE_URL = "ai_api_base_url"
    private const val KEY_AI_MODEL_NAME = "ai_model_name"
    private const val KEY_AI_PROMPT_OVERRIDE_PREFIX = "ai_prompt_override_"
    private const val KEY_AI_EMBEDDING_MODEL = "ai_embedding_model"
    private const val KEY_AI_POLISH_MODEL = "ai_polish_model"
    const val DEFAULT_AI_EMBEDDING_MODEL = "text-embedding-3-small"
    private const val KEY_AI_REFACTOR_ENABLED = "ai_refactor_enabled"
    private const val KEY_AI_REVIEW_ENABLED = "ai_review_enabled"
    private const val KEY_AI_ANALYSIS_ENABLED = "ai_analysis_enabled"
    private const val KEY_AI_SINGLE_QUESTION_ANALYSIS_ENABLED = "ai_single_question_analysis_enabled"
    private const val KEY_AI_STREAM_ENABLED = "ai_stream_enabled"
    private const val KEY_AI_MISSING_ANSWER_REFERENCE_ENABLED = "ai_missing_answer_reference_enabled"
    private const val KEY_AI_ONLY_ANOMALY = "ai_only_anomaly"
    private const val KEY_AI_REQUIRE_CONFIRM = "ai_require_confirm"
    private const val KEY_AI_MAX_QUESTIONS = "ai_max_questions"
    private const val KEY_AI_TIMEOUT_SECONDS = "ai_timeout_seconds"
    private const val KEY_AI_REFACTOR_MAX_CHARS = "ai_refactor_max_chars"
    private const val DAY_MILLIS = 24L * 60L * 60L * 1000L

    val banks = mutableStateListOf<QuizBank>()
    val wrongBook = mutableStateListOf<WrongQuestionEntry>()
    val slashedQuestions = mutableStateListOf<SlashedQuestionEntry>()
    val favoriteQuestions = mutableStateListOf<FavoriteQuestionEntry>()
    val studyRecords = mutableStateListOf<StudyRecord>()
    /** 答题进度后台保存的串行锁，避免并发写坏 prefs。 */
    private val progressMutex = ReentrantLock()
    /** 保存代次：异步保存捕获提交时的代次，执行时若已被同步退出保存/重置推进则跳过，防止旧协程写回空状态。 */
    private var progressSaveEpoch = 0
    /** 当前会话每题已选选项草稿：题目 sessionKey -> 已选选项 key 列表。草稿≠已提交，不进入 answeredKeys。 */
    private val practiceDraftSelections = mutableStateMapOf<String, List<String>>()
    /** 供 UI 回填草稿：当前会话每题已选选项草稿副本。 */
    val currentDraftSelections: Map<String, List<String>>
        get() = practiceDraftSelections.toMap()

    var activeBankId by mutableStateOf<String?>(null)
    var practiceScopeType by mutableStateOf(PRACTICE_SCOPE_BANK)
        private set
    var practiceScopeValue by mutableStateOf("")
        private set
    var practiceQuestions by mutableStateOf<List<Question>>(emptyList())
        private set
    var practiceSourceLabel by mutableStateOf("当前题库")
        private set
    var practiceIndex by mutableStateOf(0)
    /** 错题重练标识：true 表示当前在错题重练会话中。 */
    var isWrongQuestionRetry by mutableStateOf(false)
        private set
    /** 错题重练的题数，用于横幅显示。 */
    var wrongQuestionRetryCount by mutableStateOf(0)
        private set
    var selectedAnswer by mutableStateOf<List<String>>(emptyList())
    var practiceLastResult by mutableStateOf<QuestionCheckResult?>(null)
        private set
    var practiceMode by mutableStateOf(PRACTICE_MODE_INSTANT)
        private set
    var practiceBatchSubmitted by mutableStateOf(false)
        private set
    var practiceBatchGroupSize by mutableStateOf(10)
        private set
    var practiceBatchGroupStartIndex by mutableStateOf(0)
        private set
    val practiceDraftAnswers = mutableStateMapOf<String, List<String>>()
    var practiceNextRequiresResult by mutableStateOf(false)
        private set
    var rememberPracticeSettingsEnabled by mutableStateOf(true)
        private set
    var swipeNavigationEnabled by mutableStateOf(true)
        private set
    var practiceAutoSubmitEnabled by mutableStateOf(true)
        private set
    var practiceAutoNextEnabled by mutableStateOf(false)
        private set
    var practiceBatchAutoNextEnabled by mutableStateOf(false)
        private set
    var practiceInlineAnswerSettingsEnabled by mutableStateOf(false)
        private set
    var practiceReciteModeEnabled by mutableStateOf(false)
        private set
    var practiceSlashEnabled by mutableStateOf(false)
        private set
    var practiceQuickEditEnabled by mutableStateOf(false)
        private set
    var practiceOptionShuffleEnabled by mutableStateOf(false)
        private set
    var practicePreferUnseenEnabled by mutableStateOf(false)
        private set
    var screenReaderAssistEnabled by mutableStateOf(false)
        private set
    var examAutoNextEnabled by mutableStateOf(false)
        private set
    var examOptionShuffleEnabled by mutableStateOf(false)
        private set
    var wrongBookSmartReviewEnabled by mutableStateOf(false)
        private set
    var wrongBookScopeMode by mutableStateOf(WRONG_BOOK_SCOPE_ALL_BANKS)
        private set
    var wrongBookAdvancedReviewSettingsEnabled by mutableStateOf(true)
        private set
    var rememberWrongBookStateEnabled by mutableStateOf(false)
        private set
    var rememberedWrongBookScopeKey by mutableStateOf("all")
        private set
    var rememberedWrongBookFilter by mutableStateOf("NOT_MASTERED")
        private set
    var rememberedWrongBookSort by mutableStateOf("RECENT_WRONG")
        private set
    private var rememberedWrongBookTypeNames by mutableStateOf(defaultWrongBookTypeNames())
    var rememberedWrongBookReviewCountMode by mutableStateOf("ALL")
        private set
    var rememberedWrongBookCustomCount by mutableStateOf(10)
        private set
    var preferredPracticeQuestionCountMode by mutableStateOf("custom")
        private set
    var preferredPracticeCustomQuestionCount by mutableStateOf(20)
        private set
    var preferredPracticeOrderMode by mutableStateOf(PRACTICE_ORDER_SEQUENTIAL)
        private set
    private var preferredPracticeTypeNames by mutableStateOf("")
    var preferredPracticeMode by mutableStateOf(PRACTICE_MODE_INSTANT)
        private set
    var preferredPracticeBatchSizeMode by mutableStateOf("10")
        private set
    var preferredPracticeBatchCustomSize by mutableStateOf(10)
        private set
    var rememberExamSettingsEnabled by mutableStateOf(true)
        private set
    var preferredExamQuestionCountMode by mutableStateOf("100")
        private set
    var preferredExamCustomQuestionCount by mutableStateOf(20)
        private set
    var preferredExamDurationMinutes by mutableStateOf(30)
        private set
    var preferredExamGroupMode by mutableStateOf("random")
        private set
    private var preferredExamTypeCountsText by mutableStateOf("")
    private var preferredExamTypeScoresText by mutableStateOf("")
    var startupSplashEnabled by mutableStateOf(true)
        private set
    var customBackgroundEnabled by mutableStateOf(false)
        private set

    /** 背景图版本：换图/清除时自增，供 Compose 失效并重建解码缓存（路径不进状态）。 */
    var customBackgroundVersion by mutableStateOf(0)
        private set

    /**
     * 界面不透明度 0f..1f：只乘在容器底色（卡片/选项行/面板/底栏）上，文字色不受影响。
     * -1f = 未设置过 → 生效值 1f（完全不透明，与老观感一致）。
     */
    var contentSurfaceAlpha by mutableStateOf(-1f)
        private set

    var darkThemeEnabled by mutableStateOf(false)
        private set
    var cardAnimationEnabled by mutableStateOf(true)
        private set
    var shirohaModeEnabled by mutableStateOf(false)
        private set
    var tabletSideNavigationEnabled by mutableStateOf(false)
        private set
    var phoneInkAnnotationsEnabled by mutableStateOf(false)
        private set
    var latexRenderEnabled by mutableStateOf(true)
        private set
    var questionFontSizeMode by mutableStateOf("standard")
        private set
    var optionFontSizeMode by mutableStateOf("standard")
        private set
    var compactOptionsEnabled by mutableStateOf(false)
        private set
    var aiProvider by mutableStateOf("DeepSeek")
        private set
    var aiApiBaseUrl by mutableStateOf("")
        private set
    var aiApiKey by mutableStateOf("")
        private set
    var aiCredentialWarning by mutableStateOf<String?>(null)
        private set
    var aiModelName by mutableStateOf("")
        private set
    var aiRefactorEnabled by mutableStateOf(false)
        private set
    var aiReviewEnabled by mutableStateOf(false)
        private set
    var aiAnalysisEnabled by mutableStateOf(false)
        private set
    var aiSingleQuestionAnalysisEnabled by mutableStateOf(false)
        private set
    var aiStreamEnabled by mutableStateOf(true)
        private set
    var aiMissingAnswerReferenceEnabled by mutableStateOf(false)
        private set
    var aiOnlyAnomaly by mutableStateOf(true)
        private set
    var aiRequireConfirm by mutableStateOf(true)
        private set
    var aiMaxQuestions by mutableStateOf(20)
        private set
    var aiTimeoutSeconds by mutableStateOf(120)
        private set
    var aiRefactorMaxChars by mutableStateOf(30000)
        private set
    val practiceSessionResults = mutableStateMapOf<String, Boolean>()
    val practiceAnswerResults = mutableStateMapOf<String, StudyQuestionResult>()
    /** 本次进入练习是否由「上次未完成进度」恢复而来（界面据此显示提示条）。 */
    var practiceRestoredFromSnapshot by mutableStateOf(false)

    /** 快照版本号：写入/清除时自增，供界面刷新「继续上次进度」卡片。 */
    var practiceSnapshotVersion by mutableStateOf(0)
    /**
     * 缓存的 contentHash，避免每次 persist 都重新 SHA-256。
     */
    var cachedContentHash: String = ""
    /**
     * 缓存的内容标识键，用于判断题目集是否变化（scopeKey + 题目数 + 首末题id）。
     */
    var cachedContentKey: String = ""
        private set

    val practiceSequentialProgress = mutableStateMapOf<String, Int>()
    private val practiceReciteSequentialProgress = mutableStateMapOf<String, Int>()
    private val practiceQuestionBankIds = mutableStateMapOf<String, String>()
    var practiceQuestionSessionKeys by mutableStateOf<List<String>>(emptyList())
    private var practiceStartedAt by mutableStateOf<Long?>(null)

    /** 当前这一场的开始时刻；界面用它区分「换了一场」，0 表示没在练。 */
    /** 远端进度落地后 +1，界面据此重新读快照，不必等用户点进练习页。 */
    var practiceProgressRevision by mutableStateOf(0)
        private set

    val practiceSessionStartedAt: Long get() = practiceStartedAt ?: 0L
    private var practiceSessionScopeType: String? = null
    private var practiceSessionScopeName: String? = null
    private var practiceSequentialBankId: String? = null
    private var practiceSequentialStartIndex: Int? = null
    private var practiceSequentialUsesReciteProgress = false
    var practiceOptionShuffleSeed by mutableStateOf(0L)
        private set
    private var practiceSequentialNextIndexAfterComplete: Int? = null

    private var initialized by mutableStateOf(false)
    
    /** 用户自定义提示词（空/未设置则返回 null，调用方回落到内置默认）。 */
    var aiEmbeddingModel: String
        get() {
            val ctx = appContext ?: return DEFAULT_AI_EMBEDDING_MODEL
            return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_AI_EMBEDDING_MODEL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_AI_EMBEDDING_MODEL
        }
        set(value) {
            val ctx = appContext ?: return
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_AI_EMBEDDING_MODEL, value.trim()).apply()
        }

    /** 润色模型（可选）：留空 = 不做保存后润色。 */
    var aiPolishModel: String
        get() {
            val ctx = appContext ?: return ""
            return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_AI_POLISH_MODEL, "").orEmpty().trim()
        }
        set(value) {
            val ctx = appContext ?: return
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_AI_POLISH_MODEL, value.trim()).apply()
        }

    fun aiPromptOverride(key: String): String? {
        val ctx = appContext ?: return null
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AI_PROMPT_OVERRIDE_PREFIX + key, null)
        return raw?.takeIf { it.isNotBlank() }
    }

    fun setAiPromptOverride(key: String, text: String?) {
        val ctx = appContext ?: return
        val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (text.isNullOrBlank()) editor.remove(KEY_AI_PROMPT_OVERRIDE_PREFIX + key)
        else editor.putString(KEY_AI_PROMPT_OVERRIDE_PREFIX + key, text)
        editor.apply()
    }

    /** 五类提示词的标识与显示名，供设置页遍历。 */
    val aiPromptKeys: List<Pair<String, String>> = listOf(
        "review" to "题库核对（AI 核对）",
        "analysis" to "批量补解析（AI 重构）",
        "single" to "单题解析（练习页 AI 补解析）",
        "follow_up" to "追问",
        "refactor" to "导入重构"
    )

private var appContext: Context? = null

    /** 事件存储（追加式日志）；首次使用时才建，并顺手跑一次老数据迁移。 */
    private var recordEventStore: com.yiqiu.shirohaquiz.sync.records.RecordEventStore? = null

    private var recordProgressCache: RecordProgress? = null

    private fun recordProgress(): RecordProgress? {
        val context = appContext ?: return null
        recordProgressCache?.let { return it }
        return RecordProgress.forContext(context).also { recordProgressCache = it }
    }

    /** 题目 → 内容派生键。UI 不要自己算哈希，统一走这里。 */
    fun recordQuestionKey(question: Question): String = com.yiqiu.shirohaquiz.sync.records.RecordKey.of(
        question.type.name,
        question.question,
        question.options.map { it.text },
        question.answer
    )

    /**
     * UI 读取派生计数的**唯一入口**（带缓存，按日志文件 size/mtime 失效）。
     * 值 = legacyBaseline + 事件聚合，不再是 `WrongQuestionEntry` 里的累计字段。
     */
    fun derivedCounts(): Map<String, com.yiqiu.shirohaquiz.sync.records.DerivedCounts> =
        recordProgress()?.all() ?: emptyMap()

    fun derivedCountsFor(question: Question): com.yiqiu.shirohaquiz.sync.records.DerivedCounts =
        recordProgress()?.forKey(recordQuestionKey(question))
            ?: com.yiqiu.shirohaquiz.sync.records.DerivedCounts(0, 0, 0, 0)

    /**
     * 迁移期一致性探针：比对旧累计字段与派生值，**只记日志、绝不改正**。
     * 迁移或双写出 bug 时这里会先于用户报到 logcat。
     */
    fun recordConsistencyReport(): List<String> {
        val progress = recordProgress() ?: return emptyList()
        val legacy = wrongBook.associate { entry ->
            recordQuestionKey(entry.question) to
                com.yiqiu.shirohaquiz.sync.records.LegacyBaseline(entry.wrongCount, entry.rightCount)
        }
        val issues = progress.mismatches(legacy)
        issues.take(5).forEach { android.util.Log.w("RecordProgress", it) }
        return issues
    }

    private fun syncRecordStore(): com.yiqiu.shirohaquiz.sync.records.RecordEventStore? {
        val context = appContext ?: return null
        recordEventStore?.let { return it }
        val store = com.yiqiu.shirohaquiz.sync.records.RecordEventStore.forContext(context)
        // 老数据迁移：把现有累计量记成 legacyBaseline（不伪造事件），只跑一次。
        runCatching {
            val entries = wrongBook.associate { entry ->
                val key = com.yiqiu.shirohaquiz.sync.records.RecordKey.of(
                    entry.question.type.name,
                    entry.question.question,
                    entry.question.options.map { it.text },
                    entry.question.answer
                )
                key to com.yiqiu.shirohaquiz.sync.records.LegacyBaseline(entry.wrongCount, entry.rightCount)
            }
            store.migrateLegacyOnce(entries)
        }
        recordEventStore = store
        return store
    }

    /**
     * 过渡期双写：作答事件 + 旧累计字段。
     *
     * 顺序是硬约束——**先写事件（append + fsync），再推进旧字段**。事件写失败就直接抛，
     * 调用方因此不会推进 `wrongCount/rightCount`：宁可这次少算，也不能丢掉作答记录。
     * UI 改造完成后，旧字段降级为「派生缓存」，只剩事件是真相。
     */
    private fun recordAnswerEvent(bank: QuizBank?, question: Question, correct: Boolean, source: String) {
        val store = syncRecordStore() ?: return
        store.append(
            questionKey = com.yiqiu.shirohaquiz.sync.records.RecordKey.of(
                question.type.name,
                question.question,
                question.options.map { it.text },
                question.answer
            ),
            bankHint = com.yiqiu.shirohaquiz.sync.sync.SyncIdentity.identityKey(
                bank?.groupName,
                bank?.name ?: "未命名题库"
            ),
            correct = correct,
            source = source
        )
    }

    /**
     * 收藏/错题本的存在态变更必须留 tombstone：只把条目从列表里删掉是不够的——
     * 别的设备看到远端还有这条，下一轮就会把它拉回来（删除复活）。
     * `deleted=false` 表示重新加入，epoch 递增即合法复活。
     */
    private fun recordStateTombstone(
        kind: com.yiqiu.shirohaquiz.sync.records.RecordKind,
        question: Question,
        deleted: Boolean
    ) {
        val store = syncRecordStore() ?: return
        store.appendTombstone(
            kind = kind,
            targetKey = com.yiqiu.shirohaquiz.sync.records.RecordKey.of(
                question.type.name,
                question.question,
                question.options.map { it.text },
                question.answer
            ),
            deleted = deleted
        )
    }

    var examQuestions by mutableStateOf<List<Question>>(emptyList())
        private set
    var examIndex by mutableStateOf(0)
        private set
    var examDurationSeconds by mutableStateOf(0)
        private set
    var examRemainingSeconds by mutableStateOf(0)
        private set
    var examFinished by mutableStateOf(false)
        private set
    var examAutoSubmitted by mutableStateOf(false)
        private set
    var examOptionShuffleSeed by mutableStateOf(0L)
        private set
    var examOptionShuffleSessionEnabled by mutableStateOf(false)
        private set
    val examAnswers = mutableStateMapOf<String, List<String>>()
    private val examQuestionBankIds = mutableStateMapOf<String, String>()
    private val examQuestionBankNames = mutableStateMapOf<String, String>()
    private var examSessionScopeType by mutableStateOf<String?>(null)
    private var examSessionScopeName by mutableStateOf<String?>(null)
    var examTypeScores by mutableStateOf(defaultExamTypeScores())
        private set

    fun init(context: Context) {
        if (initialized) return
        awaitPendingPersists()
        recoverPendingCloudRestore(context)
        initialized = true
        appContext = context.applicationContext

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val needsQuestionIdIntegrityMigration =
            prefs.getInt(KEY_QUESTION_ID_INTEGRITY_MIGRATION_VERSION, 0) < QUESTION_ID_INTEGRITY_MIGRATION_VERSION
        migrateBankStorageIfNeeded(context, prefs)
        migrateQuestionMaterialsIfNeeded(context, prefs)
        // 索引模式：启动只解析 KB 级索引，题目体交给后台逐库补全。需要修复题目 id 的老数据走全量。
        val useBankIndex = prefs.getInt(KEY_BANK_STORAGE_VERSION, 0) >= BANK_STORAGE_VERSION &&
            !needsQuestionIdIntegrityMigration
        val restoredBanks = runCatching {
            if (useBankIndex) readStoredBankIndex(prefs) ?: readStoredBanks(context, prefs)
            else readStoredBanks(context, prefs)
        }.getOrDefault(emptyList())
        val restoredWrongBook = runCatching {
            parseWrongBookJson(prefs.getString(KEY_WRONG_BOOK, null))
        }.getOrDefault(emptyList())
        val restoredSlashedQuestions = runCatching {
            parseSlashedQuestionsJson(prefs.getString(KEY_SLASHED_QUESTIONS, null))
        }.getOrDefault(emptyList())
        val restoredFavoriteQuestions = runCatching {
            parseFavoriteQuestionsJson(prefs.getString(KEY_FAVORITE_QUESTIONS, null))
        }.getOrDefault(emptyList())
        val restoredStudyRecords = runCatching {
            parseStudyRecordsJson(prefs.getString(KEY_STUDY_RECORDS, null))
        }.getOrDefault(emptyList())
        val restoredSequentialProgress = runCatching {
            parseSequentialProgressJson(prefs.getString(KEY_PRACTICE_SEQUENTIAL_PROGRESS, null))
        }.getOrDefault(emptyMap())
        val restoredReciteSequentialProgress = runCatching {
            parseSequentialProgressJson(prefs.getString(KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS, null))
        }.getOrDefault(emptyMap())

        banks.clear()
        wrongBook.clear()
        slashedQuestions.clear()
        favoriteQuestions.clear()
        studyRecords.clear()
        practiceSequentialProgress.clear()
        practiceReciteSequentialProgress.clear()

        val restoredBankRepairs = if (needsQuestionIdIntegrityMigration) {
            restoredBanks
                .map(::sanitizeBankWithQuestionIdRepair)
                .filterNot { result ->
                    val bank = result.bank
                    bank.id == "demo-bank" || (bank.name == "示例题库" && bank.questions.isEmpty())
                }
        } else {
            emptyList()
        }
        val sanitizedRestoredBanks = if (needsQuestionIdIntegrityMigration) {
            restoredBankRepairs.map { it.bank }
        } else if (useBankIndex) {
            // 占位对象没有题目体：去 demo / sanitize 改为在 hydration 解析该库时做。
            restoredBanks
        } else {
            restoredBanks
                .map(::sanitizeBankWithoutQuestionIdRepair)
                .filterNot { bank ->
                    bank.id == "demo-bank" || (bank.name == "示例题库" && bank.questions.isEmpty())
                }
        }
        val restoredRepairByBankId = restoredBankRepairs
            .filter { it.idChanged }
            .associateBy { it.bank.id }
        val hasQuestionIdRepairs = restoredRepairByBankId.isNotEmpty()
        val migratedWrongBook = if (hasQuestionIdRepairs) {
            migrateWrongEntriesForQuestionIdRepair(restoredWrongBook, restoredRepairByBankId)
        } else {
            restoredWrongBook
        }
        val migratedSlashedQuestions = if (hasQuestionIdRepairs) {
            migrateSlashedEntriesForQuestionIdRepair(restoredSlashedQuestions, restoredRepairByBankId)
        } else {
            restoredSlashedQuestions
        }
        val migratedFavoriteQuestions = if (hasQuestionIdRepairs) {
            migrateFavoriteEntriesForQuestionIdRepair(restoredFavoriteQuestions, restoredRepairByBankId)
        } else {
            restoredFavoriteQuestions
        }
        val migratedStudyRecords = if (hasQuestionIdRepairs) {
            migrateStudyRecordsForQuestionIdRepair(restoredStudyRecords, restoredRepairByBankId)
        } else {
            restoredStudyRecords
        }
        banks.addAll(sanitizedRestoredBanks)
        sanitizedRestoredBanks.forEach(::registerMaterials)
        activeBankId = prefs.getString(KEY_ACTIVE_BANK_ID, sanitizedRestoredBanks.firstOrNull()?.id)
            ?.takeIf { id -> sanitizedRestoredBanks.any { it.id == id } }
            ?: sanitizedRestoredBanks.firstOrNull()?.id
        practiceScopeType = normalizePracticeScopeType(prefs.getString(KEY_PRACTICE_SCOPE_TYPE, PRACTICE_SCOPE_BANK))
        practiceScopeValue = prefs.getString(KEY_PRACTICE_SCOPE_VALUE, activeBankId.orEmpty()).orEmpty()
        ensureValidPracticeScope()
        practiceNextRequiresResult = prefs.getBoolean(KEY_PRACTICE_NEXT_REQUIRES_RESULT, false)
        rememberPracticeSettingsEnabled = prefs.getBoolean(KEY_REMEMBER_PRACTICE_SETTINGS, true)
        swipeNavigationEnabled = prefs.getBoolean(KEY_SWIPE_NAVIGATION_ENABLED, true)
        practiceAutoSubmitEnabled = prefs.getBoolean(KEY_PRACTICE_AUTO_SUBMIT_ENABLED, true)
        practiceAutoNextEnabled = prefs.getBoolean(KEY_PRACTICE_AUTO_NEXT_ENABLED, false)
        practiceBatchAutoNextEnabled = prefs.getBoolean(KEY_PRACTICE_BATCH_AUTO_NEXT_ENABLED, false)
        practiceInlineAnswerSettingsEnabled = prefs.getBoolean(KEY_PRACTICE_INLINE_ANSWER_SETTINGS_ENABLED, false)
        practiceReciteModeEnabled = prefs.getBoolean(KEY_PRACTICE_RECITE_MODE_ENABLED, false)
        practiceSlashEnabled = prefs.getBoolean(KEY_PRACTICE_SLASH_ENABLED, false)
        practiceQuickEditEnabled = prefs.getBoolean(KEY_PRACTICE_QUICK_EDIT_ENABLED, false)
        practiceOptionShuffleEnabled = prefs.getBoolean(KEY_PRACTICE_OPTION_SHUFFLE_ENABLED, false)
        practicePreferUnseenEnabled = prefs.getBoolean(KEY_PRACTICE_PREFER_UNSEEN_ENABLED, false)
        screenReaderAssistEnabled = prefs.getBoolean(KEY_SCREEN_READER_ASSIST_ENABLED, false)
        examAutoNextEnabled = prefs.getBoolean(KEY_EXAM_AUTO_NEXT_ENABLED, false)
        examOptionShuffleEnabled = prefs.getBoolean(KEY_EXAM_OPTION_SHUFFLE_ENABLED, false)
        wrongBookSmartReviewEnabled = prefs.getBoolean(KEY_WRONG_BOOK_SMART_REVIEW_ENABLED, false)
        wrongBookScopeMode = normalizeWrongBookScopeMode(
            prefs.getString(KEY_WRONG_BOOK_SCOPE_MODE, WRONG_BOOK_SCOPE_ALL_BANKS) ?: WRONG_BOOK_SCOPE_ALL_BANKS
        )
        wrongBookAdvancedReviewSettingsEnabled = prefs.getBoolean(
            KEY_WRONG_BOOK_ADVANCED_REVIEW_SETTINGS_ENABLED,
            true
        )
        rememberWrongBookStateEnabled = prefs.getBoolean(KEY_REMEMBER_WRONG_BOOK_STATE, false)
        rememberedWrongBookScopeKey = normalizeRememberedWrongBookScopeKey(
            value = prefs.getString(KEY_WRONG_BOOK_REMEMBERED_SCOPE_KEY, "all"),
            availableBanks = sanitizedRestoredBanks
        )
        rememberedWrongBookFilter = normalizeRememberedWrongBookFilter(
            prefs.getString(KEY_WRONG_BOOK_REMEMBERED_FILTER, "NOT_MASTERED")
        )
        rememberedWrongBookSort = normalizeRememberedWrongBookSort(
            prefs.getString(KEY_WRONG_BOOK_REMEMBERED_SORT, "RECENT_WRONG")
        )
        rememberedWrongBookTypeNames = normalizeRememberedWrongBookTypeNames(
            prefs.getString(KEY_WRONG_BOOK_REMEMBERED_TYPE_NAMES, defaultWrongBookTypeNames())
        )
        rememberedWrongBookReviewCountMode = normalizeRememberedWrongBookReviewCountMode(
            prefs.getString(KEY_WRONG_BOOK_REMEMBERED_REVIEW_COUNT_MODE, "ALL")
        )
        rememberedWrongBookCustomCount = prefs
            .getInt(KEY_WRONG_BOOK_REMEMBERED_CUSTOM_COUNT, 10)
            .coerceAtLeast(1)
        preferredPracticeQuestionCountMode = normalizePracticeCountMode(
            prefs.getString(KEY_PRACTICE_PREFERRED_COUNT_MODE, "custom") ?: "custom"
        )
        preferredPracticeCustomQuestionCount = prefs.getInt(KEY_PRACTICE_PREFERRED_CUSTOM_COUNT, 20).coerceAtLeast(1)
        preferredPracticeOrderMode = normalizePracticeOrderMode(
            prefs.getString(KEY_PRACTICE_PREFERRED_ORDER_MODE, PRACTICE_ORDER_SEQUENTIAL) ?: PRACTICE_ORDER_SEQUENTIAL
        )
        preferredPracticeTypeNames = prefs.getString(KEY_PRACTICE_PREFERRED_TYPE_NAMES, "") ?: ""
        preferredPracticeMode = normalizePracticeMode(
            prefs.getString(KEY_PRACTICE_PREFERRED_MODE, PRACTICE_MODE_INSTANT) ?: PRACTICE_MODE_INSTANT
        )
        preferredPracticeBatchSizeMode = normalizePracticeBatchSizeMode(
            prefs.getString(KEY_PRACTICE_PREFERRED_BATCH_SIZE_MODE, "10") ?: "10"
        )
        preferredPracticeBatchCustomSize = prefs.getInt(KEY_PRACTICE_PREFERRED_BATCH_CUSTOM_SIZE, 10).coerceAtLeast(1)
        rememberExamSettingsEnabled = prefs.getBoolean(KEY_REMEMBER_EXAM_SETTINGS, true)
        preferredExamQuestionCountMode = normalizeExamCountMode(
            prefs.getString(KEY_EXAM_PREFERRED_COUNT_MODE, "100") ?: "100"
        )
        preferredExamCustomQuestionCount = prefs.getInt(KEY_EXAM_PREFERRED_CUSTOM_COUNT, 20).coerceAtLeast(1)
        preferredExamDurationMinutes = prefs.getInt(KEY_EXAM_PREFERRED_DURATION_MINUTES, 30).coerceIn(1, 999)
        preferredExamGroupMode = normalizeExamGroupMode(
            prefs.getString(KEY_EXAM_PREFERRED_GROUP_MODE, "random") ?: "random"
        )
        preferredExamTypeCountsText = prefs.getString(KEY_EXAM_PREFERRED_TYPE_COUNTS, "") ?: ""
        preferredExamTypeScoresText = prefs.getString(KEY_EXAM_PREFERRED_TYPE_SCORES, "") ?: ""
        startupSplashEnabled = prefs.getBoolean(KEY_STARTUP_SPLASH_ENABLED, true)
        darkThemeEnabled = prefs.getBoolean(KEY_DARK_THEME_ENABLED, false)
        customBackgroundEnabled = prefs.getBoolean(KEY_CUSTOM_BACKGROUND_ENABLED, false)
        customBackgroundVersion = prefs.getInt(KEY_CUSTOM_BACKGROUND_VERSION, 0)
        contentSurfaceAlpha = prefs.getFloat(KEY_CONTENT_SURFACE_ALPHA, -1f)
        cardAnimationEnabled = prefs.getBoolean(KEY_CARD_ANIMATION_ENABLED, true)
        shirohaModeEnabled = prefs.getBoolean(KEY_SHIROHA_MODE_ENABLED, false)
        tabletSideNavigationEnabled = prefs.getBoolean(KEY_TABLET_SIDE_NAVIGATION_ENABLED, false)
        phoneInkAnnotationsEnabled = prefs.getBoolean(KEY_PHONE_INK_ANNOTATIONS_ENABLED, false)
        latexRenderEnabled = prefs.getBoolean(KEY_LATEX_RENDER_ENABLED, true)
        questionFontSizeMode = normalizeReadingSizeMode(prefs.getString(KEY_QUESTION_FONT_SIZE_MODE, "standard"))
        optionFontSizeMode = normalizeReadingSizeMode(prefs.getString(KEY_OPTION_FONT_SIZE_MODE, "standard"))
        compactOptionsEnabled = prefs.getBoolean(KEY_COMPACT_OPTIONS_ENABLED, false)
        aiProvider = prefs.getString(KEY_AI_PROVIDER, "DeepSeek") ?: "DeepSeek"
        aiApiBaseUrl = prefs.getString(KEY_AI_API_BASE_URL, "") ?: ""
        val loadedAiKey = aiKeyStore(context).load()
        aiApiKey = loadedAiKey.apiKey
        aiCredentialWarning = loadedAiKey.warning
        aiModelName = prefs.getString(KEY_AI_MODEL_NAME, "") ?: ""
        loadedAiKey.configuration?.let { configuration ->
            aiProvider = configuration.provider
            aiApiBaseUrl = configuration.apiBaseUrl
            aiModelName = configuration.modelName
        }
        aiRefactorEnabled = prefs.getBoolean(KEY_AI_REFACTOR_ENABLED, false)
        aiReviewEnabled = prefs.getBoolean(KEY_AI_REVIEW_ENABLED, false)
        aiAnalysisEnabled = prefs.getBoolean(KEY_AI_ANALYSIS_ENABLED, false)
        aiSingleQuestionAnalysisEnabled = prefs.getBoolean(KEY_AI_SINGLE_QUESTION_ANALYSIS_ENABLED, false)
        aiStreamEnabled = prefs.getBoolean(KEY_AI_STREAM_ENABLED, true)
        aiMissingAnswerReferenceEnabled = prefs.getBoolean(KEY_AI_MISSING_ANSWER_REFERENCE_ENABLED, false)
        aiOnlyAnomaly = prefs.getBoolean(KEY_AI_ONLY_ANOMALY, true)
        aiRequireConfirm = prefs.getBoolean(KEY_AI_REQUIRE_CONFIRM, true)
        aiMaxQuestions = prefs.getInt(KEY_AI_MAX_QUESTIONS, 20).coerceIn(5, 100)
        aiTimeoutSeconds = prefs.getInt(KEY_AI_TIMEOUT_SECONDS, 120).coerceIn(15, 180)
        aiRefactorMaxChars = prefs.getInt(KEY_AI_REFACTOR_MAX_CHARS, 30000).coerceIn(5000, 80000)

        wrongBook.addAll(migratedWrongBook.map(::sanitizeWrongEntry))
        favoriteQuestions.addAll(sanitizeFavoriteEntries(migratedFavoriteQuestions))
        if (useBankIndex) {
            // 索引模式下题目体尚未解析：按题干键/题数校验会把斩题与顺序进度整体误判为失效，
            // 因此原样保留，等对应库被解析后再由加载路径处理。
            slashedQuestions.addAll(migratedSlashedQuestions)
            practiceSequentialProgress.putAll(restoredSequentialProgress)
            practiceReciteSequentialProgress.putAll(restoredReciteSequentialProgress)
        } else {
            slashedQuestions.addAll(sanitizeSlashedEntries(migratedSlashedQuestions, sanitizedRestoredBanks))
            practiceSequentialProgress.putAll(sanitizeSequentialProgress(restoredSequentialProgress, sanitizedRestoredBanks))
            practiceReciteSequentialProgress.putAll(
                sanitizeSequentialProgress(restoredReciteSequentialProgress, sanitizedRestoredBanks)
            )
        }
        studyRecords.addAll(migratedStudyRecords)
        val questionIdIntegrityChanged = needsQuestionIdIntegrityMigration && (
            restoredBankRepairs.any { it.idChanged } ||
                migratedWrongBook != restoredWrongBook ||
                migratedSlashedQuestions != restoredSlashedQuestions ||
                migratedFavoriteQuestions != restoredFavoriteQuestions ||
                migratedStudyRecords != restoredStudyRecords
            )
        if (sanitizedRestoredBanks != restoredBanks || questionIdIntegrityChanged) {
            markAllContentDirty()
            persist()
        }
        if (needsQuestionIdIntegrityMigration) {
            prefs.edit()
                .putInt(KEY_QUESTION_ID_INTEGRITY_MIGRATION_VERSION, QUESTION_ID_INTEGRITY_MIGRATION_VERSION)
                .apply()
        }
        // Loading runs the sanitizers unconditionally, so in-memory content can differ from disk even
        // when no persist() ran above. Keep the previous "first persist after init rewrites content"
        // behaviour: mark everything now, let the next persist() flush it.
        markAllContentDirty()
    }

    fun importBank(
    context: Context,
    name: String,
    questions: List<Question>,
    groupName: String = DEFAULT_BANK_GROUP_NAME,
    bookName: String = ""
) {
    appContext = context.applicationContext
    val cleanGroupName = normalizeBankGroupName(groupName)
    // name 首尾空白精确相等（ trim + equals ），groupName 规范化后相等
    val cleanName = name.trim().ifBlank { "导入题库" }
    
    // ── guard：按 (groupName, bookName) 去重；bookName 为空时退化为 (groupName, name) ─────────
    val existingBank = if (bookName.isNotBlank()) {
        // 同一本书的不同章节应归入同一库，只按 groupName + bookName 匹配
        banks.firstOrNull {
            normalizeBankGroupName(it.groupName) == cleanGroupName &&
            it.bookName == bookName
        }
    } else {
        // 兼容旧数据：bookName 为空时退回旧逻辑，不跨 bookName 合并
        banks.firstOrNull {
            normalizeBankGroupName(it.groupName) == cleanGroupName && it.name == cleanName
        }
    }
    if (existingBank != null) {
        // 合并去重：按题目 id 去重后追加进原库 questions
        val importedAssetDir = File(context.filesDir, "question_assets/import_json_${System.currentTimeMillis()}").apply { mkdirs() }
        val newQuestions = questions.map { question ->
            val normalized = normalizeImportedQuestionAssets(question, emptyMap(), importedAssetDir)
            // 题目 category 为空时，写入本次导入的章节名（即传入的 name）
            if (normalized.category.isBlank()) {
                normalized.copy(category = cleanName)
            } else {
                normalized
            }
        }
        val existingIds = existingBank.questions.map { it.id }.toSet()
        val uniqueNewQuestions = newQuestions.filter { it.id !in existingIds }
        if (uniqueNewQuestions.isNotEmpty()) {
            val appendedQuestions = sanitizeBank(
                existingBank.copy(questions = existingBank.questions + uniqueNewQuestions)
            ).questions
            val bankIndex = banks.indexOfFirst { it.id == existingBank.id }
            if (bankIndex >= 0) {
                banks[bankIndex] = existingBank.copy(questions = appendedQuestions)
                markContentDirty(KEY_BANKS)
                markBankDirty(existingBank.id)
                persist()
            }
        }
        // 更新活跃 bank 与练习范围，重置后直接返回（不新建分片库）
        activeBankId = existingBank.id
        practiceScopeType = PRACTICE_SCOPE_BANK
        practiceScopeValue = existingBank.id
        resetPracticeState()
        resetExam()
        return
    }
    // ── 无同名库：按原逻辑新建 ──────────────────────────────────────────────
    val cleanNameFinal = uniqueBankNameInGroup(cleanName, cleanGroupName)
    // 库名：bookName 非空时用 bookName（书名），为空时用章节名 cleanNameFinal
    val bankName = if (bookName.isNotBlank()) bookName else cleanNameFinal
    val importedAssetDir = File(context.filesDir, "question_assets/import_json_${System.currentTimeMillis()}").apply { mkdirs() }
    val bank = sanitizeBank(
        QuizBank(
            id = "bank_${System.currentTimeMillis()}",
            name = bankName,
            bookName = bookName,
            questions = questions.map { question ->
                val normalized = normalizeImportedQuestionAssets(question, emptyMap(), importedAssetDir)
                // 题目 category 为空时，写入本次导入的章节名（即传入的 name）
                if (normalized.category.isBlank()) {
                    normalized.copy(category = cleanName)
                } else {
                    normalized
                }
            },
            groupName = cleanGroupName
        )
    )
    banks += bank
    activeBankId = bank.id
    markContentDirty(KEY_BANKS, KEY_ACTIVE_BANK_ID)
    markBankDirty(bank.id)
    practiceScopeType = PRACTICE_SCOPE_BANK
    practiceScopeValue = bank.id
    resetPracticeState()
    resetExam()
    persist()
}

    fun appendQuestionsToBank(context: Context, bankId: String, newQuestions: List<Question>): Boolean {
        appContext = context.applicationContext
        val bankIndex = banks.indexOfFirst { it.id == bankId }
        if (bankIndex < 0) return false
        val bank = banks[bankIndex]
        val importedAssetDir = File(context.filesDir, "question_assets/import_json_${System.currentTimeMillis()}").apply { mkdirs() }
        ensureBankLoaded(bankId)
        val appendedQuestions = sanitizeBank(
            bank.copy(
                questions = bank.questions + newQuestions.map { question ->
                    normalizeImportedQuestionAssets(question, emptyMap(), importedAssetDir)
                }
            )
        ).questions
        banks[bankIndex] = bank.copy(questions = appendedQuestions)
        markContentDirty(KEY_BANKS)
        markBankDirty(bankId)
        if (activeBankId == bankId) {
            resetPracticeState()
            resetExam()
        }
        persist()
        return true
    }

    fun setActiveBank(context: Context, bankId: String) {
        appContext = context.applicationContext
        if (banks.none { it.id == bankId }) return
        // 切章节/切库前先把当前练习进度落盘，避免返回时从头开始
        persistPracticeSessionSnapshot(sync = true)
        // 只有仍在练习中才用当前内存写旧 scope；若已退出（内存被 reset 清空），
        // 绝不能写——否则会把旧题库已存好的进度覆盖成 index=0/questionsJson=[]。
        if (practiceStartedAt != null && practiceQuestions.isNotEmpty()) {
            val oldScopeKey = currentPracticeScopeKey()
            val answeredKeys = practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) }
            val answeredDetails = practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
            savePracticeProgressSync(oldScopeKey, practiceIndex, answeredKeys, practiceDraftSelections.toMap(), answeredDetails)
        }
        activeBankId = bankId
        practiceScopeType = PRACTICE_SCOPE_BANK
        practiceScopeValue = bankId
        markContentDirty(KEY_ACTIVE_BANK_ID)
        // The current practice session is a snapshot. Switching the default bank/scope
        // only affects the next session and must not discard an unfinished practice.
        resetExam()
        persist()
    }

    fun setPracticeGroupScope(context: Context, groupName: String): Boolean {
        appContext = context.applicationContext
        val cleanGroupName = normalizeBankGroupName(groupName)
        if (banks.none { normalizeBankGroupName(it.groupName) == cleanGroupName }) return false
        // 切章节/切范围前先把当前练习进度落盘；已退出则不写，避免空内存覆盖旧进度
        persistPracticeSessionSnapshot(sync = true)
        if (practiceStartedAt != null && practiceQuestions.isNotEmpty()) {
            val oldScopeKey = currentPracticeScopeKey()
            val answeredKeys = practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) }
            val answeredDetails = practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
            savePracticeProgressSync(oldScopeKey, practiceIndex, answeredKeys, practiceDraftSelections.toMap(), answeredDetails)
        }
        practiceScopeType = PRACTICE_SCOPE_GROUP
        practiceScopeValue = cleanGroupName
        // Keep an already-started practice unchanged; this scope is used next time.
        persist()
        return true
    }

    fun setPracticeBankScope(context: Context, bankId: String): Boolean {
        appContext = context.applicationContext
        if (banks.none { it.id == bankId }) return false
        // 切章节/切范围前先把当前练习进度落盘；已退出则不写，避免空内存覆盖旧进度
        persistPracticeSessionSnapshot(sync = true)
        if (practiceStartedAt != null && practiceQuestions.isNotEmpty()) {
            val oldScopeKey = currentPracticeScopeKey()
            val answeredKeys = practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) }
            val answeredDetails = practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
            savePracticeProgressSync(oldScopeKey, practiceIndex, answeredKeys, practiceDraftSelections.toMap(), answeredDetails)
        }
        practiceScopeType = PRACTICE_SCOPE_BANK
        practiceScopeValue = bankId
        // Keep an already-started practice unchanged; this scope is used next time.
        persist()
        return true
    }

    fun deleteBank(context: Context, bankId: String) {
        appContext = context.applicationContext
        val removingBank = banks.firstOrNull { it.id == bankId } ?: return
        val removedGroupName = normalizeBankGroupName(removingBank.groupName)
        val removingActive = activeBankId == bankId
        banks.removeAll { it.id == bankId }
        wrongBook.removeAll { it.bankId == bankId }
        slashedQuestions.removeAll { it.bankId == bankId }
        favoriteQuestions.removeAll { it.bankId == bankId }
        practiceSequentialProgress.remove(bankId)
        practiceSequentialProgress.remove("BANK:$bankId")
        practiceReciteSequentialProgress.remove(bankId)
        practiceReciteSequentialProgress.remove("BANK:$bankId")
        studyRecords.removeAll { it.bankId == bankId }
        if (rememberedWrongBookScopeKey == "bank:$bankId") {
            rememberedWrongBookScopeKey = "all"
        }

        if (removingActive || banks.none { it.id == activeBankId }) {
            activeBankId = banks.firstOrNull()?.id
        }
        markAllContentDirty()
        unloadedBankIds.remove(bankId)
        indexedBankQuestionCounts.remove(bankId)
        runCatching { bankStorageFile(context, bankId).delete() }
        clampGroupSequentialProgress(removedGroupName)
        ensureValidPracticeScope()
        resetPracticeState()
        resetExam()
        persist()
    }


    fun renameBank(context: Context, bankId: String, newName: String): Boolean {
        val currentGroup = banks.firstOrNull { it.id == bankId }?.groupName ?: DEFAULT_BANK_GROUP_NAME
        return updateBankInfo(context, bankId, currentGroup, newName)
    }

    fun updateBankInfo(context: Context, bankId: String, newGroupName: String, newName: String): Boolean {
        appContext = context.applicationContext
        ensureBankLoaded(bankId)
        val index = banks.indexOfFirst { it.id == bankId }
        if (index < 0) return false
        val cleanGroupName = normalizeBankGroupName(newGroupName)
        val cleanName = uniqueBankNameForRename(
            rawName = newName.trim().ifBlank { "未命名题库" },
            groupName = cleanGroupName,
            bankId = bankId
        )
        val current = banks[index]
        val oldGroupName = normalizeBankGroupName(current.groupName)
        banks[index] = current.copy(name = cleanName, groupName = cleanGroupName)
        if (oldGroupName != cleanGroupName) {
            clampGroupSequentialProgress(oldGroupName)
            clampGroupSequentialProgress(cleanGroupName)
        }

        for (i in wrongBook.indices) {
            val entry = wrongBook[i]
            if (entry.bankId == bankId) {
                wrongBook[i] = entry.copy(bankName = cleanName)
            }
        }
        for (i in favoriteQuestions.indices) {
            val entry = favoriteQuestions[i]
            if (entry.bankId == bankId) {
                favoriteQuestions[i] = entry.copy(bankName = cleanName)
            }
        }
        for (i in studyRecords.indices) {
            val record = studyRecords[i]
            val updatedResults = record.questionResults.map { result ->
                if (result.sourceBankId == bankId) result.copy(sourceBankName = cleanName) else result
            }
            if (record.bankId == bankId || updatedResults != record.questionResults) {
                studyRecords[i] = record.copy(
                    bankName = if (record.bankId == bankId) cleanName else record.bankName,
                    questionResults = updatedResults
                )
            }
        }
        if (practiceScopeType == PRACTICE_SCOPE_GROUP && practiceScopeValue == oldGroupName && banks.none { normalizeBankGroupName(it.groupName) == oldGroupName }) {
            fallbackPracticeScopeToActiveBank()
        }
        markBankDirty(bankId)
        markContentDirty(
            KEY_BANKS, KEY_WRONG_BOOK, KEY_FAVORITE_QUESTIONS, KEY_STUDY_RECORDS,
            KEY_PRACTICE_SEQUENTIAL_PROGRESS, KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS
        )
        persist()
        return true
    }

    fun updateQuestion(context: Context, bankId: String, updatedQuestion: Question): Boolean {
        appContext = context.applicationContext
        ensureBankLoaded(bankId)
        val bankIndex = banks.indexOfFirst { it.id == bankId }
        if (bankIndex < 0) return false
        val bank = banks[bankIndex]
        val questionIndex = bank.questions.indexOfFirst { it.id == updatedQuestion.id }
        if (questionIndex < 0) return false

        val cleanQuestion = sanitizeQuestion(updatedQuestion)
        val updatedQuestions = bank.questions.toMutableList().also { it[questionIndex] = cleanQuestion }
        banks[bankIndex] = bank.copy(questions = updatedQuestions)
        markContentDirty(KEY_BANKS, KEY_WRONG_BOOK)
        markBankDirty(bankId)

        for (i in wrongBook.indices) {
            val entry = wrongBook[i]
            if (entry.bankId == bankId && entry.question.id == cleanQuestion.id) {
                wrongBook[i] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = cleanQuestion
                )
            }
        }

        if (activeBankId == bankId) {
            resetPracticeState()
            resetExam()
        }
        persist()
        return true
    }

    fun replaceBankQuestions(context: Context, bankId: String, questions: List<Question>): Boolean {
        appContext = context.applicationContext
        // 组进度需要组内题数：只补全该库所在分组，不碰其它库。
        ensureBanksLoaded(groupBankIdsOf(banks.firstOrNull { it.id == bankId }?.groupName))
        val bankIndex = banks.indexOfFirst { it.id == bankId }
        if (bankIndex < 0) return false

        val bank = banks[bankIndex]
        val cleanQuestions = sanitizeBank(bank.copy(questions = questions)).questions
        banks[bankIndex] = bank.copy(questions = cleanQuestions)
        markBankDirty(bankId)
        markContentDirty(
            KEY_BANKS, KEY_WRONG_BOOK, KEY_FAVORITE_QUESTIONS, KEY_SLASHED_QUESTIONS,
            KEY_PRACTICE_SEQUENTIAL_PROGRESS, KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS
        )

        val questionById = cleanQuestions.associateBy { it.id }
        for (i in wrongBook.indices.reversed()) {
            val entry = wrongBook[i]
            if (entry.bankId == bankId) {
                val updatedQuestion = questionById[entry.question.id]
                if (updatedQuestion == null) {
                    wrongBook.removeAt(i)
                } else {
                    wrongBook[i] = entry.copy(
                        bankName = banks[bankIndex].name,
                        question = updatedQuestion
                    )
                }
            }
        }
        for (i in favoriteQuestions.indices.reversed()) {
            val entry = favoriteQuestions[i]
            if (entry.bankId != bankId) continue
            val updatedQuestion = questionById[entry.question.id]
            if (updatedQuestion == null) {
                favoriteQuestions.removeAt(i)
            } else {
                favoriteQuestions[i] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = updatedQuestion
                )
            }
        }
        val validQuestionKeys = cleanQuestions.map(::questionKey).toSet()
        slashedQuestions.removeAll { it.bankId == bankId && it.questionKey !in validQuestionKeys }
        val bankProgressKey = "BANK:$bankId"
        val legacyProgress = practiceSequentialProgress.remove(bankId)
        val savedProgress = practiceSequentialProgress[bankProgressKey] ?: legacyProgress
        savedProgress?.let { index ->
            if (cleanQuestions.isEmpty()) {
                practiceSequentialProgress.remove(bankProgressKey)
            } else {
                practiceSequentialProgress[bankProgressKey] = index.coerceIn(0, cleanQuestions.lastIndex)
            }
        }
        practiceReciteSequentialProgress[bankProgressKey]?.let { index ->
            if (cleanQuestions.isEmpty()) {
                practiceReciteSequentialProgress.remove(bankProgressKey)
            } else {
                practiceReciteSequentialProgress[bankProgressKey] = index.coerceIn(0, cleanQuestions.lastIndex)
            }
        }
        val affectedGroupKey = "GROUP:${normalizeBankGroupName(banks[bankIndex].groupName)}"
        val groupSize = banks
            .filter { normalizeBankGroupName(it.groupName) == normalizeBankGroupName(banks[bankIndex].groupName) }
            .sumOf { it.questions.count { question -> !isQuestionSlashed(it.id, question) } }
        practiceSequentialProgress[affectedGroupKey]?.let { index ->
            if (groupSize <= 0) practiceSequentialProgress.remove(affectedGroupKey)
            else practiceSequentialProgress[affectedGroupKey] = index.coerceIn(0, groupSize - 1)
        }
        practiceReciteSequentialProgress[affectedGroupKey]?.let { index ->
            if (groupSize <= 0) practiceReciteSequentialProgress.remove(affectedGroupKey)
            else practiceReciteSequentialProgress[affectedGroupKey] = index.coerceIn(0, groupSize - 1)
        }

        if (activeBankId == bankId) {
            resetPracticeState()
            resetExam()
        }
        persist()
        return true
    }

    fun deleteQuestion(context: Context, bankId: String, questionId: String): Boolean {
        appContext = context.applicationContext
        val bank = banks.firstOrNull { it.id == bankId } ?: return false
        val updatedQuestions = bank.questions.filterNot { it.id == questionId }
        if (updatedQuestions.size == bank.questions.size) return false
        return replaceBankQuestions(context, bankId, updatedQuestions)
    }

    fun activeBank(): QuizBank? = banks.firstOrNull { it.id == activeBankId } ?: banks.firstOrNull()

    fun isGroupPracticeScope(): Boolean = practiceScopeType == PRACTICE_SCOPE_GROUP

    fun currentPracticeScopeKey(): String {
        ensureValidPracticeScope()
        return if (practiceScopeType == PRACTICE_SCOPE_GROUP) {
            "GROUP:${normalizeBankGroupName(practiceScopeValue)}"
        } else {
            "BANK:${currentPracticeScopeBank()?.id.orEmpty()}"
        }
    }

    fun currentPracticeScopeLabel(): String {
        ensureValidPracticeScope()
        return if (practiceScopeType == PRACTICE_SCOPE_GROUP) {
            normalizeBankGroupName(practiceScopeValue)
        } else {
            currentPracticeScopeBank()?.name ?: "当前题库"
        }
    }

    fun currentPracticeScopeSummary(): String {
        val scopeBanks = currentPracticeScopeBanks()
        val total = scopeBanks.sumOf { bank -> bankQuestionCount(bank.id, excludeSubjective = true) }
        return if (practiceScopeType == PRACTICE_SCOPE_GROUP) {
            "${scopeBanks.size} 个题库 · $total 题"
        } else {
            "$total 题"
        }
    }

    fun currentPracticeScopeBanks(): List<QuizBank> {
        ensureValidPracticeScope()
        return if (practiceScopeType == PRACTICE_SCOPE_GROUP) {
            val cleanGroup = normalizeBankGroupName(practiceScopeValue)
            banks.filter { normalizeBankGroupName(it.groupName) == cleanGroup }
        } else {
            listOfNotNull(currentPracticeScopeBank())
        }
    }

    private fun currentPracticeScopeBank(): QuizBank? {
        val scoped = banks.firstOrNull { it.id == practiceScopeValue }
        return scoped ?: activeBank()
    }

    fun activePracticePoolSources(bank: QuizBank? = null): List<PracticeQuestionSource> {
        // 只解析本次练习范围内的库（通常 1 个），绝不触发全量加载。
        if (bank != null) {
            ensureBanksLoaded(listOf(bank.id))
        } else {
            ensureBanksLoaded(currentPracticeScopeBanks().map { it.id })
        }
        val scopeBanks = bank?.let { selected -> listOfNotNull(banks.firstOrNull { it.id == selected.id }) }
            ?: currentPracticeScopeBanks()
        return scopeBanks.flatMap { sourceBank ->
            sourceBank.questions
                .filterNot { isQuestionSlashed(sourceBank.id, it) }
                .filter { it.type in objectiveQuestionTypes() }
                .map { question ->
                    PracticeQuestionSource(
                        bankId = sourceBank.id,
                        bankName = sourceBank.name,
                        groupName = normalizeBankGroupName(sourceBank.groupName),
                        question = question
                    )
                }
        }
    }

    fun currentPracticeQuestion(): Question? {
        val questions = activePracticeQuestions()
        if (questions.isEmpty()) return null
        val minIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchStartIndex() else 0
        val maxIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchEndIndex() else questions.lastIndex
        val safeIndex = practiceIndex.coerceIn(minIndex, maxIndex)
        if (safeIndex != practiceIndex) practiceIndex = safeIndex
        return questions[safeIndex]
    }

    fun currentPracticeSessionKey(): String? = practiceSessionKeyAt(practiceIndex)

    fun practiceSessionKeyAt(index: Int): String? = practiceQuestionSessionKeys.getOrNull(index)

    fun currentPracticeSourceBank(): QuizBank? = bankForPracticeIndex(practiceIndex)

    fun canSlashCurrentPracticeQuestion(): Boolean {
        if (!practiceSlashEnabled || currentPracticeQuestion() == null) return false
        return practiceSourceLabel !in setOf("错题本", "今日复习", "收藏夹")
    }

    fun activePracticeQuestions(): List<Question> {
        return practiceQuestions.ifEmpty { activePracticePoolQuestions() }
    }

    fun activePracticePoolQuestions(bank: QuizBank? = null): List<Question> {
        return activePracticePoolSources(bank).map { it.question }
    }

    fun practiceAvailableQuestionCount(bank: QuizBank? = null): Int = activePracticePoolSources(bank).size

    fun sequentialPracticeProgressValue(progressKey: String, reciteMode: Boolean = practiceReciteModeEnabled): Int {
        val progress = if (reciteMode) practiceReciteSequentialProgress else practiceSequentialProgress
        return (progress[progressKey] ?: 0).coerceAtLeast(0)
    }

    fun sequentialPracticeProgressIndex(
        bank: QuizBank? = null,
        allowedTypes: Set<QuestionType> = QuestionType.values().toSet(),
        reciteMode: Boolean = practiceReciteModeEnabled
    ): Int {
        val sourceSize = sequentialPracticeSource(bank, allowedTypes).size
        if (sourceSize <= 0) return 0
        val progressKey = sequentialProgressKey(bank)
        return sequentialPracticeProgressValue(progressKey, reciteMode).coerceIn(0, sourceSize - 1)
    }

    fun sequentialPracticeRangePreview(
        questionCount: Int,
        allowedTypes: Set<QuestionType>,
        startMode: String = SEQUENTIAL_START_LAST,
        customStartNumber: Int = 1,
        bank: QuizBank? = null,
        reciteMode: Boolean = practiceReciteModeEnabled
    ): Pair<Int, Int>? {
        val source = sequentialPracticeSource(bank, allowedTypes)
        if (source.isEmpty()) return null
        val startIndex = resolveSequentialPracticeStartIndex(
            progressKey = sequentialProgressKey(bank),
            sourceSize = source.size,
            startMode = startMode,
            customStartNumber = customStartNumber,
            reciteMode = reciteMode
        )
        val count = questionCount.coerceIn(1, source.size)
        val endIndex = (startIndex + count - 1).coerceAtMost(source.lastIndex)
        return (startIndex + 1) to (endIndex + 1)
    }

    fun startSequentialPracticeSession(
        questionCount: Int,
        allowedTypes: Set<QuestionType>,
        startMode: String = SEQUENTIAL_START_LAST,
        customStartNumber: Int = 1,
        practiceMode: String = PRACTICE_MODE_INSTANT,
        batchGroupSize: Int = preferredPracticeBatchGroupSize()
    ): Boolean {
        val source = sequentialPracticeSource(null, allowedTypes)
        if (source.isEmpty()) return false
        val progressKey = sequentialProgressKey(null)
        val useReciteProgress = practiceReciteModeEnabled
        val startIndex = resolveSequentialPracticeStartIndex(
            progressKey = progressKey,
            sourceSize = source.size,
            startMode = startMode,
            customStartNumber = customStartNumber,
            reciteMode = useReciteProgress
        )
        val count = questionCount.coerceIn(1, source.size)
        // 取题集从第 0 题开始、数量 = count，不受已做题影响；已做只决定续做时的落点，不截取题集
        val selectedSources = source.take(count)
        if (selectedSources.isEmpty()) return false
        // 续做时跳转到第一道未做的题（用已答记录判断）；若全做完则回到第 0 题（已完成标记由文案层处理）
        val practicedKeys = practicedQuestionKeys()
        val restoreIndex = selectedSources.indexOfFirst {
            practiceHistoryKey(it.bankId, it.question.id) !in practicedKeys
        }.takeIf { it >= 0 } ?: 0
        val started = startPracticeSession(
            questionCount = selectedSources.size,
            allowedTypes = allowedTypes.ifEmpty { objectiveQuestionTypes() },
            sourceItems = selectedSources,
            sourceLabel = currentPracticeScopeLabel(),
            randomize = false,
            practiceMode = practiceMode,
            batchGroupSize = batchGroupSize.coerceIn(1, selectedSources.size),
            sessionScopeType = practiceScopeType,
            sessionScopeName = currentPracticeScopeLabel()
        )
        if (started) {
            practiceIndex = restoreIndex
            val nextIndex = startIndex + selectedSources.size
            practiceSequentialBankId = progressKey
            practiceSequentialStartIndex = startIndex
            practiceSequentialUsesReciteProgress = useReciteProgress
            practiceSequentialNextIndexAfterComplete = if (nextIndex >= source.size) 0 else nextIndex
        }
        return started
    }

    fun resetSequentialPracticeProgress(
        context: Context,
        bankId: String = "",
        reciteMode: Boolean = practiceReciteModeEnabled
    ) {
        appContext = context.applicationContext
        val key = if (bankId.isNotBlank()) "BANK:$bankId" else currentPracticeScopeKey()
        val progress = if (reciteMode) practiceReciteSequentialProgress else practiceSequentialProgress
        progress[key] = 0
        markContentDirty(KEY_PRACTICE_SEQUENTIAL_PROGRESS, KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)
        persist()
    }

    private fun sequentialPracticeSource(bank: QuizBank?, allowedTypes: Set<QuestionType>): List<PracticeQuestionSource> {
        val selectedTypes = allowedTypes.ifEmpty { objectiveQuestionTypes() }
        return activePracticePoolSources(bank).filter { it.question.type in selectedTypes }
    }

    private fun sequentialProgressKey(bank: QuizBank?): String {
        return bank?.let { "BANK:${it.id}" } ?: currentPracticeScopeKey()
    }

    private fun resolveSequentialPracticeStartIndex(
        progressKey: String,
        sourceSize: Int,
        startMode: String,
        customStartNumber: Int,
        reciteMode: Boolean
    ): Int {
        if (sourceSize <= 0) return 0
        return when (startMode) {
            SEQUENTIAL_START_FIRST -> 0
            SEQUENTIAL_START_CUSTOM -> (customStartNumber - 1).coerceIn(0, sourceSize - 1)
            else -> sequentialPracticeProgressValue(progressKey, reciteMode).coerceIn(0, sourceSize - 1)
        }
    }

    fun startPracticeSession(
        questionCount: Int,
        allowedTypes: Set<QuestionType>,
        sourceQuestions: List<Question>? = null,
        sourceLabel: String = "",
        randomize: Boolean = true,
        practiceMode: String = PRACTICE_MODE_INSTANT,
        batchGroupSize: Int = preferredPracticeBatchGroupSize(),
        sourceBankIds: Map<String, String>? = null,
        sourceItems: List<PracticeQuestionSource>? = null,
        sessionScopeType: String? = null,
        sessionScopeName: String? = null
    ): Boolean {
        // 题序随机由设置决定：顺序模式不打乱，其余模式打乱（保留参数兼容旧调用）
        val shouldRandomize = preferredPracticeOrderMode != PRACTICE_ORDER_SEQUENTIAL
        val selectedTypes = allowedTypes.ifEmpty { objectiveQuestionTypes() }
        val fallbackBank = activeBank()
        val rawItems = when {
            sourceItems != null -> sourceItems
            sourceQuestions != null -> sourceQuestions.map { question ->
                val bankId = sourceBankIds?.get(question.id) ?: fallbackBank?.id.orEmpty()
                val bank = banks.firstOrNull { it.id == bankId } ?: fallbackBank
                PracticeQuestionSource(
                    bankId = bank?.id.orEmpty(),
                    bankName = bank?.name.orEmpty(),
                    groupName = normalizeBankGroupName(bank?.groupName),
                    question = question
                )
            }
            else -> activePracticePoolSources()
        }
        val filteredItems = rawItems.filter { it.question.type in selectedTypes }
        if (filteredItems.isEmpty()) return false
        val count = questionCount.coerceIn(1, filteredItems.size)
        val selectedItems = if (shouldRandomize) {
            val randomizedItems = if (practicePreferUnseenEnabled) {
                val practicedKeys = practicedQuestionKeys()
                val (unseenItems, seenItems) = filteredItems.partition { item ->
                    practiceHistoryKey(item.bankId, item.question.id) !in practicedKeys
                }
                unseenItems.shuffled() + seenItems.shuffled()
            } else {
                filteredItems.shuffled()
            }
            randomizedItems.take(count)
        } else {
            filteredItems.take(count)
        }
        // 按题型稳定排序：两种模式都分组（单选→判断→多选），顺序模式组内保持原序、随机模式组内随机
        val sortedSelectedItems = if (shouldRandomize) {
            // 随机模式：先打乱再按 typeRank 稳定排序（组内随机、组间有序）
            sortByTypeRank(selectedItems.shuffled()) { it.question }
        } else {
            // 顺序模式：直接按 typeRank 稳定排序（组内保持 JSON 数组原顺序）
            sortByTypeRank(selectedItems) { it.question }
        }
        practiceQuestions = sortedSelectedItems.map { it.question }
        practiceQuestionSessionKeys = buildPracticeSessionKeys(sortedSelectedItems)
        practiceSourceLabel = sourceLabel.ifBlank { currentPracticeScopeLabel() }
        practiceIndex = 0
        selectedAnswer = emptyList()
        practiceLastResult = null
        this.practiceMode = normalizePracticeMode(practiceMode)
        practiceBatchSubmitted = false
        practiceBatchGroupSize = batchGroupSize.coerceIn(1, count)
        practiceBatchGroupStartIndex = 0
        finishPracticeSessionIfNeeded(advanceSequentialProgress = false)
        practiceSessionResults.clear()
        practiceAnswerResults.clear()
        practiceDraftAnswers.clear()
        practiceQuestionBankIds.clear()
        practiceOptionShuffleSeed = System.currentTimeMillis()
        sortedSelectedItems.forEachIndexed { index, item ->
            val sessionKey = practiceQuestionSessionKeys[index]
            if (item.bankId.isNotBlank()) practiceQuestionBankIds[sessionKey] = item.bankId
        }
        practiceSessionScopeType = when {
            !sessionScopeType.isNullOrBlank() -> normalizePracticeScopeType(sessionScopeType)
            sourceItems == null && sourceQuestions == null -> practiceScopeType
            else -> null
        }
        practiceSessionScopeName = sessionScopeName?.takeIf { it.isNotBlank() } ?: when {
            practiceSessionScopeType == PRACTICE_SCOPE_GROUP -> {
                if (sourceItems == null && sourceQuestions == null) currentPracticeScopeLabel() else practiceSourceLabel
            }
            selectedItems.map { it.bankId }.distinct().size == 1 -> selectedItems.firstOrNull()?.bankName
            else -> practiceSourceLabel
        }
        practiceStartedAt = System.currentTimeMillis()
        practiceSequentialBankId = null
        practiceSequentialStartIndex = null
        practiceSequentialUsesReciteProgress = false
        practiceSequentialNextIndexAfterComplete = null
        discardSavedPracticeSession()
        practiceRestoredFromSnapshot = false
        return true
    }

    private fun practiceHistoryKey(bankId: String, questionId: String): String = "$bankId#$questionId"

    /** 题目会话 key（答案覆盖层的 map key 复用此规则：bankId#questionId）。 */
    fun questionKeyOf(question: Question): String = currentPracticeSessionKey() ?: practiceHistoryKey("", question.id)

    /** 取生效中的正确答案：有覆盖返回覆盖值，否则返回题库原答案。不改题库文件。 */
    fun effectiveCorrectAnswers(question: Question): List<String> {
        val context = appContext ?: return question.answer
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_ANSWER_OVERRIDES, null)
        if (json?.isNotBlank() == true) {
            try {
                val root = JSONObject(json)
                val key = questionKeyOf(question)
                if (root.has(key)) {
                    val arr = root.getJSONArray(key)
                    return buildList { for (i in 0 until arr.length()) add(arr.getString(i)) }
                }
            } catch (e: Exception) { /* 回落题库原答案 */ }
        }
        return question.answer
    }

    /** 设置某题的答案覆盖（同步 commit，返回即落盘）。 */
    fun setAnswerOverride(questionKey: String, answers: List<String>) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_ANSWER_OVERRIDES, null)
        val root = if (json?.isNotBlank() == true) try { JSONObject(json) } catch (e: Exception) { JSONObject() } else JSONObject()
        root.put(questionKey, JSONArray(answers))
        prefs.edit().putString(KEY_ANSWER_OVERRIDES, root.toString()).commit()
    }

    /** 清除某题的答案覆盖（同步 commit）。 */
    fun clearAnswerOverride(questionKey: String) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_ANSWER_OVERRIDES, null)
        if (json?.isNotBlank() != true) return
        try {
            val root = JSONObject(json)
            root.remove(questionKey)
            prefs.edit().putString(KEY_ANSWER_OVERRIDES, root.toString()).commit()
        } catch (e: Exception) { /* 忽略，保持现状 */ }
    }

    private fun practicedQuestionKeys(): Set<String> = buildSet {
        val context = appContext ?: return@buildSet
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_PRACTICE_PROGRESS, null)
        if (json?.isNotBlank() == true) {
            try {
                val container = JSONObject(json)
                // 新 map 格式：汇总所有 scope 的 answeredKeys
                val scopedKeys = container.keys().asSequence().filter {
                    it.startsWith("BANK:") || it.startsWith("GROUP:")
                }.toList()
                if (scopedKeys.isNotEmpty()) {
                    scopedKeys.forEach { sk ->
                        val arr = container.optJSONObject(sk)?.optJSONArray("answeredKeys") ?: return@forEach
                        for (i in 0 until arr.length()) add(arr.getString(i))
                    }
                    return@buildSet
                }
                // 兼容旧单槽
                val arr = container.getJSONArray("answeredKeys")
                for (i in 0 until arr.length()) add(arr.getString(i))
                return@buildSet
            } catch (e: Exception) { /* 回落 studyRecords */ }
        }
        studyRecords.forEach { record ->
            record.questionResults.forEach resultLoop@{ result ->
                val sourceBankId = result.sourceBankId?.takeIf { it.isNotBlank() }
                    ?: record.bankId?.takeIf { it.isNotBlank() }
                    ?: return@resultLoop
                add(practiceHistoryKey(sourceBankId, result.question.id))
            }
        }
    }

    private fun buildPracticeSessionKeys(items: List<PracticeQuestionSource>): List<String> {
        val occurrences = mutableMapOf<String, Int>()
        return items.map { item ->
            val base = "${item.bankId}#${item.question.id}"
            val occurrence = occurrences.getOrDefault(base, 0)
            occurrences[base] = occurrence + 1
            if (occurrence == 0) base else "$base#$occurrence"
        }
    }

    fun startWrongBookPractice(
        entries: List<WrongQuestionEntry> = reviewDueWrongEntries(),
        includeMastered: Boolean = false,
        sourceLabel: String = "错题本"
    ): Boolean {
        val selectedEntries = entries
            .filter { includeMastered || it.status != WrongStatus.MASTERED.label }
            .filterNot { isQuestionSlashed(it.bankId, it.question) }
        val sourceItems = selectedEntries
            .distinctBy { it.bankId + "#" + it.question.id }
            .map { entry ->
                PracticeQuestionSource(
                    bankId = entry.bankId,
                    bankName = entry.bankName,
                    groupName = banks.firstOrNull { it.id == entry.bankId }?.groupName ?: DEFAULT_BANK_GROUP_NAME,
                    question = entry.question
                )
            }
        if (sourceItems.isEmpty()) return false
        return startPracticeSession(
            questionCount = sourceItems.size,
            allowedTypes = QuestionType.values().toSet(),
            sourceItems = sourceItems,
            sourceLabel = sourceLabel,
            randomize = false
        )
    }

    fun startTodayWrongBookReview(): Boolean {
        val entries = todayWrongBookSmartReviewEntries()
        if (entries.isEmpty()) return false
        return startWrongBookPractice(
            entries = entries,
            includeMastered = true,
            sourceLabel = "今日复习"
        )
    }

    /** Persist pen annotations without resetting the practice/exam session or its answers. */
    fun saveQuestionInkAnnotations(question: Question, strokes: List<InkStroke>, fromExam: Boolean): Boolean {
        if (!InkGeometry.withinLimits(strokes)) return false
        val bank = if (fromExam) {
            bankForExamQuestion(question)
        } else if (practiceQuestions.getOrNull(practiceIndex)?.id == question.id) {
            bankForPracticeIndex(practiceIndex)
        } else {
            bankForPracticeQuestion(question)
        }
        val bankId = bank?.id ?: return false
        val bankIndex = banks.indexOfFirst { it.id == bankId }
        if (bankIndex < 0) return false
        val questionIndex = banks[bankIndex].questions.indexOfFirst { it.id == question.id }
        if (questionIndex < 0) return false
        val updated = banks[bankIndex].questions[questionIndex].copy(inkStrokes = strokes)
        banks[bankIndex] = banks[bankIndex].copy(
            questions = banks[bankIndex].questions.toMutableList().also { it[questionIndex] = updated }
        )
        practiceQuestions = practiceQuestions.mapIndexed { index, existing ->
            val sourceId = practiceSessionKeyAt(index)?.let { practiceQuestionBankIds[it] }
            if (existing.id == question.id && (sourceId == null || sourceId == bankId)) updated else existing
        }
        examQuestions = examQuestions.map { existing ->
            val sourceId = examQuestionBankIds[existing.id]
            if (existing.id == question.id && (sourceId == null || sourceId == bankId)) updated else existing
        }
        for (index in wrongBook.indices) {
            val entry = wrongBook[index]
            if (entry.bankId == bankId && entry.question.id == question.id) {
                wrongBook[index] = entry.copy(question = updated)
            }
        }
        for (index in favoriteQuestions.indices) {
            val entry = favoriteQuestions[index]
            if (entry.bankId == bankId && entry.question.id == question.id) {
                favoriteQuestions[index] = entry.copy(question = updated)
            }
        }
        // Ink edits are debounced by the controller; only this bank's file is rewritten (no 9 MB blob).
        return runCatching {
            val context = appContext ?: return false
            markBankDirty(bankId)
            flushDirtyBankFiles(context)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_WRONG_BOOK, wrongBookToJson(wrongBook))
                .putString(KEY_FAVORITE_QUESTIONS, favoriteQuestionsToJson(favoriteQuestions))
                .putString(KEY_BANK_INDEX, bankIndexJson(banks))
                .putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION)
                .apply()
            true
        }.getOrDefault(false)
    }

    fun updateCurrentPracticeQuestion(updated: Question): Boolean {
        val current = currentPracticeQuestion() ?: return false
        val targetBank = bankForPracticeQuestion(current) ?: return false
        ensureBankLoaded(targetBank.id)
        val bankIndex = banks.indexOfFirst { it.id == targetBank.id }
        if (bankIndex < 0) return false
        val questionIndex = banks[bankIndex].questions.indexOfFirst { it.id == current.id }
        if (questionIndex < 0) return false

        val sanitizedUpdated = sanitizeQuestion(
            updated.copy(
                id = current.id,
                number = current.number,
                type = current.type,
                category = current.category,
                images = current.images,
                score = current.score
            )
        )

        val updatedQuestions = banks[bankIndex].questions.toMutableList()
        updatedQuestions[questionIndex] = sanitizedUpdated
        banks[bankIndex] = banks[bankIndex].copy(questions = updatedQuestions)
        markBankDirty(targetBank.id)
        markContentDirty(KEY_BANKS, KEY_WRONG_BOOK, KEY_FAVORITE_QUESTIONS)

        val currentIndex = practiceIndex.coerceIn(0, practiceQuestions.lastIndex)
        practiceQuestions = practiceQuestions.toMutableList().also { it[currentIndex] = sanitizedUpdated }
        val currentSessionKey = practiceSessionKeyAt(currentIndex).orEmpty()
        val mappedBankId = practiceQuestionBankIds[currentSessionKey] ?: targetBank.id
        for (index in wrongBook.indices) {
            val entry = wrongBook[index]
            if (entry.bankId == mappedBankId && entry.question.id == current.id) {
                wrongBook[index] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = sanitizedUpdated
                )
            }
        }
        for (index in favoriteQuestions.indices) {
            val entry = favoriteQuestions[index]
            if (entry.bankId == mappedBankId && entry.question.id == current.id) {
                favoriteQuestions[index] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = sanitizedUpdated
                )
            }
        }

        practiceSessionResults.remove(currentSessionKey)
        practiceAnswerResults.remove(currentSessionKey)
        practiceDraftAnswers.remove(currentSessionKey)
        if (practiceLastResult?.question?.id == current.id) practiceLastResult = null
        selectedAnswer = emptyList()
        persist()
        return true
    }

    fun updateCurrentPracticeQuestionAnalysis(analysis: String, expectedQuestionId: String? = null): Boolean {
        val normalizedAnalysis = normalizeJsonMultilineText(analysis).trim()
        if (normalizedAnalysis.isBlank()) return false
        val current = currentPracticeQuestion() ?: return false
        if (expectedQuestionId != null && current.id != expectedQuestionId) {
            android.util.Log.w("QuizRepository", "updateCurrentPracticeQuestionAnalysis rejected: expected=$expectedQuestionId actual=${current.id}")
            return false
        }
        val targetBank = bankForPracticeQuestion(current) ?: return false
        ensureBankLoaded(targetBank.id)
        val bankIndex = banks.indexOfFirst { it.id == targetBank.id }
        if (bankIndex < 0) return false
        val questionIndex = banks[bankIndex].questions.indexOfFirst { it.id == current.id }
        if (questionIndex < 0) return false

        val sourceQuestion = banks[bankIndex].questions[questionIndex]
        val updatedQuestion = sanitizeQuestion(sourceQuestion.copy(analysis = normalizedAnalysis))
        val updatedQuestions = banks[bankIndex].questions.toMutableList()
        updatedQuestions[questionIndex] = updatedQuestion
        banks[bankIndex] = banks[bankIndex].copy(questions = updatedQuestions)
        markBankDirty(targetBank.id)
        markContentDirty(KEY_BANKS, KEY_WRONG_BOOK, KEY_FAVORITE_QUESTIONS)

        practiceQuestions = practiceQuestions.mapIndexed { index, practiceQuestion ->
            val sessionKey = practiceSessionKeyAt(index).orEmpty()
            val sourceBankId = practiceQuestionBankIds[sessionKey] ?: targetBank.id
            if (sourceBankId == targetBank.id && practiceQuestion.id == current.id) {
                updatedQuestion
            } else {
                practiceQuestion
            }
        }

        practiceQuestionSessionKeys.forEach { sessionKey ->
            val sourceBankId = practiceQuestionBankIds[sessionKey] ?: targetBank.id
            val existing = practiceAnswerResults[sessionKey]
            if (sourceBankId == targetBank.id && existing?.question?.id == current.id) {
                practiceAnswerResults[sessionKey] = existing.copy(question = updatedQuestion)
            }
        }
        practiceLastResult = practiceLastResult?.let { existing ->
            if (existing.question.id == current.id) existing.copy(question = updatedQuestion) else existing
        }

        for (index in wrongBook.indices) {
            val entry = wrongBook[index]
            if (entry.bankId == targetBank.id && entry.question.id == current.id) {
                wrongBook[index] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = updatedQuestion
                )
            }
        }
        for (index in favoriteQuestions.indices) {
            val entry = favoriteQuestions[index]
            if (entry.bankId == targetBank.id && entry.question.id == current.id) {
                favoriteQuestions[index] = entry.copy(
                    bankName = banks[bankIndex].name,
                    question = updatedQuestion
                )
            }
        }

        persist()
        return true
    }

    fun completePracticeSession() {
        discardSavedPracticeSession()
        finishPracticeSessionIfNeeded(advanceSequentialProgress = true)
        resetPracticeState()
        practiceRestoredFromSnapshot = false
        // 完成练习时若有保留的原会话快照，自动恢复，避免用户被卡在 1 题的错题重练局里
        if (_retainedPracticeSession != null) {
            restorePreviousPracticeSession()
        }
    }

    fun endPracticeSession() {
        // 退出前必须同步落盘「答题即进度」：调用方可能刚发过异步 persistPracticeProgressNow，
        // 那个协程执行时内存已被 reset 清空、会存成 index=0/空已答。这里在清空前同步写一次
        // 正确的当前进度（practiceQuestions/index/answeredDetails 仍在），保证切回来能续上。
        progressMutex.lock()
        try {
            progressSaveEpoch++          // 作废所有还在排队的异步保存
            savePracticeProgressSync(
                currentPracticeScopeKey(), practiceIndex,
                practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) },
                practiceDraftSelections.toMap(),
                practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
            )
        } finally {
            progressMutex.unlock()
        }
        persistPracticeSessionSnapshot(sync = true)
        finishPracticeSessionIfNeeded(advanceSequentialProgress = false)
        resetPracticeState()
        practiceRestoredFromSnapshot = false
    }

    fun canSaveSequentialProgressOnPracticeExit(): Boolean {
        return practiceQuestions.isNotEmpty() &&
            practiceSequentialBankId != null &&
            practiceSequentialStartIndex != null
    }

    fun endPracticeSessionSavingSequentialProgress() {
        val progressSaved = saveSequentialProgressForPracticeExit()
        persistPracticeSessionSnapshot(sync = true)
        finishPracticeSessionIfNeeded(advanceSequentialProgress = false)
        resetPracticeState()
        practiceRestoredFromSnapshot = false
        if (progressSaved) persist()
    }

    fun nextQuestion() {
        val questions = activePracticeQuestions()
        if (questions.isEmpty()) return
        val maxIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchEndIndex() else questions.lastIndex
        practiceIndex = (practiceIndex + 1).coerceAtMost(maxIndex)
        restorePracticeSelectionForCurrentQuestion()
        persistPracticeSessionSnapshot()
    }

    fun previousQuestion() {
        val questions = activePracticeQuestions()
        if (questions.isEmpty()) return
        val minIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchStartIndex() else 0
        practiceIndex = (practiceIndex - 1).coerceAtLeast(minIndex)
        restorePracticeSelectionForCurrentQuestion()
        persistPracticeSessionSnapshot()
    }

    fun openWrongQuestion(entry: WrongQuestionEntry) {
        val bank = banks.firstOrNull { it.id == entry.bankId } ?: return
        val index = bank.questions.indexOfFirst { it.id == entry.question.id }
        if (index >= 0) {
            activeBankId = bank.id
            markContentDirty(KEY_ACTIVE_BANK_ID)
            practiceQuestions = listOf(bank.questions[index])
            practiceSourceLabel = "错题本"
            practiceIndex = 0
            selectedAnswer = emptyList()
            practiceLastResult = null
            practiceMode = PRACTICE_MODE_INSTANT
            practiceBatchSubmitted = false
            practiceBatchGroupSize = 10
            practiceBatchGroupStartIndex = 0
            practiceSessionResults.clear()
            practiceAnswerResults.clear()
            practiceDraftAnswers.clear()
            practiceQuestionBankIds.clear()
            practiceQuestionSessionKeys = listOf("${entry.bankId}#${entry.question.id}")
            practiceQuestionBankIds[practiceQuestionSessionKeys.first()] = entry.bankId
            practiceSessionScopeType = PRACTICE_SCOPE_BANK
            practiceSessionScopeName = bank.name
            practiceStartedAt = System.currentTimeMillis()
        }
    }

    fun removeWrongQuestion(entry: WrongQuestionEntry) {
        // 手动移出错题本要留 tombstone，否则同步时会被别的设备拉回来。
        recordStateTombstone(
            com.yiqiu.shirohaquiz.sync.records.RecordKind.WRONG,
            entry.question,
            deleted = true
        )
        wrongBook.removeAll { it.bankId == entry.bankId && it.question.id == entry.question.id }
        markContentDirty(KEY_WRONG_BOOK)
        persist()
    }

    fun markWrongQuestionMastered(entry: WrongQuestionEntry, mastered: Boolean = true) {
        val index = wrongBook.indexOfFirst { it.bankId == entry.bankId && it.question.id == entry.question.id }
        if (index < 0) return
        val now = System.currentTimeMillis()
        val current = wrongBook[index]
        markContentDirty(KEY_WRONG_BOOK)
        wrongBook[index] = if (mastered) {
            val nextReviewLevel = current.reviewLevel.coerceAtLeast(2)
            current.copy(
                status = WrongStatus.MASTERED.label,
                streakCorrectCount = current.streakCorrectCount.coerceAtLeast(2),
                lastCorrectAt = now,
                lastReviewedAt = now,
                reviewLevel = nextReviewLevel,
                nextReviewAt = nextReviewTimeForLevel(now, nextReviewLevel)
            )
        } else {
            current.copy(
                status = WrongStatus.NOT_MASTERED.label,
                streakCorrectCount = 0,
                lastReviewedAt = now,
                reviewLevel = 0,
                nextReviewAt = startOfDay(now)
            )
        }
        persist()
    }

    fun wrongBookEntriesForCurrentScope(): List<WrongQuestionEntry> {
        // 题库范围已改由错题本页面临时选择。旧设置字段仅保留数据兼容，不再裁剪全局错题数据。
        return wrongBook.toList()
    }

    fun currentWrongBookScopeLabel(): String = "全部题库"

    fun reviewDueWrongEntries(): List<WrongQuestionEntry> {
        return wrongBookEntriesForCurrentScope()
            .filter { it.status != WrongStatus.MASTERED.label }
            .filterNot { isQuestionSlashed(it.bankId, it.question) }
    }

    fun todayWrongBookSmartReviewEntries(now: Long = System.currentTimeMillis()): List<WrongQuestionEntry> {
        if (!wrongBookSmartReviewEnabled) return emptyList()
        return wrongBookEntriesForCurrentScope()
            .filterNot { isQuestionSlashed(it.bankId, it.question) }
            .filter { entry -> isWrongEntryDueForSmartReview(entry, now) }
            .sortedWith(
                compareBy<WrongQuestionEntry> { if (it.status == WrongStatus.MASTERED.label) 1 else 0 }
                    .thenBy { it.nextReviewAt ?: 0L }
                    .thenByDescending { it.wrongCount }
                    .thenByDescending { it.lastWrongAt }
            )
    }

    fun todayWrongBookSmartReviewSummary(now: Long = System.currentTimeMillis()): WrongBookSmartReviewSummary {
        val entries = todayWrongBookSmartReviewEntries(now)
        return WrongBookSmartReviewSummary(
            total = entries.size,
            notMastered = entries.count { it.status != WrongStatus.MASTERED.label },
            masteredReview = entries.count { it.status == WrongStatus.MASTERED.label }
        )
    }

    fun todayWrongBookSmartReviewCount(): Int = todayWrongBookSmartReviewSummary().total

    fun wrongBookActiveCount(): Int = reviewDueWrongEntries().size

    fun clearWrongBook() {
        wrongBook.clear()
        markContentDirty(KEY_WRONG_BOOK)
        persist()
    }

    fun clearWrongBookForCurrentScope() {
        // 保留旧 API 兼容调用；页面已自行处理具体题库清空，因此这里统一视为全部范围。
        clearWrongBook()
    }

    fun slashedQuestionCount(bankId: String): Int {
        ensureBankLoaded(bankId)
        val bank = banks.firstOrNull { it.id == bankId } ?: return 0
        val validKeys = bank.questions.map(::questionKey).toSet()
        return slashedQuestions.count { it.bankId == bankId && it.questionKey in validKeys }
    }

    fun slashedQuestionsForBank(bankId: String): List<Question> {
        ensureBankLoaded(bankId)
        val bank = banks.firstOrNull { it.id == bankId } ?: return emptyList()
        val slashedKeys = slashedQuestions
            .filter { it.bankId == bankId }
            .map { it.questionKey }
            .toSet()
        return bank.questions.filter { questionKey(it) in slashedKeys }
    }

    fun isQuestionSlashed(bankId: String, question: Question): Boolean {
        val key = questionKey(question)
        return slashedQuestions.any { it.bankId == bankId && it.questionKey == key }
    }

    fun slashCurrentPracticeQuestion(context: Context): Boolean {
        appContext = context.applicationContext
        val question = currentPracticeQuestion() ?: return false
        val bank = currentPracticeSourceBank() ?: return false
        val key = questionKey(question)
        val now = System.currentTimeMillis()
        if (slashedQuestions.none { it.bankId == bank.id && it.questionKey == key }) {
            slashedQuestions.add(0, SlashedQuestionEntry(bank.id, key, now))
            markContentDirty(KEY_SLASHED_QUESTIONS)
        }

        val currentIndex = practiceIndex
        val currentSessionKey = practiceSessionKeyAt(currentIndex).orEmpty()
        practiceQuestions = practiceQuestions.toMutableList().also { if (currentIndex in it.indices) it.removeAt(currentIndex) }
        practiceQuestionSessionKeys = practiceQuestionSessionKeys.toMutableList().also { if (currentIndex in it.indices) it.removeAt(currentIndex) }
        practiceSessionResults.remove(currentSessionKey)
        practiceAnswerResults.remove(currentSessionKey)
        practiceDraftAnswers.remove(currentSessionKey)
        practiceQuestionBankIds.remove(currentSessionKey)
        practiceLastResult = null
        selectedAnswer = emptyList()

        if (practiceQuestions.isEmpty()) {
            practiceIndex = 0
            practiceBatchSubmitted = false
            practiceBatchGroupStartIndex = 0
        } else {
            practiceIndex = currentIndex.coerceAtMost(practiceQuestions.lastIndex)
            if (practiceMode == PRACTICE_MODE_BATCH) {
                practiceBatchGroupStartIndex = practiceBatchGroupStartIndex.coerceAtMost(practiceQuestions.lastIndex)
                if (practiceIndex < practiceCurrentBatchStartIndex()) practiceIndex = practiceCurrentBatchStartIndex()
                if (practiceIndex > practiceCurrentBatchEndIndex()) practiceIndex = practiceCurrentBatchEndIndex()
            }
            restorePracticeSelectionForCurrentQuestion()
        }

        persist()
        return true
    }

    fun restoreSlashedQuestion(context: Context, bankId: String, question: Question): Boolean {
        appContext = context.applicationContext
        val key = questionKey(question)
        val removed = slashedQuestions.removeAll { it.bankId == bankId && it.questionKey == key }
        if (removed) {
            markContentDirty(KEY_SLASHED_QUESTIONS)
            persist()
        }
        return removed
    }

    fun isQuestionFavorited(bankId: String, question: Question): Boolean {
        return favoriteQuestions.any { it.bankId == bankId && it.question.id == question.id }
    }

    fun isCurrentPracticeQuestionFavorited(): Boolean {
        val question = currentPracticeQuestion() ?: return false
        val bank = bankForPracticeQuestion(question) ?: return false
        return isQuestionFavorited(bank.id, question)
    }

    fun toggleCurrentPracticeFavorite(context: Context): Boolean {
        appContext = context.applicationContext
        val question = currentPracticeQuestion() ?: return false
        val bank = bankForPracticeQuestion(question) ?: return false
        val index = favoriteQuestions.indexOfFirst { it.bankId == bank.id && it.question.id == question.id }
        if (index >= 0) {
            favoriteQuestions.removeAt(index)
        } else {
            favoriteQuestions.add(
                0,
                FavoriteQuestionEntry(
                    bankId = bank.id,
                    bankName = bank.name,
                    question = selfContainedQuestion(question),
                    favoritedAt = System.currentTimeMillis()
                )
            )
        }
        markContentDirty(KEY_FAVORITE_QUESTIONS)
        // 收藏/取消都要留状态 tombstone（取消 = deleted，重新收藏 = 复活）。
        recordStateTombstone(
            com.yiqiu.shirohaquiz.sync.records.RecordKind.FAVORITE,
            question,
            deleted = index >= 0
        )
        persist()
        return true
    }

    fun removeFavoriteQuestion(entry: FavoriteQuestionEntry) {
        recordStateTombstone(
            com.yiqiu.shirohaquiz.sync.records.RecordKind.FAVORITE,
            entry.question,
            deleted = true
        )
        favoriteQuestions.removeAll { it.bankId == entry.bankId && it.question.id == entry.question.id }
        markContentDirty(KEY_FAVORITE_QUESTIONS)
        persist()
    }

    fun startFavoritePractice(entries: List<FavoriteQuestionEntry> = favoriteQuestions): Boolean {
        val selectedEntries = entries.distinctBy { it.bankId + "#" + it.question.id }
        val sourceItems = selectedEntries.map { entry ->
            PracticeQuestionSource(
                bankId = entry.bankId,
                bankName = entry.bankName,
                groupName = banks.firstOrNull { it.id == entry.bankId }?.groupName ?: DEFAULT_BANK_GROUP_NAME,
                question = entry.question
            )
        }
        if (sourceItems.isEmpty()) return false
        return startPracticeSession(
            questionCount = sourceItems.size,
            allowedTypes = QuestionType.values().toSet(),
            sourceItems = sourceItems,
            sourceLabel = "收藏夹",
            randomize = false
        )
    }

    fun toggleAnswer(key: String, multiple: Boolean) {
        val nextAnswer = if (multiple) {
            if (selectedAnswer.contains(key)) selectedAnswer - key else selectedAnswer + key
        } else {
            listOf(key)
        }
        updateCurrentPracticeAnswer(nextAnswer)
    }

    fun updatePracticeTextAnswer(text: String) {
        updateCurrentPracticeAnswer(listOf(text))
    }

    fun updatePracticeClozeAnswer(index: Int, key: String) {
        val question = currentPracticeQuestion() ?: return
        if (question.type != QuestionType.CLOZE || index !in question.clozeItems.indices) return
        val item = question.clozeItems[index]
        if (item.options.none { it.key.equals(key, ignoreCase = true) }) return
        val next = ClozeSupport.padAnswers(selectedAnswer, question.clozeItems.size).toMutableList()
        next[index] = key.uppercase()
        updateCurrentPracticeAnswer(next)
    }

    fun updatePracticeBlankAnswer(index: Int, text: String) {
        val question = currentPracticeQuestion() ?: return
        if (!MultiBlankSupport.hasStructuredAnswers(question)) return
        val count = question.blankAnswers.size
        if (index !in 0 until count) return
        val next = MultiBlankSupport.padUserAnswers(selectedAnswer, count).toMutableList()
        next[index] = text
        updateCurrentPracticeAnswer(next)
    }

    private fun updateCurrentPracticeAnswer(answer: List<String>) {
        val question = currentPracticeQuestion()
        val normalizedAnswer = if (question?.type == QuestionType.CLOZE) {
            ClozeSupport.padAnswers(answer, question.clozeItems.size)
        } else if (question != null && MultiBlankSupport.hasStructuredAnswers(question)) {
            MultiBlankSupport.padUserAnswers(answer, question.blankAnswers.size)
        } else {
            answer.map { it.trim() }.filter { it.isNotBlank() }
        }
        selectedAnswer = normalizedAnswer
        if (practiceMode == PRACTICE_MODE_BATCH && !practiceBatchSubmitted) {
            val sessionKey = currentPracticeSessionKey()
            if (question != null && sessionKey != null) {
                if (normalizedAnswer.none { it.isNotBlank() }) {
                    practiceDraftAnswers.remove(sessionKey)
                } else {
                    practiceDraftAnswers[sessionKey] = normalizedAnswer
                }
            }
        }
        persistPracticeSessionSnapshot()
    }

    fun setPracticeNextRequiresResult(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceNextRequiresResult = enabled
        persist()
    }

    fun setRememberPracticeSettingsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        rememberPracticeSettingsEnabled = enabled
        persist()
    }

    fun setRememberExamSettingsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        rememberExamSettingsEnabled = enabled
        persist()
    }

    fun setSwipeNavigationEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        swipeNavigationEnabled = enabled
        persist()
    }

    fun setPracticeAutoSubmitEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceAutoSubmitEnabled = enabled
        persist()
    }

    fun setPracticeAutoNextEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceAutoNextEnabled = enabled
        persist()
    }

    fun setPracticeBatchAutoNextEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceBatchAutoNextEnabled = enabled
        persist()
    }

    fun setPracticeInlineAnswerSettingsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceInlineAnswerSettingsEnabled = enabled
        persist()
    }

    /** 持久化单题答题选项与提交状态到 prefs（合并到现有 JSON）。 */
    fun savePracticeAnswer(
        sessionKey: String,
        questionId: String,
        answers: List<String>,
        submitted: Boolean
    ) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PRACTICE_ANSWERS, null)
        val root = if (existing != null && existing.isNotBlank()) {
            try { JSONObject(existing) } catch (e: Exception) { JSONObject() }
        } else { JSONObject() }
        // existing is already checked for null/blank above
        val sessionObj = if (root.has(sessionKey) && root.get(sessionKey) is JSONObject) {
            root.getJSONObject(sessionKey)
        } else {
            JSONObject().also { root.put(sessionKey, it) }
        }
        sessionObj.put(questionId, JSONObject(mapOf("a" to JSONArray(answers), "s" to submitted)))
        prefs.edit().putString(KEY_PRACTICE_ANSWERS, root.toString()).apply()
    }

    /** 加载某会话的全部答题记录：{ questionId -> (answers, submitted) }。 */
    fun loadPracticeAnswers(sessionKey: String): Map<String, Pair<List<String>, Boolean>> {
        val context = appContext ?: return emptyMap()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PRACTICE_ANSWERS, null)
        if (existing == null || existing.isBlank()) return emptyMap()
        // existing is non-null here
        return try {
            val root = JSONObject(existing)
            if (!root.has(sessionKey)) return emptyMap()
            val sessionObj = root.getJSONObject(sessionKey)
            val result = mutableMapOf<String, Pair<List<String>, Boolean>>()
            val keys = sessionObj.keys()
            while (keys.hasNext()) {
                val qid = keys.next()
                val entry = sessionObj.getJSONObject(qid)
                val answersArray = entry.getJSONArray("a")
                val answers = mutableListOf<String>()
                for (i in 0 until answersArray.length()) {
                    val item = answersArray.opt(i)
                    if (item != null) answers.add(item.toString())
                }
                val submitted = entry.getBoolean("s")
                result[qid] = Pair(answers, submitted)
            }
            result
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** 清除某会话的全部答题记录（用于“从头开始”）。 */
    fun clearPracticeAnswers(sessionKey: String) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PRACTICE_ANSWERS, null)
        if (existing == null || existing.isNullOrBlank()) return
        try {
            val root = JSONObject(existing)
            root.remove(sessionKey)
            prefs.edit().putString(KEY_PRACTICE_ANSWERS, root.toString()).apply()
        } catch (e: Exception) {
            // 解析失败则静默忽略
        }
    }

    fun setPracticeReciteModeEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceReciteModeEnabled = enabled
        persist()
    }

    fun setPracticeSlashEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceSlashEnabled = enabled
        persist()
    }

    fun setPracticeQuickEditEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceQuickEditEnabled = enabled
        persist()
    }

    fun setPracticeOptionShuffleEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practiceOptionShuffleEnabled = enabled
        persist()
    }

    fun setPracticePreferUnseenEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        practicePreferUnseenEnabled = enabled
        persist()
    }

    fun setScreenReaderAssistEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        screenReaderAssistEnabled = enabled
        persist()
    }

    fun setExamAutoNextEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        examAutoNextEnabled = enabled
        persist()
    }

    fun setExamOptionShuffleEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        examOptionShuffleEnabled = enabled
        persist()
    }

    fun setWrongBookSmartReviewEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        wrongBookSmartReviewEnabled = enabled
        persist()
    }

    fun setWrongBookScopeMode(context: Context, mode: String) {
        appContext = context.applicationContext
        wrongBookScopeMode = normalizeWrongBookScopeMode(mode)
        persist()
    }

    fun setWrongBookAdvancedReviewSettingsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        wrongBookAdvancedReviewSettingsEnabled = enabled
        persist()
    }

    fun setRememberWrongBookStateEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        rememberWrongBookStateEnabled = enabled
        if (!enabled) resetRememberedWrongBookState()
        persistWrongBookRememberedStatePreferences()
    }

    fun rememberedWrongBookTypes(): Set<QuestionType> {
        return rememberedWrongBookTypeNames
            .split(',')
            .mapNotNull { raw -> runCatching { QuestionType.valueOf(raw.trim()) }.getOrNull() }
            .toSet()
    }

    fun rememberWrongBookState(
        context: Context,
        scopeKey: String,
        filter: String,
        sort: String,
        types: Set<QuestionType>,
        reviewCountMode: String,
        customCount: Int
    ) {
        if (!rememberWrongBookStateEnabled) return
        appContext = context.applicationContext
        rememberedWrongBookScopeKey = normalizeRememberedWrongBookScopeKey(scopeKey, banks)
        rememberedWrongBookFilter = normalizeRememberedWrongBookFilter(filter)
        rememberedWrongBookSort = normalizeRememberedWrongBookSort(sort)
        rememberedWrongBookTypeNames = types
            .map { it.name }
            .sorted()
            .joinToString(",")
        rememberedWrongBookReviewCountMode = normalizeRememberedWrongBookReviewCountMode(reviewCountMode)
        rememberedWrongBookCustomCount = customCount.coerceAtLeast(1)
        persistWrongBookRememberedStatePreferences()
    }

    fun setPreferredPracticeMode(context: Context, mode: String) {
        appContext = context.applicationContext
        preferredPracticeMode = normalizePracticeMode(mode)
        persist()
    }

    fun setPreferredPracticeBatchSize(context: Context, mode: String, customSize: Int? = null) {
        appContext = context.applicationContext
        preferredPracticeBatchSizeMode = normalizePracticeBatchSizeMode(mode)
        customSize?.let { preferredPracticeBatchCustomSize = it.coerceAtLeast(1) }
        persist()
    }

    fun preferredPracticeTypes(): Set<QuestionType> {
        if (preferredPracticeTypeNames.isBlank()) return emptySet()
        return preferredPracticeTypeNames
            .split(',')
            .mapNotNull { raw -> runCatching { QuestionType.valueOf(raw.trim()) }.getOrNull() }
            .toSet()
    }

    fun rememberPracticeSettings(
        context: Context,
        questionCountMode: String? = null,
        customQuestionCount: Int? = null,
        orderMode: String? = null,
        types: Set<QuestionType>? = null,
        practiceMode: String? = null,
        batchSizeMode: String? = null,
        customBatchSize: Int? = null
    ) {
        if (!rememberPracticeSettingsEnabled) return
        appContext = context.applicationContext
        questionCountMode?.let { preferredPracticeQuestionCountMode = normalizePracticeCountMode(it) }
        customQuestionCount?.let { preferredPracticeCustomQuestionCount = it.coerceAtLeast(1) }
        orderMode?.let { preferredPracticeOrderMode = normalizePracticeOrderMode(it) }
        practiceMode?.let { preferredPracticeMode = normalizePracticeMode(it) }
        batchSizeMode?.let { preferredPracticeBatchSizeMode = normalizePracticeBatchSizeMode(it) }
        customBatchSize?.let { preferredPracticeBatchCustomSize = it.coerceAtLeast(1) }
        types?.let { selectedTypes ->
            preferredPracticeTypeNames = selectedTypes
                .map { it.name }
                .sorted()
                .joinToString(",")
        }
        persist()
    }

    fun preferredExamTypeCountTexts(typeAvailableCounts: Map<QuestionType, Int>): Map<QuestionType, String> {
        val savedCounts = decodeQuestionTypeTextMap(preferredExamTypeCountsText)
        return QuestionType.values().associateWith { type ->
            val max = typeAvailableCounts[type] ?: 0
            val count = savedCounts[type]?.toIntOrNull()?.coerceIn(0, max) ?: 0
            count.toString()
        }
    }

    fun preferredExamTypeScoreTexts(): Map<QuestionType, String> {
        val savedScores = decodeQuestionTypeTextMap(preferredExamTypeScoresText)
        return QuestionType.values().associateWith { type ->
            val saved = savedScores[type]?.takeIf { it.toDoubleOrNull() != null }
            saved ?: (defaultExamTypeScores()[type] ?: 1.0).toPreferenceNumberText()
        }
    }

    fun rememberExamSettings(
        context: Context,
        questionCountMode: String? = null,
        customQuestionCount: Int? = null,
        durationMinutes: Int? = null,
        groupMode: String? = null,
        typeCountTexts: Map<QuestionType, String>? = null,
        typeScoreTexts: Map<QuestionType, String>? = null
    ) {
        if (!rememberExamSettingsEnabled) return
        appContext = context.applicationContext
        questionCountMode?.let { preferredExamQuestionCountMode = normalizeExamCountMode(it) }
        customQuestionCount?.let { preferredExamCustomQuestionCount = it.coerceAtLeast(1) }
        durationMinutes?.let { preferredExamDurationMinutes = it.coerceIn(1, 999) }
        groupMode?.let { preferredExamGroupMode = normalizeExamGroupMode(it) }
        typeCountTexts?.let { preferredExamTypeCountsText = encodeQuestionTypeTextMap(it) }
        typeScoreTexts?.let { preferredExamTypeScoresText = encodeQuestionTypeTextMap(it) }
        persist()
    }

    fun setStartupSplashEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        startupSplashEnabled = enabled
        persist()
    }

    /** 现有自定义背景图文件；没有则返回 null。 */
    fun customBackgroundImageFile(context: Context): File? {
        val dir = File(context.filesDir, BACKGROUND_DIR_NAME)
        if (!dir.isDirectory) return null
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("bg.") }
    }

    fun hasCustomBackgroundImage(context: Context): Boolean = customBackgroundImageFile(context) != null

    /** 拖动滑杆过程中：只更新 Compose 状态，绝不落盘（否则每帧 persist）。 */
    fun updateContentSurfaceAlphaPreview(alpha: Float) {
        contentSurfaceAlpha = alpha.coerceIn(0f, 1f)
    }

    /** 松手后落盘当前不透明度（onValueChangeFinished 调用）。 */
    fun commitContentSurfaceAlpha(context: Context) {
        appContext = context.applicationContext
        persist()
    }

    /**
     * 实际生效的界面不透明度 0f..1f：未设置过 = 1f（与今天完全一致）。
     * 背景图关闭时一律返回 1f —— 滑杆此时也被隐藏，不该有看不见的状态继续生效。
     */
    fun contentSurfaceAlphaFactor(): Float {
        if (!customBackgroundEnabled) return 1f
        val stored = contentSurfaceAlpha
        return if (stored >= 0f) stored.coerceIn(0f, 1f) else 1f
    }

    fun setCustomBackgroundEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        customBackgroundEnabled = enabled
        persist()
    }

    /** 把 SAF 选中的图片复制成单文件背景图；成功才开开关并自增版本。 */
    fun setCustomBackgroundImage(context: Context, uri: android.net.Uri): Boolean {
        appContext = context.applicationContext
        val dir = File(context.filesDir, BACKGROUND_DIR_NAME)
        val copied = runCatching {
            check(dir.isDirectory || dir.mkdirs()) { "无法创建背景目录" }
            val extension = backgroundExtensionFor(context, uri)
            val temp = File(dir, "bg.tmp")
            context.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            } ?: error("无法读取所选图片")
            check(temp.length() > 0L) { "所选图片为空" }
            dir.listFiles()?.filter { it.isFile && it.name != temp.name }?.forEach { it.delete() }
            check(temp.renameTo(File(dir, "bg.$extension"))) { "无法保存背景图片" }
            true
        }.isSuccess
        if (copied) {
            customBackgroundEnabled = true
            customBackgroundVersion += 1
            persist()
        }
        return copied
    }

    /** 清除背景图并关闭自定义背景。 */
    fun clearCustomBackground(context: Context) {
        appContext = context.applicationContext
        runCatching {
            File(context.filesDir, BACKGROUND_DIR_NAME).listFiles()?.forEach { it.delete() }
        }
        customBackgroundEnabled = false
        customBackgroundVersion += 1
        persist()
    }

    private fun backgroundExtensionFor(context: Context, uri: android.net.Uri): String {
        return when (context.contentResolver.getType(uri)?.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/gif" -> "gif"
            else -> "img"
        }
    }

    fun setDarkThemeEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        darkThemeEnabled = enabled
        persist()
    }

    fun setCardAnimationEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        cardAnimationEnabled = enabled
        persist()
    }

    fun setShirohaModeEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        shirohaModeEnabled = enabled
        persist()
        LauncherIconSwitcher.applyShirohaMode(context, enabled)
    }

    fun setTabletSideNavigationEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        tabletSideNavigationEnabled = enabled
        persist()
    }

    fun setPhoneInkAnnotationsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        phoneInkAnnotationsEnabled = enabled
        persist()
    }

    fun setLatexRenderEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        latexRenderEnabled = enabled
        persist()
    }

    fun setQuestionFontSizeMode(context: Context, mode: String) {
        appContext = context.applicationContext
        questionFontSizeMode = normalizeReadingSizeMode(mode)
        persist()
    }

    fun setOptionFontSizeMode(context: Context, mode: String) {
        appContext = context.applicationContext
        optionFontSizeMode = normalizeReadingSizeMode(mode)
        persist()
    }

    fun setCompactOptionsEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        compactOptionsEnabled = enabled
        persist()
    }

    fun questionFontSizeSp(): Int = when (questionFontSizeMode) {
        "small" -> 18
        "large" -> 26
        else -> 22
    }

    fun questionLineHeightSp(): Int = when (questionFontSizeMode) {
        "small" -> 25
        "large" -> 34
        else -> 29
    }

    fun optionFontSizeSp(): Int = when (optionFontSizeMode) {
        "small" -> 14
        "large" -> 19
        else -> 16
    }

    fun optionLineHeightSp(): Int = when (optionFontSizeMode) {
        "small" -> 19
        "large" -> 25
        else -> 21
    }

    private fun aiKeyStore(context: Context): AiApiKeyStore = AiApiKeyStore(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), SecureSecretStore(context)
    )

    fun setAiInterfaceConfig(
        context: Context,
        provider: String,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String
    ): Boolean {
        val configuration = AiKeyConfiguration(provider.ifBlank { "DeepSeek" }, apiBaseUrl.trim(), modelName.trim())
        val result = aiKeyStore(context).save(apiKey, configuration)
        aiCredentialWarning = result.warning
        if (!result.success) return false
        appContext = context.applicationContext
        aiProvider = provider.ifBlank { "DeepSeek" }
        aiApiBaseUrl = apiBaseUrl.trim()
        aiApiKey = apiKey.trim()
        aiModelName = modelName.trim()
        persist()
        return true
    }

    fun setAiRefactorEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiRefactorEnabled = enabled
        persist()
    }

    fun setAiReviewEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiReviewEnabled = enabled
        persist()
    }

    fun setAiAnalysisEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiAnalysisEnabled = enabled
        persist()
    }

    fun setAiSingleQuestionAnalysisEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiSingleQuestionAnalysisEnabled = enabled
        persist()
    }

    fun setAiStreamEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiStreamEnabled = enabled
        persist()
    }

    fun setAiMissingAnswerReferenceEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiMissingAnswerReferenceEnabled = enabled
        persist()
    }

    fun setAiOnlyAnomaly(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiOnlyAnomaly = enabled
        persist()
    }

    fun setAiRequireConfirm(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        aiRequireConfirm = enabled
        persist()
    }

    fun setAiProcessingLimits(context: Context, maxQuestions: Int, timeoutSeconds: Int) {
        appContext = context.applicationContext
        aiMaxQuestions = maxQuestions.coerceIn(5, 100)
        aiTimeoutSeconds = timeoutSeconds.coerceIn(15, 180)
        persist()
    }

    fun setAiRefactorMaxChars(context: Context, maxChars: Int) {
        appContext = context.applicationContext
        aiRefactorMaxChars = maxChars.coerceIn(5000, 80000)
        persist()
    }

    fun clearAiConfig(context: Context): Boolean {
        val result = aiKeyStore(context).clear()
        aiCredentialWarning = result.warning
        if (!result.success) return false
        appContext = context.applicationContext
        aiApiBaseUrl = ""
        aiApiKey = ""
        aiModelName = ""
        aiRefactorEnabled = false
        aiReviewEnabled = false
        aiAnalysisEnabled = false
        aiSingleQuestionAnalysisEnabled = false
        aiMissingAnswerReferenceEnabled = false
        persist()
        return true
    }

    fun isAiConfigured(): Boolean {
        return com.yiqiu.shirohaquiz.ai.AiEndpointPolicy.isConfigured(aiApiBaseUrl, aiApiKey, aiModelName)
    }

    fun submitPracticeQuestion(
        temporaryReferenceAnswer: List<String>? = null,
        temporaryReferenceAnswerText: String? = null
    ): QuestionCheckResult? {
        if (practiceMode == PRACTICE_MODE_BATCH && !practiceBatchSubmitted) return null
        val question = currentPracticeQuestion() ?: return null
        val result = evaluateQuestion(
            question = question,
            userAnswer = selectedAnswer,
            temporaryReferenceAnswer = temporaryReferenceAnswer,
            temporaryReferenceAnswerText = temporaryReferenceAnswerText,
            skipAutoScoreWhenReferenceMissing = aiMissingAnswerReferenceEnabled
        )
        val sessionKey = currentPracticeSessionKey() ?: return null
        val bank = currentPracticeSourceBank()
        practiceLastResult = result
        practiceSessionResults[sessionKey] = result.correct
        practiceAnswerResults[sessionKey] = StudyQuestionResult(
            question = question,
            userAnswer = result.userAnswer,
            userBlankAnswers = result.userBlankAnswers,
            correct = result.correct,
            answerText = if (temporaryReferenceAnswer != null) "AI 临时参考答案" else result.answerText,
            autoScored = result.autoScored,
            sourceBankId = bank?.id,
            sourceBankName = bank?.name
        )
        upsertPracticeRecordSnapshot()
        persistPracticeSessionSnapshot()
        // 答完一题就静默排一次同步（5 秒防抖），让别的设备尽快看到这条作答。
        appContext?.let { context -> runCatching { SyncScheduler.syncSoon(context, progressOnly = true) } }

        // AI 临时答案只用于当前练习会话判定，不写回题库，也不据此改动错题本。
        if (temporaryReferenceAnswer == null) {
            if (result.autoScored && result.correct) {
                markWrongQuestionRight(bank = bank, question = question)
            } else if (result.autoScored) {
                addWrongQuestion(
                    bank = bank,
                    question = question,
                    userAnswer = result.userAnswer,
                    source = currentPracticeWrongSource()
                )
            }
        }
        persist()
        return result
    }

    fun submitPracticeBatch(
        temporaryReferenceAnswers: Map<String, List<String>> = emptyMap(),
        temporaryReferenceAnswerTexts: Map<String, String> = emptyMap()
    ): Boolean {
        if (practiceMode != PRACTICE_MODE_BATCH || practiceQuestions.isEmpty() || practiceBatchSubmitted) return false
        practiceCurrentBatchIndexes().forEach { index ->
            val question = practiceQuestions.getOrNull(index) ?: return@forEach
            val sessionKey = practiceSessionKeyAt(index) ?: return@forEach
            val userAnswer = practiceDraftAnswers[sessionKey].orEmpty()
            val temporaryAnswer = temporaryReferenceAnswers[sessionKey]
            val result = evaluateQuestion(
                question = question,
                userAnswer = userAnswer,
                temporaryReferenceAnswer = temporaryAnswer,
                temporaryReferenceAnswerText = temporaryReferenceAnswerTexts[sessionKey],
                skipAutoScoreWhenReferenceMissing = aiMissingAnswerReferenceEnabled
            )
            val bank = bankForPracticeIndex(index)
            practiceSessionResults[sessionKey] = result.correct
            practiceAnswerResults[sessionKey] = StudyQuestionResult(
                question = question,
                userAnswer = result.userAnswer,
                userBlankAnswers = result.userBlankAnswers,
                correct = result.correct,
                answerText = if (temporaryAnswer != null) "AI 临时参考答案" else result.answerText,
                autoScored = result.autoScored,
                sourceBankId = bank?.id,
                sourceBankName = bank?.name
            )
            upsertPracticeRecordSnapshot()
            if (temporaryAnswer == null) {
                if (result.autoScored && result.correct) {
                    markWrongQuestionRight(bank = bank, question = question)
                } else if (result.autoScored) {
                    addWrongQuestion(
                        bank = bank,
                        question = question,
                        userAnswer = result.userAnswer,
                        source = currentPracticeWrongSource()
                    )
                }
            }
        }
        practiceBatchSubmitted = true
        practiceIndex = practiceCurrentBatchStartIndex()
        restorePracticeSelectionForCurrentQuestion()
        persistPracticeSessionSnapshot(sync = true)
        persist()
        return true
    }

    fun isPracticeDraftAnswered(index: Int): Boolean {
        val question = practiceQuestions.getOrNull(index) ?: return false
        val sessionKey = practiceSessionKeyAt(index) ?: return false
        return MultiBlankSupport.isUserAnswerComplete(question, practiceDraftAnswers[sessionKey].orEmpty())
    }

    fun practiceResultCorrectAt(index: Int): Boolean? {
        return practiceSessionKeyAt(index)?.let { key -> practiceAnswerResults[key]?.correct }
    }

    /**
     * 答题卡只读访问入口：按题号取恢复后的每题作答状态。
     * 数据源：resumeSavedPracticeSessionInternal() 恢复出的 practiceAnswerResults / practiceDraftAnswers。
     * 不新增字段、不新增 key，复用现有存储。
     */
    data class PracticeAnswerStatus(
        val hasAnswer: Boolean,        // 是否有作答（含草稿、已提交）
        val correct: Boolean?,         // null=未自动判分/待自评；true=正确；false=错误
        val userAnswer: List<String>,  // 用户选的项（草稿或已提交）
        val autoScored: Boolean,       // 是否已自动判分
        val isDraftOnly: Boolean       // 仅有草稿、未提交
    )

    fun getPracticeAnswerStatus(index: Int): PracticeAnswerStatus? {
        val sessionKey = practiceSessionKeyAt(index) ?: return null
        val submitted = practiceAnswerResults[sessionKey]
        val draft = practiceDraftAnswers[sessionKey]
        if (submitted == null && (draft == null || draft.isEmpty())) {
            return PracticeAnswerStatus(
                hasAnswer = false,
                correct = null,
                userAnswer = emptyList(),
                autoScored = false,
                isDraftOnly = false
            )
        }
        if (submitted != null) {
            return PracticeAnswerStatus(
                hasAnswer = true,
                correct = if (submitted.autoScored) submitted.correct else null,
                userAnswer = submitted.userAnswer,
                autoScored = submitted.autoScored,
                isDraftOnly = false
            )
        }
        // 仅有草稿
        return PracticeAnswerStatus(
            hasAnswer = true,
            correct = null,
            userAnswer = draft!!,
            autoScored = false,
            isDraftOnly = true
        )
    }

    fun practiceDraftAnsweredCount(): Int {
        val indexes = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchIndexes() else practiceQuestions.indices.toList()
        return indexes.count(::isPracticeDraftAnswered)
    }

    fun practiceCurrentBatchSubmittedCount(): Int {
        return practiceCurrentBatchIndexes().count { index -> practiceSessionKeyAt(index)?.let(practiceAnswerResults::containsKey) == true }
    }

    fun practiceCurrentBatchAutoScoredSubmittedCount(): Int {
        return practiceCurrentBatchIndexes().count { index -> practiceSessionKeyAt(index)?.let { practiceAnswerResults[it]?.autoScored == true } == true }
    }

    fun practiceCurrentBatchCorrectCount(): Int {
        return practiceCurrentBatchIndexes().count { index ->
            val result = practiceSessionKeyAt(index)?.let { practiceAnswerResults[it] }
            result?.autoScored == true && result.correct
        }
    }

    fun practiceWrongQuestionIndexes(): List<Int> {
        val indexes = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchIndexes() else practiceQuestions.indices.toList()
        return indexes.mapNotNull { index ->
            practiceQuestions.getOrNull(index) ?: return@mapNotNull null
            val result = practiceSessionKeyAt(index)?.let { practiceAnswerResults[it] }
            if (result?.autoScored == true && !result.correct) index else null
        }
    }

    fun practiceUnsubmittedQuestionIndexes(): List<Int> {
        if (practiceMode == PRACTICE_MODE_BATCH) return emptyList()
        return practiceQuestions.indices.filter { index ->
            val sessionKey = practiceSessionKeyAt(index) ?: return@filter true
            !practiceAnswerResults.containsKey(sessionKey)
        }
    }

    fun submitUnansweredPracticeQuestionsAsBlank(): Int {
        if (practiceMode == PRACTICE_MODE_BATCH || practiceQuestions.isEmpty()) return 0
        val unsubmittedIndexes = practiceUnsubmittedQuestionIndexes()
        if (unsubmittedIndexes.isEmpty()) return 0

        unsubmittedIndexes.forEach { index ->
            val question = practiceQuestions.getOrNull(index) ?: return@forEach
            val sessionKey = practiceSessionKeyAt(index) ?: return@forEach
            val result = evaluateQuestion(question, emptyList())
            val bank = bankForPracticeIndex(index)
            practiceSessionResults[sessionKey] = result.correct
            practiceAnswerResults[sessionKey] = StudyQuestionResult(
                question = question,
                userAnswer = result.userAnswer,
                userBlankAnswers = result.userBlankAnswers,
                correct = result.correct,
                answerText = result.answerText,
                autoScored = result.autoScored,
                sourceBankId = bank?.id,
                sourceBankName = bank?.name
            )
            upsertPracticeRecordSnapshot()
            if (result.autoScored && result.correct) {
                markWrongQuestionRight(bank = bank, question = question)
            } else if (result.autoScored) {
                addWrongQuestion(
                    bank = bank,
                    question = question,
                    userAnswer = result.userAnswer,
                    source = currentPracticeWrongSource()
                )
            }
        }
        restorePracticeSelectionForCurrentQuestion()
        persist()
        return unsubmittedIndexes.size
    }

    fun goToPracticeQuestion(index: Int) {
        val questions = activePracticeQuestions()
        if (questions.isEmpty()) return
        val minIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchStartIndex() else 0
        val maxIndex = if (practiceMode == PRACTICE_MODE_BATCH) practiceCurrentBatchEndIndex() else questions.lastIndex
        practiceIndex = index.coerceIn(minIndex, maxIndex)
        restorePracticeSelectionForCurrentQuestion()
        persistPracticeSessionSnapshot()
    }

    fun preferredPracticeBatchGroupSize(): Int {
        return resolvePracticeBatchGroupSize(preferredPracticeBatchSizeMode, preferredPracticeBatchCustomSize)
    }

    fun resolvePracticeBatchGroupSize(mode: String, customSize: Int): Int {
        return when (normalizePracticeBatchSizeMode(mode)) {
            "20" -> 20
            "custom" -> customSize.coerceAtLeast(1)
            else -> 10
        }
    }

    fun practiceCurrentBatchStartIndex(): Int {
        if (practiceQuestions.isEmpty()) return 0
        return practiceBatchGroupStartIndex.coerceIn(0, practiceQuestions.lastIndex)
    }

    fun practiceCurrentBatchEndIndex(): Int {
        if (practiceQuestions.isEmpty()) return 0
        val start = practiceCurrentBatchStartIndex()
        return (start + practiceBatchGroupSize - 1).coerceAtMost(practiceQuestions.lastIndex)
    }

    fun practiceCurrentBatchIndexes(): List<Int> {
        if (practiceQuestions.isEmpty()) return emptyList()
        return (practiceCurrentBatchStartIndex()..practiceCurrentBatchEndIndex()).toList()
    }

    fun practiceCurrentBatchQuestions(): List<Question> {
        return practiceCurrentBatchIndexes().mapNotNull { index -> practiceQuestions.getOrNull(index) }
    }

    fun practiceCurrentBatchTotal(): Int = practiceCurrentBatchQuestions().size

    fun practiceBatchGroupNumber(): Int {
        if (practiceQuestions.isEmpty()) return 0
        return practiceCurrentBatchStartIndex() / practiceBatchGroupSize + 1
    }

    fun practiceBatchGroupCount(): Int {
        if (practiceQuestions.isEmpty()) return 0
        return (practiceQuestions.size + practiceBatchGroupSize - 1) / practiceBatchGroupSize
    }

    fun canStartNextPracticeBatchGroup(): Boolean {
        return practiceMode == PRACTICE_MODE_BATCH &&
            practiceBatchSubmitted &&
            practiceCurrentBatchEndIndex() < practiceQuestions.lastIndex
    }

    fun startNextPracticeBatchGroup(): Boolean {
        if (!canStartNextPracticeBatchGroup()) return false
        practiceBatchGroupStartIndex = practiceCurrentBatchEndIndex() + 1
        practiceIndex = practiceBatchGroupStartIndex
        selectedAnswer = emptyList()
        practiceLastResult = null
        practiceBatchSubmitted = false
        restorePracticeSelectionForCurrentQuestion()
        return true
    }

    fun isAllPracticeBatchGroupsSubmitted(): Boolean {
        return practiceMode == PRACTICE_MODE_BATCH &&
            practiceBatchSubmitted &&
            practiceCurrentBatchEndIndex() >= practiceQuestions.lastIndex &&
            practiceQuestions.indices.all { index -> practiceSessionKeyAt(index)?.let(practiceAnswerResults::containsKey) == true }
    }


    fun startExam(questionCount: Int, durationMinutes: Int): Boolean {
        return startExam(
            questionCount = questionCount,
            durationMinutes = durationMinutes,
            allowedTypes = QuestionType.values().toSet(),
            typeScores = defaultExamTypeScores()
        )
    }

    fun startExam(
        questionCount: Int,
        durationMinutes: Int,
        allowedTypes: Set<QuestionType>,
        typeScores: Map<QuestionType, Double>,
        randomize: Boolean = false
    ): Boolean {
        val selectedTypes = allowedTypes.ifEmpty { objectiveQuestionTypes() }
        val source = activePracticePoolSources().filter { it.question.type in selectedTypes }
        if (source.isEmpty()) return false

        val count = questionCount.coerceIn(1, source.size)
        val pickedItems = if (randomize) source.shuffled().take(count) else source.take(count)
        return beginExam(pickedItems, durationMinutes, typeScores)
    }

    fun startExamByTypeCounts(
        typeCounts: Map<QuestionType, Int>,
        durationMinutes: Int,
        typeScores: Map<QuestionType, Double>
    ): Boolean {
        val source = activePracticePoolSources()
        val pickedItems = typeCounts.entries.flatMap { (type, count) ->
            if (count <= 0) emptyList() else source.filter { it.question.type == type }.shuffled().take(count)
        }.shuffled()
        if (pickedItems.isEmpty()) return false
        return beginExam(pickedItems, durationMinutes, typeScores)
    }

    private fun beginExam(
        sourceItems: List<PracticeQuestionSource>,
        durationMinutes: Int,
        typeScores: Map<QuestionType, Double>
    ): Boolean {
        if (sourceItems.isEmpty()) return false
        examQuestions = sourceItems.map { it.question }
        examTypeScores = defaultExamTypeScores() + typeScores.mapValues { it.value.coerceAtLeast(0.0) }
        examIndex = 0
        examDurationSeconds = durationMinutes.coerceAtLeast(1) * 60
        examRemainingSeconds = examDurationSeconds
        examFinished = false
        examAutoSubmitted = false
        examOptionShuffleSessionEnabled = examOptionShuffleEnabled
        examOptionShuffleSeed = System.currentTimeMillis()
        examAnswers.clear()
        examQuestionBankIds.clear()
        examQuestionBankNames.clear()
        sourceItems.forEach { item ->
            if (item.bankId.isNotBlank()) examQuestionBankIds[item.question.id] = item.bankId
            if (item.bankName.isNotBlank()) examQuestionBankNames[item.question.id] = item.bankName
        }
        examSessionScopeType = practiceScopeType
        examSessionScopeName = currentPracticeScopeLabel()
        return true
    }

    fun resetExam() {
        examQuestions = emptyList()
        examIndex = 0
        examDurationSeconds = 0
        examRemainingSeconds = 0
        examFinished = false
        examAutoSubmitted = false
        examOptionShuffleSessionEnabled = false
        examOptionShuffleSeed = 0L
        examTypeScores = defaultExamTypeScores()
        examAnswers.clear()
        examQuestionBankIds.clear()
        examQuestionBankNames.clear()
        examSessionScopeType = null
        examSessionScopeName = null
    }

    fun currentExamQuestion(): Question? {
        if (examQuestions.isEmpty()) return null
        val safeIndex = examIndex.coerceIn(0, examQuestions.lastIndex)
        if (safeIndex != examIndex) examIndex = safeIndex
        return examQuestions[safeIndex]
    }

    fun nextExamQuestion() {
        if (examQuestions.isEmpty()) return
        examIndex = (examIndex + 1).coerceAtMost(examQuestions.lastIndex)
    }

    fun previousExamQuestion() {
        if (examQuestions.isEmpty()) return
        examIndex = (examIndex - 1).coerceAtLeast(0)
    }

    fun jumpToExamQuestion(index: Int) {
        if (examQuestions.isEmpty()) return
        examIndex = index.coerceIn(0, examQuestions.lastIndex)
    }

    fun toggleExamAnswer(key: String, multiple: Boolean) {
        val question = currentExamQuestion() ?: return
        val current = examAnswers[question.id].orEmpty()
        val updated = if (multiple) {
            if (current.contains(key)) current - key else current + key
        } else {
            listOf(key)
        }
        examAnswers[question.id] = updated
    }

    fun updateExamTextAnswer(text: String) {
        val question = currentExamQuestion() ?: return
        val cleanAnswer = text.trim()
        if (cleanAnswer.isBlank()) {
            examAnswers.remove(question.id)
        } else {
            examAnswers[question.id] = listOf(cleanAnswer)
        }
    }

    fun updateExamClozeAnswer(index: Int, key: String) {
        val question = currentExamQuestion() ?: return
        if (question.type != QuestionType.CLOZE || index !in question.clozeItems.indices) return
        if (question.clozeItems[index].options.none { it.key.equals(key, ignoreCase = true) }) return
        val next = ClozeSupport.padAnswers(examAnswers[question.id].orEmpty(), question.clozeItems.size).toMutableList()
        next[index] = key.uppercase()
        examAnswers[question.id] = next
    }

    fun updateExamBlankAnswer(index: Int, text: String) {
        val question = currentExamQuestion() ?: return
        if (!MultiBlankSupport.hasStructuredAnswers(question)) return
        val count = question.blankAnswers.size
        if (index !in 0 until count) return
        val next = MultiBlankSupport.padUserAnswers(examAnswers[question.id].orEmpty(), count).toMutableList()
        next[index] = text
        if (next.none { it.isNotBlank() }) {
            examAnswers.remove(question.id)
        } else {
            examAnswers[question.id] = next
        }
    }

    fun submitExam(autoSubmitted: Boolean = false) {
        if (examQuestions.isEmpty() || examFinished) return
        examFinished = true
        examAutoSubmitted = autoSubmitted

        val summary = examSummary()
        val now = System.currentTimeMillis()
        val usedSeconds = summary.durationSeconds - summary.remainingSeconds
        val involvedBankIds = examQuestions.mapNotNull { examQuestionBankIds[it.id] }.distinct()
        val isGroupExam = examSessionScopeType == PRACTICE_SCOPE_GROUP
        val recordBank = if (isGroupExam) null else involvedBankIds.singleOrNull()?.let { bankId -> banks.firstOrNull { it.id == bankId } }
        val recordName = if (isGroupExam) {
            examSessionScopeName ?: "分组考试"
        } else {
            recordBank?.name ?: examSessionScopeName ?: "未命名题库"
        }
        val detailResults = examQuestions.map { question ->
            val userAnswer = examAnswers[question.id].orEmpty()
            val result = evaluateQuestion(question, userAnswer)
            val maxScore = scoreForExamQuestion(question)
            val sourceBank = bankForExamQuestion(question)
            StudyQuestionResult(
                question = question,
                userAnswer = result.userAnswer,
                userBlankAnswers = result.userBlankAnswers,
                correct = result.correct,
                answerText = result.answerText,
                earnedScore = if (result.autoScored) {
                    if (question.type == QuestionType.CLOZE && question.clozeItems.isNotEmpty())
                        maxScore * ClozeSupport.correctCount(question, userAnswer) / question.clozeItems.size
                    else if (result.correct) maxScore else 0.0
                } else null,
                maxScore = if (result.autoScored) maxScore else null,
                autoScored = result.autoScored,
                sourceBankId = sourceBank?.id,
                sourceBankName = sourceBank?.name ?: examQuestionBankNames[question.id]
            )
        }
        markContentDirty(KEY_STUDY_RECORDS)
        studyRecords.add(
            0,
            StudyRecord(
                id = "exam_${now}",
                bankId = recordBank?.id,
                bankName = recordName,
                source = "考试",
                title = if (isGroupExam) "${recordName} · 分组考试" else "原生考试",
                total = summary.total,
                correct = summary.correct,
                timestamp = now,
                durationSeconds = usedSeconds,
                autoSubmitted = autoSubmitted,
                startedAt = now - usedSeconds * 1000L,
                earnedScore = summary.earnedScore,
                totalScore = summary.totalScore,
                questionResults = detailResults,
                scopeType = examSessionScopeType,
                scopeName = examSessionScopeName
            )
        )
        pruneStudyRecords()

        examQuestions.forEach { question ->
            val userAnswer = examAnswers[question.id].orEmpty()
            val result = evaluateQuestion(question, userAnswer)
            val sourceBank = bankForExamQuestion(question)
            if (result.autoScored && result.correct) {
                markWrongQuestionRight(bank = sourceBank, question = question)
            } else if (result.autoScored) {
                addWrongQuestion(
                    bank = sourceBank,
                    question = question,
                    userAnswer = userAnswer,
                    source = "考试"
                )
            }
        }
        persist()
    }

    fun tickExam() {
        if (examFinished || examQuestions.isEmpty()) return
        if (examRemainingSeconds > 0) {
            examRemainingSeconds -= 1
        }
        if (examRemainingSeconds <= 0 && !examFinished) {
            submitExam(autoSubmitted = true)
        }
    }

    fun isExamQuestionAnswered(question: Question): Boolean {
        return MultiBlankSupport.isUserAnswerComplete(question, examAnswers[question.id].orEmpty())
    }

    fun examAnsweredCount(): Int = examQuestions.count(::isExamQuestionAnswered)

    fun examCorrectCount(): Int = examQuestions.count { question ->
        val result = evaluateQuestion(question, examAnswers[question.id].orEmpty())
        result.autoScored && result.correct
    }

    /** 考试每题结果：null=未作答；true=对；false=错。仅交卷后有意义。 */
    fun examAnswerResultAt(index: Int): Boolean? {
        val question = examQuestions.getOrNull(index) ?: return null
        val answer = examAnswers[question.id] ?: return null
        if (answer.isEmpty()) return null
        return evaluateQuestion(question, answer).correct
    }

    /** 错题重练：从当前会话筛出答错题（practiceAnswerResults 中 correct=false），用其开一局新会话；原会话进度做快照保留。 */
    internal fun startWrongQuestionRetry(): Boolean {
        val wrongQuestions = practiceAnswerResults.values
            .filter { !it.correct }
            .map { it.question }
            .distinctBy { it.id }
        if (wrongQuestions.isEmpty()) {
            return false
        }
        // 原会话进度快照保留
        _retainedPracticeSession = RetainedPracticeSession(
            questions = practiceQuestions.toList(),
            index = practiceIndex,
            answers = practiceAnswerResults.toMap(),
            drafts = practiceDraftAnswers.toMap(),
            sessionResults = practiceSessionResults.toMap(),
            keys = practiceQuestionSessionKeys.toList(),
            bankIds = practiceQuestionBankIds.toMap()
        )
        isWrongQuestionRetry = true
        wrongQuestionRetryCount = wrongQuestions.size
        return startPracticeSession(
            questionCount = wrongQuestions.size,
            allowedTypes = wrongQuestions.map { it.type }.toSet(),
            sourceQuestions = wrongQuestions,
            sourceLabel = "错题重练",
            randomize = true,
            practiceMode = PRACTICE_MODE_INSTANT
        )
    }

    /** 错题重练前会话的快照（保留原会话进度，供后续恢复入口使用）。 */
    private data class RetainedPracticeSession(
        val questions: List<Question>,
        val index: Int,
        val answers: Map<String, StudyQuestionResult>,
        val drafts: Map<String, List<String>>,
        val sessionResults: Map<String, Boolean>,
        val keys: List<String>,
        val bankIds: Map<String, String>
    )

    private var _retainedPracticeSession: RetainedPracticeSession? = null

    /** 是否有保留的原会话快照（错题重练时保留），供 UI 判断是否显示「返回原练习」入口。 */
    val hasRetainedPracticeSession: Boolean
        get() = _retainedPracticeSession != null

    /** 将错题重练前的会话快照恢复为当前会话（当前版本无 UI 入口自动恢复，由后续迭代接入）。 */
    internal fun restorePreviousPracticeSession(): Boolean {
        _retainedPracticeSession?.let { snap ->
            val currentId = snap.questions.getOrNull(snap.index)?.id
            practiceQuestions = sortByTypeRank(snap.questions.toMutableList()) { it }
            if (currentId != null) {
                val newIndex = practiceQuestions.indexOfFirst { it.id == currentId }
                if (newIndex >= 0) practiceIndex = newIndex
            } else {
                practiceIndex = snap.index
            }
            practiceAnswerResults.clear(); practiceAnswerResults.putAll(snap.answers)
            practiceDraftAnswers.clear(); practiceDraftAnswers.putAll(snap.drafts)
            practiceSessionResults.clear(); practiceSessionResults.putAll(snap.sessionResults)
            practiceQuestionSessionKeys = snap.keys.toMutableList()
            practiceQuestionBankIds.clear(); practiceQuestionBankIds.putAll(snap.bankIds)
            _retainedPracticeSession = null
            return true
        } ?: run { return false }
    }

    /** 预留接口：只看错题条目筛选。 */
    internal fun filterAnswerSheetWrongOnly(entries: List<PracticeAnswerSheetEntry>): List<PracticeAnswerSheetEntry> =
        entries.filter { it.status == PracticeAnswerSheetStatus.INCORRECT }

    /** 导出错题：把当前会话答错的题导出为 Markdown 文件。 */
    internal fun exportWrongQuestions(format: ExportFormat = ExportFormat.JSON, scope: WrongBookScope = WrongBookScope.ALL_BANKS): String {
        val context = appContext ?: return "未获取到应用上下文"

        // 筛选当前会话答错的题（correct == false）
        val wrongResults = practiceAnswerResults.values
            .filter { !it.correct }
            .map { it.question to it.userAnswer }
            .distinctBy { it.first.id }

        if (wrongResults.isEmpty()) {
            return "本局暂无错题"
        }

        // 题库名
        val bank = activeBank()
        val bankName = bank?.name ?: "未命名题库"
        val safeBankName = bankName.replace(Regex("[\\\\/:*?\"<>|]"), "_")

        // 文件名：错题_<题库名>_<yyyyMMdd_HHmm>.md
        val now = Date()
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(now)
        val fileName = "错题_${safeBankName}_${dateStr}.md"

        // 落盘位置：App 私有外部目录 /sdcard/Android/data/<pkg>/files/exports/
        val exportsDir = context.getExternalFilesDir(null)?.let { File(it, "exports") } ?: return "无法获取存储目录"
        exportsDir.mkdirs()
        val file = File(exportsDir, fileName)

        // 构建 Markdown 内容
        val sb = StringBuilder()
        sb.append("# 错题导出\n\n")
        sb.append("题库：$bankName\n")
        sb.append("导出时间：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(now)}\n")
        sb.append("错题数：${wrongResults.size}\n\n")

        wrongResults.forEachIndexed { index, (question, userAnswer) ->
            // 题号：判断题显示「判断第 N 题」
            val questionLabel = if (question.type == QuestionType.JUDGE) "判断第 ${question.number} 题" else "第 ${question.number} 题"
            sb.append("## $questionLabel\n\n")
            sb.append("**题型：** ${question.type.name}\n\n")
            sb.append("**题目：** ${question.question}\n\n")

            if (question.options.isNotEmpty()) {
                sb.append("**选项：**\n")
                question.options.forEach { opt ->
                    val mark = if (effectiveCorrectAnswers(question).contains(opt.key)) " （正确答案）" else ""
                    sb.append("- ${opt.key}. ${opt.text}${mark}\n")
                }
                sb.append("\n")
            }

            sb.append("**正确答案：** ${effectiveCorrectAnswers(question).joinToString(",")}\n\n")
            sb.append("**你的答案：** ${if (userAnswer.isEmpty()) "未作答" else userAnswer.joinToString(",")}\n\n")
            sb.append("**解析：** ${question.analysis.ifBlank { "暂无解析" }}\n\n")

            // 每两题之间空一行（除了最后一题）
            if (index < wrongResults.size - 1) {
                sb.append("\n")
            }
        }

        try {
            FileWriter(file).use { fw ->
                fw.write(sb.toString())
            }
            return file.absolutePath
        } catch (e: IOException) {
            return "导出失败：${e.message}"
        }
    }

    internal enum class WrongBookScope { CURRENT_BANK, ALL_BANKS }
    internal enum class ExportFormat { JSON, CSV, TXT }
    internal data class ChapterStat(val chapter: String, val total: Int, val correct: Int, val wrong: Int, val unanswered: Int, val accuracy: Int)

    private data class MutableChapterStat(
        val chapter: String,
        var total: Int = 0,
        var correct: Int = 0,
        var wrong: Int = 0,
        var unanswered: Int = 0
    ) {
        fun toChapterStat() = ChapterStat(
            chapter = chapter,
            total = total,
            correct = correct,
            wrong = wrong,
            unanswered = unanswered,
            accuracy = if (total == 0) 0 else (correct * 100 / total)
        )
    }

    /** 按章节统计：本局会话口径。
     *  分组优先级：question.category 非空 → 用它；否则按题型（单选/多选/判断）；否则「未分类」。
     */
    internal fun getChapterStatistics(bankId: String? = null): Map<String, ChapterStat> {
        if (practiceQuestions.isEmpty()) return emptyMap()

        val stats = mutableMapOf<String, MutableChapterStat>()

        practiceQuestions.forEachIndexed { index, question ->
            val groupName = when {
                question.category.isNotBlank() -> question.category
                question.type == QuestionType.SINGLE -> "单选题"
                question.type == QuestionType.MULTIPLE -> "多选题"
                question.type == QuestionType.JUDGE -> "判断题"
                else -> "未分类"
            }

            val stat = stats.getOrPut(groupName) { MutableChapterStat(groupName) }
            stat.total++

            val sessionKey = practiceQuestionSessionKeys.getOrNull(index)
            if (sessionKey != null) {
                val result = practiceAnswerResults[sessionKey]
                if (result != null) {
                    if (result.correct) stat.correct++ else stat.wrong++
                } else {
                    stat.unanswered++
                }
            } else {
                stat.unanswered++
            }
        }

        return stats.mapValues { it.value.toChapterStat() }
    }

    fun examSummary(): ExamSummary {
        return ExamSummary(
            total = examQuestions.size,
            answered = examAnsweredCount(),
            correct = examCorrectCount(),
            durationSeconds = examDurationSeconds,
            remainingSeconds = examRemainingSeconds,
            autoSubmitted = examAutoSubmitted,
            totalScore = examTotalScore(),
            earnedScore = examEarnedScore()
        )
    }

    fun examTotalScore(): Double = examQuestions.sumOf { question ->
        if (isAutoScoredQuestionType(question.type) &&
            (question.type != QuestionType.CLOZE || ClozeSupport.hasCompleteReference(question)))
            scoreForExamQuestion(question) else 0.0
    }

    fun examEarnedScore(): Double = examQuestions.sumOf { question ->
        val result = evaluateQuestion(question, examAnswers[question.id].orEmpty())
        if (!result.autoScored) 0.0
        else if (question.type == QuestionType.CLOZE && question.clozeItems.isNotEmpty())
            scoreForExamQuestion(question) * ClozeSupport.correctCount(question, examAnswers[question.id].orEmpty()) / question.clozeItems.size
        else if (result.correct) scoreForExamQuestion(question) else 0.0
    }



    fun exportBanksBackupJson(bankIds: Set<String>): String {
        val selectedBanks = banks.filter { bankIds.contains(it.id) }
        return buildBackupJson(
            kind = "shiroha_quiz_selected_banks",
            selectedBanks = selectedBanks,
            includeWrongBook = false,
            includeSlashedQuestions = false,
            includeFavorites = false,
            includeStudyRecords = false,
            assetMapping = null
        ).toString(2)
    }

    fun exportFullBackupJson(): String {
        return buildBackupJson(
            kind = "shiroha_quiz_full_backup",
            selectedBanks = banks,
            includeWrongBook = true,
            includeSlashedQuestions = true,
            includeFavorites = true,
            includeStudyRecords = true,
            assetMapping = null
        ).toString(2)
    }

    fun exportBanksBackupZip(bankIds: Set<String>): ByteArray {
        val selectedBanks = banks.filter { bankIds.contains(it.id) }
        return buildBackupZip(
            kind = "shiroha_quiz_selected_banks",
            selectedBanks = selectedBanks,
            includeWrongBook = false,
            includeSlashedQuestions = false,
            includeFavorites = false,
            includeStudyRecords = false
        )
    }

    /** 全量备份导出：解析与序列化都在 IO 线程，调用方须在协程里调用（UI/WebDAV 用这个）。 */
    suspend fun exportFullBackupZipAsync(): ByteArray =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { exportFullBackupZip() }

    /** 所选题库导出：同上，整段在 IO。 */
    suspend fun exportBanksBackupZipAsync(bankIds: Set<String>): ByteArray =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { exportBanksBackupZip(bankIds) }

    /** 覆盖恢复：整段（全量解析、安全备份、落盘）在 IO 线程执行，避免主线程 ANR。 */
    suspend fun replaceContentFromBackupBytesAsync(bytes: ByteArray): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            replaceContentFromBackupBytes(bytes)
        }

    fun exportFullBackupZip(): ByteArray {
        loadAllBanksBlocking()
        return buildBackupZip(
            kind = "shiroha_quiz_full_backup",
            selectedBanks = banks,
            includeWrongBook = true,
            includeSlashedQuestions = true,
            includeFavorites = true,
            includeStudyRecords = true
        )
    }

    /** Throws IllegalArgumentException for unsafe, unsupported or lossy input; has no side effects. */
    fun previewBackupBytes(bytes: ByteArray): BackupContentPreview = readValidatedBackup(bytes).preview

    /** Call on the repository's owning (UI) thread, with no concurrent content edits. */
    fun replaceContentFromBackupBytes(bytes: ByteArray): String {
        val context = appContext ?: return "恢复失败：原生仓库尚未初始化。"
        loadAllBanksBlocking()
        val incoming = runCatching { readValidatedBackup(bytes) }
            .getOrElse { return "恢复失败：${it.message ?: "备份不安全或数据损坏"}。" }
        // 备份完整性预检：清单不符直接拒绝，绝不恢复一半
        verifyBackupManifest(bytes)?.let { return it }
        // --- record-events 目录恢复 (最小改动：有则写入，无则静默兼容旧备份) ---
        val recordEventsDir = File(context.filesDir, "record-events")
        try {
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (name.startsWith("record-events/") && !entry.isDirectory) {
                        val relativeName = name.substringAfter("record-events/")
                        // 安全检查：防止路径穿越/非法字符
                        if (!SafeZipReader.isSafeEntryName(relativeName)) {
                            zip.closeEntry()
                            throw IllegalArgumentException("Unsafe record-events entry name: $relativeName")
                        }
                        recordEventsDir.mkdirs()
                        // 先写入临时文件，再原子替换，避免半个文件
                        val tmpFile = File(recordEventsDir, "." + relativeName + ".tmp")
                        FileOutputStream(tmpFile).use { out ->
                            out.write(zip.readBytes())
                            out.flush()
                        }
                        if (!tmpFile.renameTo(File(recordEventsDir, relativeName))) {
                            zip.closeEntry()
                            throw IOException("Failed to atomic-replace tmp file for $relativeName")
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: IllegalArgumentException) {
            // 安全检查失败，不恢复 record-events，但不影响主恢复流程
        } catch (e: IOException) {
            // IO 错误也不影响主恢复流程
        }
        val previous = currentBackupContent()
        val restorePracticeMetadata = capturePracticeRestoreMetadata()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previousPreferences = contentPreferenceKeys.associateWith { key -> prefs.getString(key, null) }
        val safetyDir = File(context.noBackupFilesDir, "cloud_restore_safety")
        val pending = File(safetyDir, "pending.json")
        val assetDir = File(context.filesDir, "question_assets/cloud_restore_${UUID.randomUUID()}")
        var journalWritten = false
        var persistenceAttempted = false
        try {
            check(!pending.exists()) { "存在未完成恢复，请重启应用完成本地回滚" }
            check(safetyDir.isDirectory || safetyDir.mkdirs()) { "无法创建安全备份目录" }
            // Unlike the append importer, verify that the safety ZIP itself loses nothing.
            val localFiles = contentQuestions(previous).flatMap { it.images }.map { File(it.localPath) }
                .filter { it.isFile }.distinctBy { it.absolutePath }
            check(localFiles.all { it.length() in 1..BACKUP_ENTRY_LIMIT.toLong() } &&
                localFiles.sumOf { it.length() } <= BACKUP_TOTAL_LIMIT) { "本地资产超过安全备份限制" }
            val safetyBytes = exportFullBackupZip()
            val safety = readValidatedBackup(safetyBytes)
            check(safety.preview.bankCount == previous.banks.size &&
                safety.preview.questionCount == previous.banks.sumOf { it.questions.size } &&
                safety.preview.wrongCount == previous.wrong.size &&
                safety.preview.favoriteCount == previous.favorites.size &&
                safety.preview.recordCount == previous.records.size &&
                safety.preview.slashedCount == previous.slashed.size) { "本地安全备份不完整" }
            val originalQuestions = contentQuestions(previous)
            val safetyQuestions = contentQuestions(safety.content)
            check(originalQuestions.size == safetyQuestions.size) { "安全备份记录明细不完整" }
            originalQuestions.zip(safetyQuestions).forEach { (original, saved) ->
                check(original.images.size == saved.images.size) { "安全备份图片不完整" }
                original.images.zip(saved.images).forEach { (image, savedImage) ->
                    val file = File(image.localPath)
                    if (file.isFile) check(safety.assets[savedImage.localPath]?.contentEquals(file.readBytes()) == true) {
                        "安全备份资产内容不一致"
                    }
                }
            }
            pruneCloudRestoreSafety(safetyDir, keep = 2)
            val token = "${System.currentTimeMillis()}_${UUID.randomUUID()}"
            val safetyFile = File(safetyDir, "$token.zip")
            writeSyncedFile(safetyFile, safetyBytes)
            readValidatedBackup(safetyFile.readBytes())
            val rollbackJson = JSONObject()
            previousPreferences.forEach { (key, value) -> rollbackJson.put(key, value ?: JSONObject.NULL) }
            rollbackJson.put("restoreAssetDirectory", assetDir.name)
            val journalBytes = rollbackJson.toString().toByteArray(Charsets.UTF_8)
            strictBackupJson(journalBytes, BACKUP_TOTAL_LIMIT)
            writeSyncedFile(File(safetyDir, "$token.preferences.json"), journalBytes)

            // New assets get a private, unique directory; old assets are never moved or deleted.
            val replacement = materializeBackupContent(incoming, assetDir)
            val replacementPreferences = contentPreferences(replacement)
            writeSyncedFile(pending, journalBytes)
            journalWritten = true
            persistenceAttempted = true
            check(writeContentPreferences(context, replacementPreferences)) { "内容持久化失败" }
            // All observable content/session changes abort together if publishing fails.
            Snapshot.withMutableSnapshot {
                publishBackupContent(replacement)
                resetPracticeState()
                resetExam()
                commitBankStorage(context, replacement.banks)
                check(pending.delete()) { "无法完成恢复事务日志" }
            }
            return "已覆盖恢复 ${replacement.banks.size} 个题库、${replacement.wrong.size} 条错题、" +
                "${replacement.favorites.size} 条收藏、${replacement.records.size} 条记录；本机设置与密钥保持不变。"
        } catch (failure: Exception) {
            restorePracticeMetadata()
            val rolledBack = !persistenceAttempted || runCatching {
                writeContentPreferences(context, previousPreferences)
            }.getOrDefault(false)
            if (journalWritten) {
                if (rolledBack) pending.delete()
                else if (!pending.exists()) runCatching {
                    val journal = JSONObject()
                    previousPreferences.forEach { (key, value) -> journal.put(key, value ?: JSONObject.NULL) }
                    journal.put("restoreAssetDirectory", assetDir.name)
                    writeSyncedFile(pending, journal.toString().toByteArray(Charsets.UTF_8))
                }
            }
            // A failed mutable snapshot never exposes replacement objects or resets sessions.
            assetDir.deleteRecursively()
            return "恢复失败：${failure.message ?: "恢复事务失败"}；原内容和原资产未替换。" +
                if (!rolledBack) "磁盘回滚未完成，已保留恢复日志，请重启应用重试。" else ""
        }
    }

    private val contentPreferenceKeys = listOf(
        KEY_BANKS, KEY_ACTIVE_BANK_ID, KEY_WRONG_BOOK, KEY_SLASHED_QUESTIONS,
        KEY_FAVORITE_QUESTIONS, KEY_STUDY_RECORDS
    )

    private data class BackupContent(
        val banks: List<QuizBank>,
        val wrong: List<WrongQuestionEntry>,
        val favorites: List<FavoriteQuestionEntry>,
        val records: List<StudyRecord>,
        val slashed: List<SlashedQuestionEntry>,
        val activeBankId: String?
    )

    private data class ValidatedBackup(
        val content: BackupContent,
        val assets: Map<String, ByteArray>,
        val preview: BackupContentPreview
    )

    private fun currentBackupContent() = BackupContent(
        banks.toList(), wrongBook.toList(), favoriteQuestions.toList(), studyRecords.toList(),
        slashedQuestions.toList(), activeBankId
    )

    // These session metadata fields are not Compose state, so snapshot abort cannot restore them.
    private fun capturePracticeRestoreMetadata(): () -> Unit {
        val scopeType = practiceSessionScopeType
        val scopeName = practiceSessionScopeName
        val bankId = practiceSequentialBankId
        val startIndex = practiceSequentialStartIndex
        val recite = practiceSequentialUsesReciteProgress
        val nextIndex = practiceSequentialNextIndexAfterComplete
        return {
            practiceSessionScopeType = scopeType
            practiceSessionScopeName = scopeName
            practiceSequentialBankId = bankId
            practiceSequentialStartIndex = startIndex
            practiceSequentialUsesReciteProgress = recite
            practiceSequentialNextIndexAfterComplete = nextIndex
        }
    }

    private fun contentPreferences(content: BackupContent): Map<String, String?> = linkedMapOf(
        KEY_BANKS to banksToJson(content.banks), KEY_ACTIVE_BANK_ID to content.activeBankId,
        KEY_WRONG_BOOK to wrongBookToJson(content.wrong),
        KEY_SLASHED_QUESTIONS to slashedQuestionsToJson(content.slashed),
        KEY_FAVORITE_QUESTIONS to favoriteQuestionsToJson(content.favorites),
        KEY_STUDY_RECORDS to studyRecordsToJson(content.records)
    )

    private fun writeContentPreferences(context: Context, values: Map<String, String?>): Boolean {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        contentPreferenceKeys.forEach { key ->
            val value = values[key]
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        return editor.commit()
    }

    private fun publishBackupContent(content: BackupContent) {
        markAllContentDirty()
        banks.clear()
        banks.addAll(content.banks)
        content.banks.forEach(::registerMaterials)
        unloadedBankIds.clear()
        indexedBankQuestionCounts.clear()
        content.banks.forEach { bank -> indexedBankQuestionCounts[bank.id] = bank.questions.size }
        wrongBook.clear()
        wrongBook.addAll(content.wrong)
        favoriteQuestions.clear()
        favoriteQuestions.addAll(content.favorites)
        studyRecords.clear()
        studyRecords.addAll(content.records)
        slashedQuestions.clear()
        slashedQuestions.addAll(content.slashed)
        activeBankId = content.activeBankId
    }

    private fun recoverPendingCloudRestore(context: Context) {
        val pending = File(context.noBackupFilesDir, "cloud_restore_safety/pending.json")
        if (!pending.exists()) return
        val root = strictBackupJson(pending.readBytes(), BACKUP_TOTAL_LIMIT) as? JSONObject
            ?: error("Invalid cloud restore rollback journal")
        check(root.length() == contentPreferenceKeys.size + 1 && contentPreferenceKeys.all(root::has)) {
            "Incomplete cloud restore rollback journal"
        }
        val assetName = root.getString("restoreAssetDirectory")
        check(assetName.matches(Regex("cloud_restore_[0-9a-fA-F-]{36}"))) { "Invalid rollback asset directory" }
        val values = contentPreferenceKeys.associateWith { key ->
            check(root.isNull(key) || root.get(key) is String) { "Invalid rollback preference" }
            if (root.isNull(key)) null else root.getString(key)
        }
        check(writeContentPreferences(context, values)) { "Cloud restore rollback could not be persisted" }
        val assets = File(context.filesDir, "question_assets/$assetName")
        check(!assets.exists() || assets.deleteRecursively()) { "Cloud restore assets could not be rolled back" }
        check(pending.delete()) { "Cloud restore rollback journal could not be removed" }
    }

    private fun writeSyncedFile(target: File, bytes: ByteArray) {
        check(!target.exists()) { "Safety file already exists" }
        val temp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { output -> output.write(bytes); output.fd.sync() }
            check(temp.renameTo(target)) { "Cannot publish safety file" }
        } finally {
            temp.delete()
        }
    }

    private fun pruneCloudRestoreSafety(directory: File, keep: Int) {
        val backups = directory.listFiles()?.filter { it.name.endsWith(".zip") }
            ?.sortedByDescending { it.name } ?: emptyList()
        backups.drop(keep).forEach { backup ->
            val preferences = File(directory, backup.name.removeSuffix(".zip") + ".preferences.json")
            check(!preferences.exists() || preferences.delete()) { "Cannot prune safety preferences" }
            check(backup.delete()) { "Cannot prune safety backup" }
        }
        directory.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    private const val BACKUP_ENTRY_LIMIT = 20 * 1024 * 1024
    private const val BACKUP_JSON_LIMIT = 150 * 1024 * 1024
    private const val BACKUP_TOTAL_LIMIT = 100 * 1024 * 1024
    private const val BACKUP_COUNT_LIMIT = 1000

    private data class BackupZipEntry(
        val name: String, val size: Long, val crc: Long, val offset: Long,
        val compressedSize: Long, val payloadEnd: Long, val flags: Int
    )

    // ZipInputStream alone accepts a truncated/missing central directory. Verify both views.
    private fun validatedZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        fun u16(offset: Int): Int {
            require(offset >= 0 && offset + 2 <= bytes.size) { "ZIP header truncated" }
            return (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
        }
        fun u32(offset: Int): Long = u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
        val end = (bytes.size - 22 downTo maxOf(0, bytes.size - 65557)).firstOrNull { offset ->
            u32(offset) == 0x06054b50L && offset + 22 + u16(offset + 20) == bytes.size
        } ?: throw IllegalArgumentException("ZIP central directory missing or truncated")
        require(u16(end + 4) == 0 && u16(end + 6) == 0 && u16(end + 8) == u16(end + 10)) {
            "Multi-volume ZIP is unsupported"
        }
        val count = u16(end + 10)
        require(count in 1..BACKUP_COUNT_LIMIT) { "ZIP entry count exceeded or empty ZIP" }
        val centralOffset = u32(end + 16)
        require(centralOffset + u32(end + 12) == end.toLong()) { "Invalid ZIP directory bounds" }
        var cursor = centralOffset.toInt()
        val directory = mutableListOf<BackupZipEntry>()
        val names = mutableSetOf<String>()
        var declaredTotal = 0L
        repeat(count) {
            require(cursor >= 0 && cursor + 46 <= end && u32(cursor) == 0x02014b50L) { "Invalid ZIP directory" }
            val flags = u16(cursor + 8)
            require((flags and 1) == 0 && (flags and 64) == 0) { "Encrypted ZIP is unsupported" }
            require(u16(cursor + 10) in listOf(0, 8) && u16(cursor + 34) == 0) { "Unsupported ZIP entry" }
            val size = u32(cursor + 24)
            declaredTotal += size
            require(declaredTotal <= BACKUP_TOTAL_LIMIT) { "ZIP size limit exceeded" }
            val nameLength = u16(cursor + 28)
            val next = cursor.toLong() + 46 + nameLength + u16(cursor + 30) + u16(cursor + 32)
            require(next <= end && nameLength > 0) { "Truncated ZIP entry name" }
            val name = decodeBackupUtf8(bytes.copyOfRange(cursor + 46, cursor + 46 + nameLength))
            val cleanName = name.removeSuffix("/")
            require(size <= if (cleanName.endsWith(".json", ignoreCase = true)) BACKUP_JSON_LIMIT else BACKUP_ENTRY_LIMIT) { "ZIP entry size limit exceeded" }
            require(name == name.trim() && SafeZipReader.isSafeEntryName(cleanName) && names.add(cleanName)) {
                "Unsafe or duplicate ZIP entry name"
            }
            val localOffset = u32(cursor + 42)
            require(localOffset < centralOffset && u32(localOffset.toInt()) == 0x04034b50L) { "Invalid ZIP local header" }
            val local = localOffset.toInt()
            require(u16(local + 6) == flags && u16(local + 8) == u16(cursor + 10)) { "ZIP local flags/method mismatch" }
            val localNameLength = u16(local + 26)
            val payloadStart = localOffset + 30 + localNameLength + u16(local + 28)
            require(payloadStart <= centralOffset && decodeBackupUtf8(bytes.copyOfRange(local + 30,
                local + 30 + localNameLength)) == name) { "ZIP local name mismatch" }
            val compressedSize = u32(cursor + 20)
            val payloadEnd = payloadStart + compressedSize
            require(payloadEnd <= centralOffset) { "ZIP entry overlaps central directory" }
            val crc = u32(cursor + 16)
            if ((flags and 8) == 0) require(u32(local + 14) == crc && u32(local + 18) == compressedSize &&
                u32(local + 22) == size) { "ZIP local sizes/CRC mismatch" }
            directory += BackupZipEntry(name, size, crc, localOffset, compressedSize, payloadEnd, flags)
            cursor = next.toInt()
        }
        require(cursor == end && directory.map { it.offset }.distinct().size == count &&
            directory.minOf { it.offset } == 0L) { "Ambiguous ZIP directory" }
        val ordered = directory.sortedBy { it.offset }
        ordered.forEachIndexed { index, entry ->
            val nextOffset = ordered.getOrNull(index + 1)?.offset ?: centralOffset
            val gap = nextOffset - entry.payloadEnd
            if ((entry.flags and 8) == 0) require(gap == 0L) { "Unindexed ZIP data" }
            else {
                val descriptor = entry.payloadEnd.toInt()
                val start = when (gap) {
                    12L -> descriptor
                    16L -> { require(u32(descriptor) == 0x08074b50L) { "Invalid ZIP data descriptor" }; descriptor + 4 }
                    else -> throw IllegalArgumentException("Invalid ZIP data descriptor length")
                }
                require(u32(start) == entry.crc && u32(start + 4) == entry.compressedSize && u32(start + 8) == entry.size) {
                    "ZIP data descriptor mismatch"
                }
            }
        }
        val entries = linkedMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(bytes.inputStream()).use { zip ->
            ordered.forEach { expected ->
                val entry = zip.nextEntry ?: throw IllegalArgumentException("ZIP local entries missing")
                require(entry.name == expected.name) { "ZIP directory/local name mismatch" }
                val entryLimit = if (entry.name.endsWith(".json", ignoreCase = true)) BACKUP_JSON_LIMIT else BACKUP_ENTRY_LIMIT
                val data = SafeZipReader.readEntryBytes(zip, entry, entryLimit.toLong(), BACKUP_TOTAL_LIMIT - total)
                total += data.size
                require(data.size.toLong() == expected.size && entry.crc == expected.crc) { "ZIP entry size/CRC mismatch" }
                zip.closeEntry()
                if (entry.isDirectory) require(data.isEmpty()) { "ZIP directory contains data" }
                else entries[entry.name] = data
            }
            require(zip.nextEntry == null) { "ZIP entries absent from central directory" }
        }
        return entries
    }

    private fun decodeBackupUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    private fun strictBackupJson(bytes: ByteArray, limit: Int = BACKUP_JSON_LIMIT): Any {
        require(bytes.isNotEmpty() && bytes.size <= limit) { "JSON empty or size limit exceeded" }
        val text = decodeBackupUtf8(bytes).removePrefix("\uFEFF")
        StrictBackupJsonSyntax(text).validate()
        return JSONTokener(text).nextValue()
    }

    // Android's org.json accepts comments, duplicate keys and trailing garbage: destructive
    // restore must reject these before using the existing canonical model parsers.
    private class StrictBackupJsonSyntax(private val text: String) {
        private var cursor = 0
        fun validate() {
            value(0)
            whitespace()
            require(cursor == text.length) { "Trailing JSON data" }
        }
        private fun whitespace() {
            while (cursor < text.length && text[cursor] in " \t\r\n") cursor++
        }
        private fun take(ch: Char): Boolean {
            whitespace()
            if (cursor >= text.length || text[cursor] != ch) return false
            cursor++
            return true
        }
        private fun value(depth: Int) {
            require(depth <= 64) { "JSON nesting limit exceeded" }
            whitespace()
            require(cursor < text.length) { "Truncated JSON" }
            when (text[cursor]) {
                '{' -> {
                    cursor++
                    val keys = mutableSetOf<String>()
                    if (!take('}')) {
                        do {
                            whitespace()
                            require(keys.add(string())) { "Duplicate JSON key" }
                            require(take(':')) { "Invalid JSON object" }
                            value(depth + 1)
                            if (take('}')) return
                            require(take(',')) { "Invalid JSON object separator" }
                        } while (true)
                    }
                }
                '[' -> {
                    cursor++
                    if (!take(']')) {
                        do {
                            value(depth + 1)
                            if (take(']')) return
                            require(take(',')) { "Invalid JSON array separator" }
                        } while (true)
                    }
                }
                '"' -> string()
                else -> {
                    val start = cursor
                    while (cursor < text.length && text[cursor] !in " \t\r\n,]}:") cursor++
                    val token = text.substring(start, cursor)
                    require(token in listOf("true", "false", "null") ||
                        token.matches(Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) &&
                        token.toDoubleOrNull()?.isFinite() == true) { "Invalid JSON value" }
                }
            }
        }
        private fun string(): String {
            val start = cursor
            require(cursor < text.length && text[cursor++] == '"') { "JSON string expected" }
            while (cursor < text.length) {
                val ch = text[cursor++]
                require(ch >= ' ') { "Unescaped JSON control character" }
                if (ch == '"') return JSONTokener(text.substring(start, cursor)).nextValue() as String
                if (ch == '\\') {
                    require(cursor < text.length) { "Truncated JSON escape" }
                    val escaped = text[cursor++]
                    require(escaped in "\"\\/bfnrtu") { "Invalid JSON escape" }
                    if (escaped == 'u') {
                        require(cursor + 4 <= text.length && text.substring(cursor, cursor + 4)
                            .all { it in "0123456789abcdefABCDEF" }) { "Invalid Unicode escape" }
                        cursor += 4
                    }
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }
    }

    private fun readValidatedBackup(bytes: ByteArray): ValidatedBackup {
        try {
            require(bytes.isNotEmpty() && bytes.size <= if (looksLikeZip(bytes)) BACKUP_TOTAL_LIMIT else BACKUP_JSON_LIMIT) { "Backup empty or size limit exceeded" }
            val entries = if (looksLikeZip(bytes)) validatedZipEntries(bytes) else emptyMap()
            val json = if (entries.isEmpty()) bytes else entries["backup.json"] ?: run {
                val candidates = entries.filterKeys { it.endsWith(".json", ignoreCase = true) }
                require(candidates.size == 1) { "ZIP must contain one unambiguous backup JSON" }
                candidates.values.single()
            }
            val raw = strictBackupJson(json)
            val root = when (raw) {
                is JSONObject -> raw
                is JSONArray -> if (looksLikeBankArray(raw)) JSONObject().put("banks", raw)
                    else JSONObject().put("id", "bank_json_preview").put("name", "导入题库").put("questions", raw)
                else -> throw IllegalArgumentException("Backup JSON must be an object or array")
            }
            validateBackupFields(root, strings = listOf("kind", "app", "exportedBy", "activeBankId"),
                integers = listOf("version", "schemaVersion", "crossPlatformSchemaVersion"))
            listOf("version", "schemaVersion").forEach { key ->
                if (root.has(key) && !root.isNull(key)) require(root.getInt(key) in 1..4) { "Unsupported backup version" }
            }
            if (root.has("crossPlatformSchemaVersion")) require(root.getInt("crossPlatformSchemaVersion") == 1) {
                "Unsupported cross-platform schema"
            }
            require(!root.has("crossPlatform") || root.optJSONObject("crossPlatform") != null) { "Invalid canonical state" }
            val bankArray = if (root.has("questions")) {
                validateQuestionArray(root.getJSONArray("questions"))
                JSONArray().put(JSONObject().put("id", root.optString("id").ifBlank { "bank_json_preview" })
                    .put("name", root.optString("name", root.optString("bankName", root.optString("title", "导入题库"))))
                    .put("groupName", root.optString("groupName", root.optString("group", DEFAULT_BANK_GROUP_NAME)))
                    .put("questions", root.getJSONArray("questions")))
            } else optionalBackupArray(root, "banks")
            val canonical = root.optJSONObject("crossPlatform") ?: root
            require(root.has("banks") || root.has("questions") ||
                listOf("wrongBook", "favoriteQuestions", "studyRecords", "favorites", "records")
                    .any(canonical::has)) { "No recognized backup content" }
            val bankIds = mutableSetOf<String>()
            for (i in 0 until bankArray.length()) {
                val bank = bankArray.getJSONObject(i)
                validateBackupFields(bank, strings = listOf("id", "name", "groupName"))
                require(bank.opt("id") is String && bank.optString("id").isNotBlank() && bankIds.add(bank.getString("id"))) { "Missing/duplicate bank ID" }
                val questions = bank.getJSONArray("questions")
                validateQuestionArray(questions)
                require(bank.optString("id") != "demo-bank" &&
                    !(bank.optString("name") == "示例题库" && questions.length() == 0)) { "Legacy demo bank would be discarded on restart" }
            }
            val parsedBanks = parseBanksJson(bankArray.toString())
            require(parsedBanks.size == bankArray.length()) { "Bank parsing would discard content" }
            val state = if (root.optJSONObject("crossPlatform") == null && isWebBackupJson(root) &&
                (root.optJSONObject("wrongBook") != null || root.has("favorites") || root.has("records"))) {
                canonicalizeLegacyWebContent(root, parsedBanks)
            } else canonical
            require(!state.has("favorites") && !state.has("records")) { "Unsupported or conflicting noncanonical state" }
            val wrongArray = optionalBackupArray(state, "wrongBook")
            val favoriteArray = optionalBackupArray(state, "favoriteQuestions")
            val recordArray = optionalBackupArray(state, "studyRecords")
            val slashedArray = optionalBackupArray(state, "slashedQuestions")
            validateBackupEntries(wrongArray, favoriteArray, recordArray, slashedArray)
            val wrong = parseWrongBookJson(wrongArray.toString())
            val favorites = parseFavoriteQuestionsJson(favoriteArray.toString())
            val records = parseStudyRecordsJson(recordArray.toString())
            val slashed = parseSlashedQuestionsJson(slashedArray.toString())
            require(wrong.size == wrongArray.length() && favorites.size == favoriteArray.length() &&
                records.size == recordArray.length() && slashed.size == slashedArray.length()) { "State parsing would discard content" }
            val repairs = parsedBanks.map(::sanitizeBankWithQuestionIdRepair).associateBy { it.bank.id }
            fun resolve(reference: Question, bankId: String?): Question {
                val repair = repairs[bankId]
                if (repair != null && reference.id in repair.affectedLegacyIds) {
                    val candidates = repair.repairs.filter { it.original.id == reference.id &&
                        questionMigrationFingerprint(it.original) == questionMigrationFingerprint(reference) }
                    require(candidates.size == 1) { "Ambiguous repaired question reference" }
                    return reference.copy(id = candidates.single().repaired.id)
                }
                return if (reference.id.isBlank()) reference.copy(id = UUID.randomUUID().toString()) else reference
            }
            // Preserve embedded snapshots, even when their source bank no longer exists.
            val repairedWrong = wrong.map { it.copy(question = resolve(it.question, it.bankId)) }.map(::sanitizeWrongEntry)
            val repairedFavorites = favorites.map { it.copy(question = resolve(it.question, it.bankId)) }.map(::sanitizeFavoriteEntry)
            require(repairedFavorites.map { it.bankId + "#" + it.question.id }.distinct().size == favorites.size) {
                "Duplicate favorites would be discarded on restart"
            }
            require(records.map { it.id }.distinct().size == records.size) { "Duplicate record ID" }
            val repairedRecords = records.map { record -> record.copy(questionResults = record.questionResults.map { result ->
                result.copy(question = resolve(result.question, result.sourceBankId ?: record.bankId))
            }) }
            val repairedSlashed = slashed.map { entry ->
                val repair = repairs[entry.bankId]
                require(repair != null) { "Slashed question source bank missing" }
                if (entry.questionKey in repair.affectedLegacyIds) require(repair.repairs.count {
                    it.original.id == entry.questionKey
                } == 1) { "Ambiguous slashed question ID" }
                entry.copy(questionKey = resolveRepairedQuestionByLegacyId(entry.questionKey, repair)?.id ?: entry.questionKey)
            }
            val repairedBanks = parsedBanks.map { repairs.getValue(it.id).bank }
            require(sanitizeSlashedEntries(repairedSlashed, repairedBanks).size == slashed.size) { "Slashed state would be discarded" }
            val content = BackupContent(repairedBanks, repairedWrong, repairedFavorites, repairedRecords, repairedSlashed,
                root.optString("activeBankId").takeIf { it in bankIds } ?: repairedBanks.firstOrNull()?.id)
            val assets = entries.filterKeys { it.startsWith("assets/") }
            contentQuestions(content).forEach { validateBackupQuestionAssets(it, assets) }
            val sourceVersion = listOf("schemaVersion", "version").firstOrNull { root.has(it) && !root.isNull(it) }
                ?.let(root::getInt)
            return ValidatedBackup(content, assets, BackupContentPreview(
                bankCount = content.banks.size, questionCount = content.banks.sumOf { it.questions.size },
                wrongCount = content.wrong.size, favoriteCount = content.favorites.size, recordCount = content.records.size,
                sourceVersion = sourceVersion, sourceKind = root.optString("kind").ifBlank { "unversioned_content" },
                exportedBy = root.optString("exportedBy").ifBlank { null },
                exportedAt = parseBackupTimeMillis(root.opt("exportedAt")), assetCount = assets.size,
                slashedCount = content.slashed.size
            ))
        } catch (failure: Exception) {
            if (failure is IllegalArgumentException) throw failure
            throw IllegalArgumentException("Backup validation failed: ${failure.message}", failure)
        }
    }

    private fun optionalBackupArray(root: JSONObject, key: String): JSONArray {
        if (!root.has(key)) return JSONArray()
        return root.optJSONArray(key) ?: throw IllegalArgumentException("$key must be an array")
    }

    private fun validateBackupFields(
        root: JSONObject,
        strings: List<String> = emptyList(),
        integers: List<String> = emptyList(),
        numbers: List<String> = emptyList(),
        booleans: List<String> = emptyList(),
        stringArrays: List<String> = emptyList()
    ) {
        strings.forEach { key ->
            require(!root.has(key) || root.isNull(key) || root.get(key) is String) { "$key must be a string" }
        }
        (integers + numbers).forEach { key ->
            if (root.has(key) && !root.isNull(key)) {
                val value = root.get(key)
                require(value is Number && value.toDouble().isFinite()) { "$key must be a finite number" }
                if (key in integers) {
                    require(value is Int || value is Long) { "$key must be an integer" }
                    val intKeys = listOf("version", "schemaVersion", "crossPlatformSchemaVersion", "order", "width", "height",
                        "total", "correct", "wrongCount", "rightCount", "reviewRightCount", "streakCorrectCount", "reviewLevel",
                        "durationSeconds", "duration")
                    if (key in intKeys) require(value.toLong() in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "$key exceeds integer range" }
                }
            }
        }
        booleans.forEach { key ->
            require(!root.has(key) || root.isNull(key) || root.get(key) is Boolean) { "$key must be boolean" }
        }
        stringArrays.forEach { key ->
            if (root.has(key)) {
                val array = root.getJSONArray(key)
                for (i in 0 until array.length()) require(array.get(i) is String) { "$key must contain only strings" }
            }
        }
    }

    private fun validateQuestionArray(array: JSONArray) {
        for (i in 0 until array.length()) validateBackupQuestion(array.getJSONObject(i))
        require(parseQuestionsArray(array).size == array.length()) { "Question parsing would discard content" }
    }

    private fun validateBackupQuestion(question: JSONObject) {
        validateBackupFields(question,
            strings = listOf("id", "number", "type", "question", "analysis", "category", "group", "volume", "subject", "grade",
                "difficulty", "source", "sourceFileId", "reviewStatus"),
            integers = listOf("version"), numbers = listOf("score", "aiConfidence"),
            stringArrays = listOf("knowledgePoints", "tags", "warnings"))
        require(!question.has("question") || question.opt("question") is String) { "Invalid question text" }
        if (question.has("type")) {
            val type = question.optString("type").trim().lowercase(Locale.ROOT).replace("-", "_").replace(" ", "_")
            require(type in listOf("", "single", "single_choice", "singlechoice", "choice", "radio", "multiple",
                "multiple_choice", "multiplechoice", "multi", "checkbox", "judge", "judgement", "judgment", "true_false",
                "truefalse", "boolean", "cloze", "cloze_test", "clozetest", "blank", "fill_blank", "fillblank", "fill_in_blank", "short", "subjective", "essay", "qa", "question_answer")) {
                "Unknown question type would fall back to single choice"
            }
        }
        val options = question.opt("options")
        if (question.has("options")) {
            require(options is JSONArray || options is JSONObject) { "Invalid question options" }
            fun option(value: Any) {
                require(value is String && value.isNotBlank() || value is JSONObject) { "Invalid option" }
                if (value is JSONObject) {
                    validateBackupFields(value, strings = listOf("key", "text", "value", "content", "label"))
                    require(listOf("text", "value", "content", "label").any { value.optString(it).isNotBlank() }) { "Empty option would be lost" }
                }
            }
            if (options is JSONArray) for (i in 0 until options.length()) option(options.get(i))
            if (options is JSONObject) options.keys().forEach { key -> require(key.isNotBlank()); option(options.get(key)) }
        }
        listOf("answer", "answers", "correctAnswer", "correctAnswers").forEach { key ->
            if (question.has(key)) {
                val value = question.get(key)
                require(value is String || value is JSONArray) { "Invalid answer" }
                if (value is JSONArray) for (i in 0 until value.length()) require(value.get(i) is String) { "Invalid answer element" }
            }
        }
        if (question.has("clozeItems")) {
            require(parseQuestionType(question.optString("type")) == QuestionType.CLOZE) { "Cloze items on non-cloze question" }
            val items = question.getJSONArray("clozeItems")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                validateBackupFields(item, strings = listOf("answer", "analysis"), integers = listOf("number"))
                require(item.getInt("number") > 0) { "Invalid cloze number" }
                val opts = item.getJSONArray("options")
                require(opts.length() >= 2) { "Incomplete cloze options" }
                for (j in 0 until opts.length()) {
                    val option = opts.getJSONObject(j)
                    validateBackupFields(option, strings = listOf("key", "text"))
                    require(option.optString("key").isNotBlank()) { "Invalid cloze option key" }
                }
            }
        }
        // Handwriting is optional metadata. Corrupt/oversized ink must never make the entire
        // bank restore fail: parseQuestion filters it and records an import warning.
        if (question.has("blankAnswers")) {
            val blanks = question.getJSONArray("blankAnswers")
            require(blanks.length() == 0 || parseQuestionType(question.optString("type")) == QuestionType.BLANK) {
                "Structured blank answers on non-blank question would be lost"
            }
            for (i in 0 until blanks.length()) {
                val value = blanks.get(i)
                require(value is String || value is JSONArray) { "Invalid structured blank answer" }
                if (value is JSONArray) {
                    for (j in 0 until value.length()) require(value.get(j) is String) { "Invalid blank answer element" }
                    require((0 until value.length()).map { value.getString(it).trim() }.filter { it.isNotBlank() }
                        .distinct().size <= 3) { "Blank answer alternatives would be truncated" }
                }
            }
        }
        val images = optionalBackupArray(question, "images")
        for (i in 0 until images.length()) {
            val image = images.getJSONObject(i)
            validateBackupFields(image, strings = listOf("id", "localPath", "dataUrl", "dataUri", "src", "url", "sourceName", "name", "alt"),
                integers = listOf("order", "width", "height", "sizeBytes"))
            require(listOf("localPath", "dataUrl", "dataUri", "src", "url").any { image.optString(it).isNotBlank() }) { "Image path missing" }
        }
        val parsed = parseQuestion(question)
        require(parsed.images.size == images.length()) { "Image parsing would discard content" }
        require(parsed.question.isNotBlank() || parsed.images.isNotEmpty()) { "Empty question snapshot" }
        if (options is JSONArray) require(parsed.options.size == options.length()) { "Option parsing would discard content" }
        if (options is JSONObject) require(parsed.options.size == options.length()) { "Option parsing would discard content" }
    }

    private fun validateBackupEntries(wrong: JSONArray, favorites: JSONArray, records: JSONArray, slashed: JSONArray) {
        for (i in 0 until wrong.length()) {
            val entry = wrong.getJSONObject(i)
            validateBackupFields(entry, strings = listOf("bankId", "bankName", "source", "status"),
                integers = listOf("timestamp", "wrongCount", "rightCount", "reviewRightCount", "streakCorrectCount", "lastWrongAt",
                    "lastCorrectAt", "lastReviewedAt", "nextReviewAt", "reviewLevel"), stringArrays = listOf("lastAnswer"))
            require(entry.opt("bankId") is String && entry.optString("bankId").isNotBlank()) { "Wrong question bank ID missing" }
            listOf("wrongCount", "rightCount", "reviewRightCount", "streakCorrectCount").forEach { key ->
                require(!entry.has(key) || entry.getInt(key) >= 0) { "Negative wrong/review counter" }
            }
            require(!entry.has("reviewLevel") || entry.getInt("reviewLevel") in 0..5) { "Review level would be clamped" }
            require(!entry.has("status") || WrongStatus.values().any { it.label == entry.optString("status") }) { "Unknown wrong question status" }
            validateBackupQuestion(entry.getJSONObject("question"))
        }
        for (i in 0 until favorites.length()) {
            val entry = favorites.getJSONObject(i)
            validateBackupFields(entry, strings = listOf("bankId", "bankName"), integers = listOf("favoritedAt"))
            require(entry.opt("bankId") is String && entry.optString("bankId").isNotBlank()) { "Favorite bank ID missing" }
            validateBackupQuestion(entry.getJSONObject("question"))
        }
        for (i in 0 until records.length()) {
            val record = records.getJSONObject(i)
            validateBackupFields(record, strings = listOf("id", "bankId", "bankName", "source", "title", "scopeType", "scopeName"),
                integers = listOf("total", "correct", "timestamp", "durationSeconds", "startedAt"),
                numbers = listOf("earnedScore", "totalScore"), booleans = listOf("autoSubmitted"))
            require(record.opt("id") is String && record.optString("id").isNotBlank()) { "Record ID missing" }
            require(record.optInt("total") >= 0 && record.optInt("correct") in 0..record.optInt("total")) { "Invalid record counts" }
            val results = optionalBackupArray(record, "questionResults")
            for (j in 0 until results.length()) {
                val result = results.getJSONObject(j)
                validateBackupFields(result, strings = listOf("answerText", "sourceBankId", "sourceBankName"),
                    numbers = listOf("earnedScore", "maxScore"), booleans = listOf("correct", "autoScored"),
                    stringArrays = listOf("userAnswer", "userBlankAnswers"))
                validateBackupQuestion(result.getJSONObject("question"))
            }
            require(parseStudyQuestionResults(results).size == results.length()) { "Record detail parsing would discard content" }
        }
        for (i in 0 until slashed.length()) {
            val entry = slashed.getJSONObject(i)
            validateBackupFields(entry, strings = listOf("bankId", "questionKey"), integers = listOf("slashedAt"))
            require(entry.optString("bankId").isNotBlank() && entry.optString("questionKey").isNotBlank()) { "Invalid slashed reference" }
        }
    }

    private fun canonicalizeLegacyWebContent(root: JSONObject, importedBanks: List<QuizBank>): JSONObject {
        require(!root.has("favoriteQuestions") && !root.has("studyRecords")) { "Conflicting legacy/canonical content" }
        val result = JSONObject()
        fun bankQuestion(bankId: String, questionId: String): Question {
            val candidates = importedBanks.firstOrNull { it.id == bankId }?.questions?.filter { it.id == questionId }.orEmpty()
            require(candidates.size == 1) { "Legacy state references missing/ambiguous question" }
            return candidates.single()
        }
        val wrong = JSONArray()
        if (root.has("wrongBook")) {
            val source = root.getJSONObject("wrongBook")
            source.keys().forEach { bankId ->
                val entries = source.getJSONArray(bankId)
                for (i in 0 until entries.length()) {
                    val entry = entries.getJSONObject(i)
                    validateBackupFields(entry, strings = listOf("id", "status"),
                        integers = listOf("wrongCount", "rightCount", "reviewRightCount", "streakCorrectCount", "reviewLevel"))
                    val question = bankQuestion(bankId, entry.getString("id"))
                    val now = System.currentTimeMillis()
                    val time = if (entry.has("lastWrongAt")) requireBackupTime(entry.get("lastWrongAt")) else now
                    val item = JSONObject(entry.toString()).put("bankId", bankId)
                        .put("bankName", importedBanks.first { it.id == bankId }.name)
                        .put("question", questionToJson(question)).put("lastAnswer", JSONArray())
                        .put("source", "web-backup").put("timestamp", time).put("lastWrongAt", time)
                    listOf("lastCorrectAt", "lastReviewedAt", "nextReviewAt").forEach { key ->
                        if (entry.has(key) && !entry.isNull(key)) item.put(key, requireBackupTime(entry.get(key)))
                    }
                    wrong.put(item)
                }
            }
        }
        val favorites = JSONArray()
        if (root.has("favorites")) {
            val source = root.getJSONObject("favorites")
            source.keys().forEach { bankId ->
                val ids = source.getJSONArray(bankId)
                for (i in 0 until ids.length()) {
                    require(ids.get(i) is String) { "Legacy favorite ID must be a string" }
                    val question = bankQuestion(bankId, ids.getString(i))
                    favorites.put(JSONObject().put("bankId", bankId)
                        .put("bankName", importedBanks.first { it.id == bankId }.name)
                        .put("question", questionToJson(question)).put("favoritedAt", System.currentTimeMillis()))
                }
            }
        }
        val records = JSONArray()
        val sourceRecords = optionalBackupArray(root, "records")
        for (i in 0 until sourceRecords.length()) {
            val record = sourceRecords.getJSONObject(i)
            validateBackupFields(record, strings = listOf("id", "bankId", "bankName", "mode", "scopeType", "scopeName"),
                integers = listOf("total", "correct", "duration"), numbers = listOf("score", "totalScore"),
                booleans = listOf("autoSubmitted"))
            val bankId = record.optString("bankId").ifBlank { null }
            val details = optionalBackupArray(record, "details")
            val results = JSONArray()
            for (j in 0 until details.length()) {
                val detail = details.getJSONObject(j)
                validateBackupFields(detail, strings = listOf("questionId", "type", "category", "sourceBankId", "sourceBankName"),
                    numbers = listOf("score", "fullScore"), booleans = listOf("correct"),
                    stringArrays = listOf("chosen", "userBlankAnswers"))
                val sourceBankId = detail.optString("sourceBankId").ifBlank { bankId }
                val nested = detail.optJSONObject("question")
                val question = when {
                    nested != null -> { validateBackupQuestion(nested); parseQuestion(nested) }
                    importedBanks.any { it.id == bankId && it.questions.any { q -> q.id == detail.optString("questionId") } } ->
                        bankQuestion(bankId.orEmpty(), detail.optString("questionId"))
                    else -> {
                        require(detail.opt("question") is String && detail.getString("question").isNotBlank()) { "Legacy record detail has no usable question" }
                        val snapshot = JSONObject(detail.toString()).put("id", detail.optString("questionId").ifBlank { "record_question_${i}_$j" })
                        validateBackupQuestion(snapshot)
                        parseQuestion(snapshot)
                    }
                }
                val answers = detail.optJSONArray("answer") ?: JSONArray(question.answer)
                for (a in 0 until answers.length()) require(answers.get(a) is String) { "Legacy record answer invalid" }
                results.put(JSONObject().put("question", questionToJson(question))
                    .put("userAnswer", detail.optJSONArray("chosen") ?: JSONArray())
                    .put("userBlankAnswers", detail.optJSONArray("userBlankAnswers") ?: JSONArray())
                    .put("correct", detail.optBoolean("correct"))
                    .put("answerText", if (MultiBlankSupport.hasStructuredAnswers(question))
                        MultiBlankSupport.expectedAnswerText(question.blankAnswers) else
                        (0 until answers.length()).joinToString(" / ") { answers.getString(it) })
                    .put("earnedScore", detail.opt("score")).put("maxScore", detail.opt("fullScore"))
                    .put("autoScored", true).put("sourceBankId", sourceBankId)
                    .put("sourceBankName", detail.optString("sourceBankName")))
            }
            val timestamp = when {
                record.has("timestamp") -> requireBackupTime(record.get("timestamp"))
                record.has("date") -> requireBackupTime(record.get("date"))
                else -> System.currentTimeMillis()
            }
            records.put(JSONObject().put("id", record.optString("id").ifBlank { "record_web_$i" })
                .put("bankId", bankId).put("bankName", record.optString("bankName"))
                .put("source", "web").put("title", record.optString("mode", "练习"))
                .put("total", record.optInt("total", results.length())).put("correct", record.optInt("correct"))
                .put("timestamp", timestamp).put("durationSeconds", record.opt("duration"))
                .put("autoSubmitted", record.optBoolean("autoSubmitted"))
                .put("startedAt", if (record.has("startedAt") && !record.isNull("startedAt")) requireBackupTime(record.get("startedAt")) else null)
                .put("earnedScore", record.opt("score")).put("totalScore", record.opt("totalScore"))
                .put("scopeType", record.opt("scopeType")).put("scopeName", record.opt("scopeName"))
                .put("questionResults", results))
        }
        return result.put("wrongBook", wrong).put("favoriteQuestions", favorites).put("studyRecords", records)
            .put("slashedQuestions", optionalBackupArray(root, "slashedQuestions"))
    }

    private fun requireBackupTime(value: Any): Long = parseBackupTimeMillis(value)
        ?: throw IllegalArgumentException("Invalid backup timestamp")

    private fun contentQuestions(content: BackupContent): List<Question> = buildList {
        content.banks.forEach { addAll(it.questions) }
        content.wrong.forEach { add(it.question) }
        content.favorites.forEach { add(it.question) }
        content.records.forEach { record -> record.questionResults.forEach { add(it.question) } }
    }

    private fun validateBackupQuestionAssets(question: Question, assets: Map<String, ByteArray>) {
        question.images.forEach { image ->
            val path = image.localPath.trim()
            when {
                path.startsWith("data:image/", ignoreCase = true) -> backupDataImage(path)
                path.startsWith("assets/") -> require(SafeZipReader.isSafeEntryName(path) && assets[path]?.isNotEmpty() == true) { "Referenced ZIP asset missing/unsafe" }
                else -> require(isRemoteBackupImage(path)) { "Backup image is not self-contained; export an asset ZIP instead" }
            }
        }
        val embedded = embeddedDataImageRegex.findAll(displayQuestionText(question)).toList()
        require(Regex("data:image/", RegexOption.IGNORE_CASE).findAll(displayQuestionText(question)).count() == embedded.size) { "Invalid/unsupported embedded data image" }
        embedded.forEach { backupDataImage(it.groupValues[2]) }
        (listOf(displayQuestionText(question), question.analysis) + question.options.map { it.text }).forEach { text ->
            backupMarkdownImageRegex.findAll(text).forEach { match ->
                val path = match.groupValues[1]
                when {
                    path.startsWith("assets/") -> throw IllegalArgumentException("Local inline images must use the standard structured images field")
                    path.startsWith("data:image/", ignoreCase = true) -> backupDataImage(path)
                    else -> require(isRemoteBackupImage(path)) { "Inline backup image is not self-contained" }
                }
            }
        }
    }

    private val backupMarkdownImageRegex = Regex("""!\[[^\]]*\]\(\s*([^\s)]+)[^)]*\)""")

    private fun backupDataImage(uri: String): ParsedDataImage {
        val data = parseDataImageUri(uri) ?: throw IllegalArgumentException("Invalid data image")
        val raw = uri.substringAfter(',').replace(Regex("\\s+"), "")
        require(raw.matches(Regex("[A-Za-z0-9+/]+={0,2}")) &&
            ('=' !in raw || raw.length % 4 == 0) && data.bytes.size <= BACKUP_ENTRY_LIMIT &&
            Base64.encodeToString(data.bytes, Base64.NO_WRAP).trimEnd('=') == raw.trimEnd('=')) { "Invalid base64 image encoding" }
        return data
    }

    private fun isRemoteBackupImage(path: String): Boolean = runCatching {
        val uri = java.net.URI(path)
        uri.scheme?.lowercase(Locale.ROOT) in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)

    private fun materializeBackupContent(backup: ValidatedBackup, assetDir: File): BackupContent {
        val installedImages = mutableMapOf<String, String>()
        var installedBytes = 0L
        fun save(key: String, bytes: ByteArray, extension: String): String = installedImages.getOrPut(key) {
            installedBytes += bytes.size
            check(bytes.isNotEmpty() && bytes.size <= BACKUP_ENTRY_LIMIT && installedBytes <= BACKUP_TOTAL_LIMIT) { "Restored asset size limit exceeded" }
            check(assetDir.isDirectory || assetDir.mkdirs()) { "Cannot create restore assets" }
            val file = File(assetDir, "${UUID.randomUUID()}.$extension")
            writeSyncedFile(file, bytes)
            check(file.readBytes().contentEquals(bytes)) { "Restored asset verification failed" }
            file.absolutePath
        }
        fun install(question: Question): Question {
            val images = question.images.map { image ->
                val path = image.localPath.trim()
                val installed = when {
                    path.startsWith("assets/") -> {
                        val extension = File(path).extension.replace(Regex("[^A-Za-z0-9]"), "").take(12).ifBlank { "bin" }
                        save(path, backup.assets.getValue(path), extension)
                    }
                    path.startsWith("data:image/", ignoreCase = true) -> {
                        val data = parseDataImageUri(path) ?: error("Validated data image became invalid")
                        save(path, data.bytes, data.extension)
                    }
                    else -> path
                }
                if (installed == path) image else image.copy(localPath = installed, sizeBytes = File(installed).length())
            }
            val withImages = question.copy(images = images)
            if (!displayQuestionText(question).contains("data:image/", ignoreCase = true)) return withImages
            // Reuse the existing embedded-image transformation, but reject its silent failure paths.
            val directory = File(assetDir, "embedded_${UUID.randomUUID()}")
            check(directory.mkdirs()) { "Cannot create embedded image assets" }
            val matches = embeddedDataImageRegex.findAll(displayQuestionText(question)).toList()
            val converted = convertEmbeddedDataImages(withImages, directory)
            val added = converted.images.drop(images.size)
            check(added.size == matches.size && !converted.question.contains("data:image/", ignoreCase = true)) { "Embedded image conversion would lose data" }
            added.zip(matches).forEach { (image, match) ->
                val expected = parseDataImageUri(match.groupValues[2]) ?: error("Invalid embedded data image")
                val file = File(image.localPath)
                check(file.isFile && file.readBytes().contentEquals(expected.bytes)) { "Embedded asset conversion failed" }
                FileOutputStream(file, true).use { it.fd.sync() }
                installedBytes += expected.bytes.size
                check(installedBytes <= BACKUP_TOTAL_LIMIT) { "Restored asset size limit exceeded" }
            }
            return converted
        }
        val content = backup.content
        return content.copy(
            banks = content.banks.map { it.copy(questions = it.questions.map(::install)) },
            wrong = content.wrong.map { it.copy(question = install(it.question)) },
            favorites = content.favorites.map { it.copy(question = install(it.question)) },
            records = content.records.map { record -> record.copy(questionResults = record.questionResults.map {
                it.copy(question = install(it.question))
            }) }
        )
    }

    fun importBackupJson(context: Context, rawText: String): String {
        return importBackupBytes(
            context = context,
            fileName = "backup.json",
            bytes = rawText.toByteArray(Charsets.UTF_8)
        )
    }

    fun importBackupBytes(context: Context, fileName: String, bytes: ByteArray): String {
        appContext = context.applicationContext
        if (bytes.isEmpty()) return "导入失败：文件内容为空。"
        val lowerName = fileName.lowercase()
        return if (lowerName.endsWith(".zip") || looksLikeZip(bytes)) {
            importBackupZip(context, bytes)
        } else {
            importBackupJsonInternal(context, bytes.toString(Charsets.UTF_8), emptyMap())
        }
    }

    fun parseImportJsonBank(rawText: String): QuizBank? {
        return parseImportJsonPreview(rawText)?.banks?.singleOrNull()
    }

    fun parseImportJsonPreview(rawText: String): JsonImportPreview? {
        return runCatching { parseStandaloneJsonPreview(rawText) }.getOrNull()
    }

    private fun parseStandaloneJsonPreview(rawText: String): JsonImportPreview? {
        val text = rawText.trim()
        if (text.isBlank()) return null

        return if (text.startsWith("[")) {
            val array = JSONArray(text)
            if (looksLikeBankArray(array)) {
                val parsedBanks = parseBanksJson(array.toString())
                if (parsedBanks.isEmpty()) return null
                JsonImportPreview(
                    banks = parsedBanks,
                    kind = "multi_bank_array",
                    message = "检测到多题库 JSON：共 ${parsedBanks.size} 个题库，将只导入题库内容。"
                )
            } else {
                val bank = parseStandaloneQuestionArrayBank(array) ?: return null
                JsonImportPreview(
                    banks = listOf(bank),
                    kind = "question_array",
                    message = "检测到题目数组 JSON：共 ${bank.questions.size} 题，将导入为一个新题库。"
                )
            }
        } else {
            val root = JSONObject(text)
            val banksArray = root.optJSONArray("banks")
            val standaloneBank = parseStandaloneBankJsonObject(root)
            when {
                standaloneBank != null -> JsonImportPreview(
                    banks = listOf(standaloneBank),
                    kind = "single_bank",
                    message = "检测到 JSON 单题库：${standaloneBank.name}，共 ${standaloneBank.questions.size} 题。"
                )
                banksArray != null -> {
                    val parsedBanks = parseBanksJson(banksArray.toString())
                    if (parsedBanks.isEmpty()) return null
                    val webBackup = isWebBackupJson(root)
                    JsonImportPreview(
                        banks = parsedBanks,
                        kind = if (webBackup) "web_backup" else "multi_bank_backup",
                        message = if (webBackup) {
                            "检测到 Web 备份包：共 ${parsedBanks.size} 个题库；将同步可映射的错题本、收藏夹和学习记录，平台专用设置不会跨端覆盖。"
                        } else {
                            "检测到多题库 JSON：共 ${parsedBanks.size} 个题库，将只导入题库内容。"
                        }
                    )
                }
                else -> null
            }
        }
    }

    private fun parseStandaloneJsonBanks(rawText: String): List<QuizBank> {
        return parseStandaloneJsonPreview(rawText)?.banks.orEmpty()
    }

    private fun looksLikeBankArray(array: JSONArray): Boolean {
        if (array.length() == 0) return false
        val firstObject = array.optJSONObject(0) ?: return false
        return firstObject.optJSONArray("questions") != null
    }

    private fun isWebBackupJson(root: JSONObject): Boolean {
        if (!root.has("banks")) return false
        val kind = root.optString("kind")
        if (kind.startsWith("shiroha_quiz_web") || root.has("crossPlatform")) return true
        if (kind.startsWith("shiroha_quiz")) return false
        return root.optString("app").equals("Shiroha Quiz", ignoreCase = true) ||
            root.has("schemaVersion") ||
            root.has("exportType") ||
            root.has("settings") ||
            root.has("favorites") ||
            root.has("records")
    }

    private fun parseStandaloneQuestionArrayBank(array: JSONArray): QuizBank? {
        val questions = parseQuestionsArray(array)
        if (questions.isEmpty()) return null
        return sanitizeBank(
            QuizBank(
                id = "bank_json_${System.currentTimeMillis()}",
                name = "导入题库",
                groupName = DEFAULT_BANK_GROUP_NAME,
                questions = questions
            )
        )
    }

    private fun parseStandaloneBankJsonObject(root: JSONObject): QuizBank? {
        val questionsArray = root.optJSONArray("questions") ?: return null
        val questions = parseQuestionsArray(questionsArray)
        if (questions.isEmpty()) return null

        val rawName = listOf(
            root.optString("name"),
            root.optString("bankName"),
            root.optString("title")
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        val rawGroupName = listOf(
            root.optString("groupName"),
            root.optString("group"),
            root.optString("category")
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        return sanitizeBank(
            QuizBank(
                id = root.optString("id").ifBlank { "bank_json_${System.currentTimeMillis()}" },
                name = rawName.ifBlank { "导入题库" },
                groupName = rawGroupName.ifBlank { DEFAULT_BANK_GROUP_NAME },
                questions = questions
            )
        )
    }

    private data class BackupAsset(
        val backupPath: String,
        val file: File
    )

    /** 计算字节的 SHA-256（十六进制小写），仅用于备份清单校验。 */
    private fun fileSha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        digest.forEach { b -> sb.append(String.format("%02x", b)) }
        return sb.toString()
    }

    /**
     * 备份完整性预检：包内带 backup-files-manifest.json 时逐条校验 size 与 sha256。
     * 返回 null 表示通过；返回字符串即失败原因（调用方直接回给用户，不做任何恢复动作）。
     * 旧备份没有清单时返回 null，保持宽松兼容。
     */
    private fun verifyBackupManifest(bytes: ByteArray): String? {
        var manifestText: String? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && entry.name == "backup-files-manifest.json") {
                    manifestText = zip.readBytes().toString(Charsets.UTF_8)
                }
                zip.closeEntry()
            }
        }
        val text = manifestText ?: return null
        val files = runCatching { JSONObject(text).optJSONArray("files") }.getOrNull() ?: return null
        val expected = HashMap<String, Pair<Long, String>>()
        for (i in 0 until files.length()) {
            val o = files.optJSONObject(i) ?: continue
            val path = o.optString("path", "")
            if (path.isEmpty()) continue
            expected[path] = o.optLong("size", -1L) to o.optString("sha256", "")
        }
        if (expected.isEmpty()) return null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val exp = expected[entry.name]
                if (!entry.isDirectory && exp != null) {
                    val data = zip.readBytes()
                    if (data.size.toLong() != exp.first) {
                        return "恢复失败：备份文件 ${entry.name} 大小不符（期望 ${exp.first}，实际 ${data.size}）"
                    }
                    if (exp.second.isNotEmpty() && fileSha256(data) != exp.second) {
                        return "恢复失败：备份文件 ${entry.name} 校验不通过（sha256 不符）"
                    }
                }
                zip.closeEntry()
            }
        }
        return null
    }

    private fun buildBackupZip(
        kind: String,
        selectedBanks: List<QuizBank>,
        includeWrongBook: Boolean,
        includeSlashedQuestions: Boolean,
        includeFavorites: Boolean,
        includeStudyRecords: Boolean
    ): ByteArray {
        val assetMapping = mutableMapOf<String, BackupAsset>()
        val root = buildBackupJson(
            kind = kind,
            selectedBanks = selectedBanks,
            includeWrongBook = includeWrongBook,
            includeSlashedQuestions = includeSlashedQuestions,
            includeFavorites = includeFavorites,
            includeStudyRecords = includeStudyRecords,
            assetMapping = assetMapping
        )
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("backup.json"))
            zip.write(root.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            assetMapping.values
                .distinctBy { it.backupPath }
                .forEach { asset ->
                    if (asset.file.exists() && asset.file.isFile) {
                        zip.putNextEntry(ZipEntry(asset.backupPath))
                        asset.file.inputStream().use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                    }
                }

            // Include record-events directory (作答事件层，确保换机/恢复不丢失)
            val recordEventsRoot = appContext?.filesDir
            val recordDir = recordEventsRoot?.let { File(it, "record-events") }
            if (recordDir != null && recordDir.exists() && recordDir.isDirectory) {
                val allowedNames = mutableSetOf<String>()
                // 预先读出合法文件名（SafeZipReader.isSafeEntryName 的过滤规则）
                val whitelist = listOf(
                    "events.jsonl",
                    "tombstones.txt",
                    "record-epoch.txt",
                    "legacy-migrated.marker"
                )
                val shardFiles = recordDir.listFiles()?.filter { it.isFile }?.filter { file ->
                    val name = file.name
                    // filename 不含 /，不含 ..，通过 isSafeEntryName 检查
                    !name.contains('/') && !name.startsWith("/") && SafeZipReader.isSafeEntryName(name)
                }?.map { it.name } ?: emptyList()
                // 把预设白名单加进去（只要文件存在才加）
                whitelist.forEach { name ->
                    val f = File(recordDir, name)
                    if (f.exists() && f.isFile) allowedNames.add(name)
                }
                // 以及目录下的分片/加密文件（名字合法）
                shardFiles.forEach { name ->
                    val f = File(recordDir, name)
                    if (f.exists() && f.isFile) allowedNames.add(name)
                }
                // 写入 zip，同时记录 size/sha256，供清单与自检使用
                val manifestEntries = ArrayList<JSONObject>()
                var writtenCount = 0
                allowedNames.sorted().forEach { name ->
                    val file = File(recordDir, name)
                    if (!file.isFile) return@forEach
                    val raw = file.readBytes()
                    val entryName = "record-events/$name"
                    zip.putNextEntry(ZipEntry(entryName))
                    zip.write(raw)
                    zip.closeEntry()
                    writtenCount++
                    manifestEntries.add(JSONObject().apply {
                        put("path", entryName)
                        put("size", raw.size.toLong())
                        put("sha256", fileSha256(raw))
                    })
                }
                // 自检：清单里要求的文件必须全部写进 zip，否则绝不返回不完整的包
                check(writtenCount == allowedNames.size) {
                    "备份自检失败：应打包 ${allowedNames.size} 个文件，实际写入 $writtenCount 个"
                }
                val filesManifest = JSONObject().apply {
                    put("version", 1)
                    put("createdAt", System.currentTimeMillis().toString())
                    put("files", org.json.JSONArray().also { arr -> manifestEntries.forEach { entry -> arr.put(entry) } })
                }
                zip.putNextEntry(ZipEntry("backup-files-manifest.json"))
                zip.write(filesManifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun buildBackupJson(
        kind: String,
        selectedBanks: List<QuizBank>,
        includeWrongBook: Boolean,
        includeSlashedQuestions: Boolean,
        includeFavorites: Boolean,
        includeStudyRecords: Boolean,
        assetMapping: MutableMap<String, BackupAsset>?
    ): JSONObject {
        val root = JSONObject()
        root.put("app", "Shiroha Quiz")
        root.put("kind", kind)
        root.put("version", 4)
        root.put("schemaVersion", 4)
        root.put("crossPlatformSchemaVersion", 1)
        root.put("exportedBy", "native")
        root.put("exportedAt", System.currentTimeMillis())
        root.put("activeBankId", activeBankId)
        root.put("banks", JSONArray(banksToJson(selectedBanks, assetMapping)))
        if (includeWrongBook) root.put("wrongBook", JSONArray(wrongBookToJson(wrongBook, assetMapping)))
        if (includeSlashedQuestions) root.put("slashedQuestions", JSONArray(slashedQuestionsToJson(slashedQuestions)))
        if (includeFavorites) root.put("favoriteQuestions", JSONArray(favoriteQuestionsToJson(favoriteQuestions, assetMapping)))
        if (includeStudyRecords) root.put("studyRecords", JSONArray(studyRecordsToJson(studyRecords, assetMapping)))
        return root
    }

    private fun importBackupZip(context: Context, bytes: ByteArray): String {
        val entries = mutableMapOf<String, ByteArray>()
        var totalSize = 0L
        val maxEntrySize = 20L * 1024 * 1024
        val maxTotalSize = 100L * 1024 * 1024
        val maxEntries = 1000
        runCatching {
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (entries.size >= maxEntries) {
                        throw IllegalArgumentException("ZIP entry count exceeded.")
                    }
                    val name = SafeZipReader.normalizeEntryName(entry.name)
                    val data = SafeZipReader.readEntryBytes(
                        zip = zip,
                        entry = entry,
                        maxSize = if (name.endsWith(".json", ignoreCase = true)) BACKUP_JSON_LIMIT.toLong() else maxEntrySize,
                        maxTotalRemaining = maxTotalSize - totalSize
                    )
                    totalSize += data.size
                    entries[name] = data
                    zip.closeEntry()
                }
            }
        }.getOrElse { return "导入失败：ZIP 备份无法读取。" }

        val jsonBytes = entries["backup.json"]
            ?: entries.entries.firstOrNull { it.key.endsWith(".json", ignoreCase = true) }?.value
            ?: return "导入失败：ZIP 备份中没有 backup.json。"
        val assetEntries = entries.filterKeys { it.startsWith("assets/") }
        return importBackupJsonInternal(context, jsonBytes.toString(Charsets.UTF_8), assetEntries)
    }

    private fun parseBackupTimeMillis(value: Any?, fallback: Long? = null): Long? {
        if (value == null || value == JSONObject.NULL) return fallback
        if (value is Number) return value.toLong().takeIf { it > 0 } ?: fallback
        val raw = value.toString().trim()
        if (raw.isBlank()) return fallback
        raw.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        patterns.forEach { pattern ->
            val parsed = runCatching {
                java.text.SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return fallback
    }

    /**
     * IMPORT_COPY 的入库策略：**同名同组就地覆盖，不同名才新增**。
     *
     * 为什么必须这样：题库 id 是 `bank_<毫秒时间戳>`，A 机备份导到 B 机会多出一份同名库，
     * 多设备来回拉几次就堆一地重复库。同理，覆盖时**必须保留本地 id**——wrongBook /
     * favorites / studyRecords / 顺序进度全都按 bankId 关联，换成备份里的 id 会让它们全部失联。
     * 名字相同但分组不同 → 视为不同题库，照常新增（不做跨分组误并）。
     *
     * 返回 (备份内的 bankId → 本地 bankId, 新增的库, 被覆盖的库)。
     */
    /** 同步落库：按身份键（groupName|name）就地覆盖并**保留本地 bankId**，否则新增；不改 activeBankId。 */
    fun applySyncedBank(
        context: Context,
        groupName: String,
        name: String,
        bookName: String = "",
        questions: List<com.yiqiu.shirohaquiz.importer.model.Question>
    ): Boolean {
        appContext = context.applicationContext
        val cleanGroupName = normalizeBankGroupName(groupName)
        val cleanName = name.trim().ifBlank { return false }
        val existing = banks.firstOrNull {
            normalizeBankGroupName(it.groupName) == cleanGroupName && it.name == cleanName
        }
        return if (existing != null) {
            val index = banks.indexOfFirst { it.id == existing.id }
            if (index < 0) return false
            banks[index] = existing.copy(questions = questions, bookName = bookName.ifBlank { existing.bookName })
            markBankDirty(existing.id)
            markContentDirty(KEY_BANKS)
            persist()
            true
        } else {
            val created = sanitizeBank(
                QuizBank(
                    id = "bank_${System.currentTimeMillis()}_sync",
                    name = uniqueBankNameInGroup(cleanName, cleanGroupName),
                    questions = questions,
                    groupName = cleanGroupName,
                    bookName = bookName
                )
            )
            banks += created
            markBankDirty(created.id)
            markContentDirty(KEY_BANKS)
            persist()
            true
        }
    }

    internal fun applyImportedBankMerge(
        importedBanks: List<QuizBank>,
        now: Long
    ): Triple<Map<String, String>, List<QuizBank>, List<QuizBank>> {
        val idMap = mutableMapOf<String, String>()
        val addedBanks = mutableListOf<QuizBank>()
        val replacedBanks = mutableListOf<QuizBank>()
        val claimedLocalIds = mutableSetOf<String>()
        val importedNamesByGroup = mutableMapOf<String, MutableSet<String>>()
        var createdIndex = 0
        importedBanks.forEach { bank ->
            val cleanGroupName = normalizeBankGroupName(bank.groupName)
            val existing = banks.firstOrNull { local ->
                local.id !in claimedLocalIds &&
                    normalizeBankGroupName(local.groupName) == cleanGroupName &&
                    local.name == bank.name
            }
            if (existing != null) {
                claimedLocalIds += existing.id
                idMap[bank.id] = existing.id
                val merged = bank.copy(id = existing.id, name = existing.name, groupName = cleanGroupName)
                val index = banks.indexOfFirst { it.id == existing.id }
                if (index >= 0) banks[index] = merged else banks += merged
                // 题目整体换成了备份里的版本：题数/题型索引必须重算。
                markBankDirty(existing.id)
                replacedBanks += merged
            } else {
                val newId = "bank_${now}_$createdIndex"
                createdIndex++
                idMap[bank.id] = newId
                val reservedNames = importedNamesByGroup.getOrPut(cleanGroupName) { mutableSetOf() }
                val cleanName = uniqueImportedBankName(
                    rawName = bank.name,
                    groupName = cleanGroupName,
                    reservedNames = reservedNames
                )
                reservedNames += cleanName
                addedBanks += bank.copy(id = newId, name = cleanName, groupName = cleanGroupName)
            }
        }
        banks.addAll(addedBanks)
        return Triple(idMap, addedBanks, replacedBanks)
    }

    private fun importBackupJsonInternal(
        context: Context,
        rawText: String,
        zipAssets: Map<String, ByteArray>
    ): String {
        appContext = context.applicationContext
        val text = rawText.trim()
        if (text.isBlank()) return "导入失败：文件内容为空。"

        val assetDir = File(context.filesDir, "question_assets/backup_${System.currentTimeMillis()}").apply { mkdirs() }
        val root = runCatching {
            if (text.startsWith("[")) {
                val array = JSONArray(text)
                if (looksLikeBankArray(array)) {
                    JSONObject().put("banks", array)
                } else {
                    JSONObject()
                        .put("name", "导入题库")
                        .put("groupName", DEFAULT_BANK_GROUP_NAME)
                        .put("questions", array)
                }
            } else {
                JSONObject(text)
            }
        }.getOrElse { return "导入失败：不是有效的 JSON / ZIP 备份文件。" }

        val preview = runCatching { parseStandaloneJsonPreview(text) }
            .getOrElse { return "导入失败：题库数据无法解析。" }
            ?: return "导入失败：备份中没有可用题库。"
        val importedBankRepairs = preview.banks
            .map { bank -> normalizeImportedBankAssets(bank, zipAssets, assetDir) }
            .map(::sanitizeBankWithQuestionIdRepair)
        val importedBanks = importedBankRepairs.map { it.bank }
        val importedRepairByBankId = importedBankRepairs.associateBy { it.bank.id }
        if (importedBanks.isEmpty()) return "导入失败：备份中没有可用题库。"

        val isWebBackup = isWebBackupJson(root)
        val crossPlatformRoot = root.optJSONObject("crossPlatform")
        val canonicalStateRoot = crossPlatformRoot ?: root

        val idMap = mutableMapOf<String, String>()
        val now = System.currentTimeMillis()
        val (mergedIdMap, addedBanks, replacedBanks) = applyImportedBankMerge(importedBanks, now)
        idMap.putAll(mergedIdMap)
        val importedActiveBankId = root.optString("activeBankId")
        val mappedActiveBankId = idMap[importedActiveBankId]
        if (mappedActiveBankId != null) activeBankId = mappedActiveBankId
        else if (activeBankId == null && addedBanks.isNotEmpty()) activeBankId = addedBanks.first().id

        // 旧 Web 备份没有 crossPlatform 时，按旧对象结构映射状态。
        var importedStateCount = 0
        if (isWebBackup && crossPlatformRoot == null) {
            // Web wrongBook: {bankId: [{id, wrongCount, rightCount, lastWrongAt, lastCorrectAt, status}]}
            val webWrongBookObj = root.optJSONObject("wrongBook")
            if (webWrongBookObj != null) {
                val importedWrongBook = mutableListOf<WrongQuestionEntry>()
                val bankIdKeys = webWrongBookObj.keys()
                while (bankIdKeys.hasNext()) {
                    val originalBankId = bankIdKeys.next()
                    val mappedBankId = idMap[originalBankId] ?: continue
                    val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId } ?: continue
                    val entries = webWrongBookObj.optJSONArray(originalBankId) ?: continue
                    for (k in 0 until entries.length()) {
                        val entry = entries.optJSONObject(k) ?: continue
                        val qid = entry.optString("id")
                        val repair = importedRepairByBankId[originalBankId]
                        val repairedQuestion = resolveRepairedQuestionByLegacyId(qid, repair)
                        val question = repairedQuestion
                            ?.let { repaired -> mappedBank.questions.firstOrNull { it.id == repaired.id } }
                            ?: mappedBank.questions.firstOrNull { it.id == qid }
                            ?: continue
                        importedWrongBook.add(
                            WrongQuestionEntry(
                                bankId = mappedBankId,
                                bankName = mappedBank.name,
                                question = question,
                                lastAnswer = emptyList(),
                                source = "web-backup",
                                timestamp = parseBackupTimeMillis(entry.opt("lastWrongAt"), System.currentTimeMillis()) ?: System.currentTimeMillis(),
                                wrongCount = entry.optInt("wrongCount", 1),
                                rightCount = entry.optInt("rightCount", 0),
                                reviewRightCount = entry.optInt("reviewRightCount", 0),
                                streakCorrectCount = entry.optInt("streakCorrectCount", 0),
                                lastWrongAt = parseBackupTimeMillis(entry.opt("lastWrongAt"), System.currentTimeMillis()) ?: System.currentTimeMillis(),
                                lastCorrectAt = if (entry.has("lastCorrectAt") && !entry.isNull("lastCorrectAt")) parseBackupTimeMillis(entry.opt("lastCorrectAt")) else null,
                                status = entry.optString("status", "未掌握").ifBlank { "未掌握" },
                                lastReviewedAt = if (entry.has("lastReviewedAt") && !entry.isNull("lastReviewedAt")) parseBackupTimeMillis(entry.opt("lastReviewedAt")) else null,
                                nextReviewAt = if (entry.has("nextReviewAt") && !entry.isNull("nextReviewAt")) parseBackupTimeMillis(entry.opt("nextReviewAt")) else null,
                                reviewLevel = entry.optInt("reviewLevel", 0)
                            )
                        )
                    }
                }
                wrongBook.addAll(0, importedWrongBook)
                importedStateCount += importedWrongBook.size
            }
            // Web favorites: {bankId: [questionId, ...]}
            val webFavoritesObj = root.optJSONObject("favorites")
            if (webFavoritesObj != null) {
                val importedFavorites = mutableListOf<FavoriteQuestionEntry>()
                val bankIdKeys = webFavoritesObj.keys()
                while (bankIdKeys.hasNext()) {
                    val originalBankId = bankIdKeys.next()
                    val mappedBankId = idMap[originalBankId] ?: continue
                    val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId } ?: continue
                    val qids = webFavoritesObj.optJSONArray(originalBankId) ?: continue
                    for (k in 0 until qids.length()) {
                        val qid = qids.optString(k)
                        val repair = importedRepairByBankId[originalBankId]
                        val repairedQuestion = resolveRepairedQuestionByLegacyId(qid, repair)
                        val question = repairedQuestion
                            ?.let { repaired -> mappedBank.questions.firstOrNull { it.id == repaired.id } }
                            ?: mappedBank.questions.firstOrNull { it.id == qid }
                            ?: continue
                        importedFavorites.add(FavoriteQuestionEntry(question = question, bankId = mappedBankId, bankName = mappedBank.name, favoritedAt = System.currentTimeMillis()))
                    }
                }
                favoriteQuestions.addAll(0, importedFavorites)
                importedStateCount += importedFavorites.size
            }
            // Web records: resolve questionId back to the imported bank so record details remain usable.
            val webRecords = root.optJSONArray("records")
            if (webRecords != null) {
                val importedRecords = mutableListOf<StudyRecord>()
                for (k in 0 until webRecords.length()) {
                    val rec = webRecords.optJSONObject(k) ?: continue
                    val originalBankId = rec.optString("bankId")
                    val mappedBankId = idMap[originalBankId] ?: originalBankId
                    val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId }
                    val details = rec.optJSONArray("details")
                    val questionResults = if (details != null) {
                        buildList {
                            for (d in 0 until details.length()) {
                                val detail = details.optJSONObject(d) ?: continue
                                val nestedQuestion = detail.optJSONObject("question")?.let { runCatching { parseQuestion(it) }.getOrNull() }
                                val questionId = detail.optString("questionId")
                                val repair = importedRepairByBankId[originalBankId]
                                val resolvedQuestion = nestedQuestion?.let { reference ->
                                    resolveRepairedQuestion(reference, repair)
                                        ?.let { repaired -> mappedBank?.questions?.firstOrNull { it.id == repaired.id } }
                                        ?: reference
                                }
                                    ?: resolveRepairedQuestionByLegacyId(questionId, repair)
                                        ?.let { repaired -> mappedBank?.questions?.firstOrNull { it.id == repaired.id } }
                                    ?: mappedBank?.questions?.firstOrNull { it.id == questionId }
                                    ?: Question(
                                        id = questionId.ifBlank { "record_question_${k}_$d" },
                                        type = parseQuestionType(detail.optString("type")),
                                        question = detail.optString("question"),
                                        answer = detail.optJSONArray("answer")?.let { arr ->
                                            buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                                        }.orEmpty(),
                                        blankAnswers = parseNestedStringArray(detail.optJSONArray("blankAnswers")),
                                        category = detail.optString("category")
                                    )
                                val chosen = detail.optJSONArray("chosen")?.let { arr ->
                                    buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                                }.orEmpty()
                                val referenceAnswer = detail.optJSONArray("answer")?.let { arr ->
                                    buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                                }.orEmpty()
                                add(
                                    StudyQuestionResult(
                                        question = resolvedQuestion,
                                        userAnswer = chosen,
                                        userBlankAnswers = parseOrderedStringArray(detail.optJSONArray("userBlankAnswers")).ifEmpty {
                                            if (MultiBlankSupport.hasStructuredAnswers(resolvedQuestion)) chosen else emptyList()
                                        },
                                        correct = detail.optBoolean("correct"),
                                        answerText = if (MultiBlankSupport.hasStructuredAnswers(resolvedQuestion)) {
                                            MultiBlankSupport.expectedAnswerText(resolvedQuestion.blankAnswers)
                                        } else {
                                            referenceAnswer.joinToString(" / ")
                                        },
                                        earnedScore = if (detail.has("score") && !detail.isNull("score")) detail.optDouble("score") else null,
                                        maxScore = if (detail.has("fullScore") && !detail.isNull("fullScore")) detail.optDouble("fullScore") else null,
                                        autoScored = true,
                                        sourceBankId = (idMap[detail.optString("sourceBankId")]
                                            ?: detail.optString("sourceBankId").ifBlank { mappedBankId }),
                                        sourceBankName = run {
                                            val originalSourceBankId = detail.optString("sourceBankId")
                                            val resolvedSourceBankId = idMap[originalSourceBankId]
                                                ?: originalSourceBankId.ifBlank { mappedBankId }
                                            addedBanks.firstOrNull { it.id == resolvedSourceBankId }?.name
                                                ?: detail.optString("sourceBankName").ifBlank { mappedBank?.name.orEmpty() }
                                        }
                                    )
                                )
                            }
                        }
                    } else emptyList()
                    importedRecords.add(
                        StudyRecord(
                            id = rec.optString("id", "rec_${System.currentTimeMillis()}_$k"),
                            bankId = mappedBankId.ifBlank { null },
                            bankName = rec.optString("bankName").ifBlank { mappedBank?.name.orEmpty() },
                            source = "web",
                            title = rec.optString("mode", "练习"),
                            total = rec.optInt("total", questionResults.size),
                            correct = rec.optInt("correct", questionResults.count { it.correct }),
                            timestamp = parseBackupTimeMillis(rec.opt("timestamp"), null)
                                ?: parseBackupTimeMillis(rec.opt("date"), System.currentTimeMillis())
                                ?: System.currentTimeMillis(),
                            durationSeconds = rec.optInt("duration").takeIf { it > 0 },
                            autoSubmitted = rec.optBoolean("autoSubmitted"),
                            startedAt = if (rec.has("startedAt") && !rec.isNull("startedAt")) parseBackupTimeMillis(rec.opt("startedAt")) else null,
                            earnedScore = if (rec.has("score") && !rec.isNull("score")) rec.optDouble("score") else null,
                            totalScore = if (rec.has("totalScore") && !rec.isNull("totalScore")) rec.optDouble("totalScore") else null,
                            questionResults = questionResults,
                            scopeType = rec.optString("scopeType").ifBlank { null },
                            scopeName = rec.optString("scopeName").ifBlank { null }
                        )
                    )
                }
                studyRecords.addAll(0, importedRecords)
                importedStateCount += importedRecords.size
            }
            resetPracticeState()
            resetExam()
            markAllContentDirty()
            persist()
            return if (importedStateCount > 0) {
                "已导入 ${addedBanks.size} 个题库；已同步错题本、收藏夹和记录。"
            } else {
                "已导入 ${addedBanks.size} 个题库。"
            }
        }

        val importedWrongBook = canonicalStateRoot.optJSONArray("wrongBook")?.let { array ->
            runCatching { parseWrongBookJson(array.toString()) }.getOrDefault(emptyList())
        }.orEmpty()
        val mappedWrongBook = importedWrongBook.mapNotNull { entry ->
            val mappedBankId = idMap[entry.bankId] ?: return@mapNotNull null
            val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId }
            val mappedBankName = mappedBank?.name ?: entry.bankName
            val originalBankId = entry.bankId
            val repair = importedRepairByBankId[originalBankId]
            val mappedQuestion = resolveRepairedQuestion(entry.question, repair)
                ?.let { repaired -> mappedBank?.questions?.firstOrNull { it.id == repaired.id } }
                ?: mappedBank?.questions?.firstOrNull { it.id == entry.question.id }
                ?: normalizeImportedQuestionAssets(entry.question, zipAssets, assetDir)
            sanitizeWrongEntry(
                entry.copy(
                    bankId = mappedBankId,
                    bankName = mappedBankName,
                    question = mappedQuestion
                )
            )
        }
        wrongBook.addAll(0, mappedWrongBook)

        val importedSlashedQuestions = canonicalStateRoot.optJSONArray("slashedQuestions")?.let { array ->
            runCatching { parseSlashedQuestionsJson(array.toString()) }.getOrDefault(emptyList())
        }.orEmpty()
        val mappedSlashedQuestions = importedSlashedQuestions.mapNotNull { entry ->
            val mappedBankId = idMap[entry.bankId] ?: return@mapNotNull null
            val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId } ?: return@mapNotNull null
            val repair = importedRepairByBankId[entry.bankId]
            val repairedQuestionKey = resolveRepairedQuestionByLegacyId(entry.questionKey, repair)?.id ?: entry.questionKey
            if (mappedBank.questions.none { question -> questionKey(question) == repairedQuestionKey }) return@mapNotNull null
            entry.copy(bankId = mappedBankId, questionKey = repairedQuestionKey)
        }.let { sanitizeSlashedEntries(it, addedBanks) }
        slashedQuestions.addAll(0, mappedSlashedQuestions)

        val importedFavorites = canonicalStateRoot.optJSONArray("favoriteQuestions")?.let { array ->
            runCatching { parseFavoriteQuestionsJson(array.toString()) }.getOrDefault(emptyList())
        }.orEmpty()
        val mappedFavorites = importedFavorites.mapNotNull { entry ->
            val mappedBankId = idMap[entry.bankId] ?: return@mapNotNull null
            val mappedBank = addedBanks.firstOrNull { it.id == mappedBankId }
            val mappedBankName = mappedBank?.name ?: entry.bankName
            val originalBankId = entry.bankId
            val repair = importedRepairByBankId[originalBankId]
            val mappedQuestion = resolveRepairedQuestion(entry.question, repair)
                ?.let { repaired -> mappedBank?.questions?.firstOrNull { it.id == repaired.id } }
                ?: mappedBank?.questions?.firstOrNull { it.id == entry.question.id }
                ?: normalizeImportedQuestionAssets(entry.question, zipAssets, assetDir)
            sanitizeFavoriteEntry(
                entry.copy(
                    bankId = mappedBankId,
                    bankName = mappedBankName,
                    question = mappedQuestion
                )
            )
        }
        favoriteQuestions.addAll(0, mappedFavorites)

        val importedRecords = canonicalStateRoot.optJSONArray("studyRecords")?.let { array ->
            runCatching { parseStudyRecordsJson(array.toString()) }.getOrDefault(emptyList())
        }.orEmpty()
        val mappedRecords = importedRecords.map { record ->
            val mappedBankId = record.bankId?.let { originalId -> idMap[originalId] ?: originalId }
            val mappedBank = mappedBankId?.let { id -> addedBanks.firstOrNull { it.id == id } }
            val mappedBankName = mappedBank?.name ?: record.bankName
            record.copy(
                bankId = mappedBankId,
                bankName = mappedBankName,
                questionResults = record.questionResults.map { result ->
                    val mappedSourceBankId = result.sourceBankId?.let { originalId -> idMap[originalId] ?: originalId }
                        ?: mappedBankId
                    val mappedSourceBank = mappedSourceBankId?.let { id -> addedBanks.firstOrNull { it.id == id } }
                    val originalSourceBankId = result.sourceBankId ?: record.bankId
                    val repair = originalSourceBankId?.let { importedRepairByBankId[it] }
                    val mappedQuestion = resolveRepairedQuestion(result.question, repair)
                        ?.let { repaired -> mappedSourceBank?.questions?.firstOrNull { it.id == repaired.id } }
                        ?: mappedSourceBank?.questions?.firstOrNull { it.id == result.question.id }
                        ?: normalizeImportedQuestionAssets(result.question, zipAssets, assetDir)
                    result.copy(
                        question = mappedQuestion,
                        sourceBankId = mappedSourceBank?.id ?: mappedSourceBankId,
                        sourceBankName = mappedSourceBank?.name ?: result.sourceBankName
                    )
                }
            )
        }
        studyRecords.addAll(0, mappedRecords)

        resetPracticeState()
        resetExam()
        markAllContentDirty()
        persist()
        return "已导入 ${addedBanks.size} 个题库" +
            (if (replacedBanks.isNotEmpty()) "，覆盖 ${replacedBanks.size} 个同名题库" else "") +
            if (mappedWrongBook.isNotEmpty() || mappedSlashedQuestions.isNotEmpty() || mappedFavorites.isNotEmpty() || mappedRecords.isNotEmpty()) {
                "，同时恢复 ${mappedWrongBook.size} 条错题、${mappedSlashedQuestions.size} 条斩题、${mappedFavorites.size} 条收藏、${mappedRecords.size} 条记录。"
            } else {
                "。"
            }
    }

    private fun remapBankAssets(bank: QuizBank, zipAssets: Map<String, ByteArray>, assetDir: File): QuizBank {
        return bank.copy(questions = bank.questions.map { remapQuestionAssets(it, zipAssets, assetDir) })
    }

    private fun normalizeImportedBankAssets(bank: QuizBank, zipAssets: Map<String, ByteArray>, assetDir: File): QuizBank {
        return bank.copy(questions = bank.questions.map { normalizeImportedQuestionAssets(it, zipAssets, assetDir) })
    }

    private fun normalizeImportedQuestionAssets(question: Question, zipAssets: Map<String, ByteArray>, assetDir: File): Question {
        val convertedQuestionText = convertEmbeddedDataImages(question, assetDir)
        val convertedStructuredImages = convertDataUriQuestionImages(convertedQuestionText, assetDir)
        return remapQuestionAssets(convertedStructuredImages, zipAssets, assetDir)
    }

    private fun remapQuestionAssets(question: Question, zipAssets: Map<String, ByteArray>, assetDir: File): Question {
        if (question.images.isEmpty() || zipAssets.isEmpty()) return question
        return question.copy(
            images = question.images.map { image ->
                val backupPath = image.localPath.replace("\\", "/").removePrefix("/")
                val imageBytes = zipAssets[backupPath]
                if (imageBytes == null) {
                    image
                } else {
                    val outFile = File(assetDir, File(backupPath).name)
                    runCatching { outFile.writeBytes(imageBytes) }
                    image.copy(localPath = outFile.absolutePath, sizeBytes = outFile.length())
                }
            }
        )
    }

    private val embeddedDataImageRegex = Regex(
        """!\[([^\]]*)\]\((data:image/([A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=\r\n]+))\)""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private fun convertEmbeddedDataImages(question: Question, assetDir: File): Question {
        val rawQuestion = displayQuestionText(question)
        if (!rawQuestion.contains("data:image/", ignoreCase = true)) return question

        var nextOrder = (question.images.maxOfOrNull { it.order } ?: question.images.size) + 1
        val addedImages = mutableListOf<QuestionImage>()
        val cleanedQuestion = embeddedDataImageRegex.replace(rawQuestion) { match ->
            val alt = match.groupValues[1].ifBlank { "题目图片$nextOrder" }
            val mimeSuffix = match.groupValues[3].lowercase(Locale.ROOT)
            val base64Text = match.groupValues[4].replace(Regex("""\s+"""), "")
            val bytes = runCatching { Base64.decode(base64Text, Base64.DEFAULT) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                "【$alt】"
            } else {
                val ext = imageExtensionForMimeSuffix(mimeSuffix)
                val safeQuestionId = question.id.ifBlank { "question" }.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val imageId = "web_${safeQuestionId}_${nextOrder}_${System.currentTimeMillis()}"
                    .replace(Regex("[^A-Za-z0-9_.-]"), "_")
                    .take(96)
                val outFile = File(assetDir, "$imageId.$ext")
                val saved = runCatching { outFile.writeBytes(bytes) }.isSuccess
                if (saved) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    addedImages.add(
                        QuestionImage(
                            id = imageId,
                            localPath = outFile.absolutePath,
                            sourceName = "$alt.$ext",
                            order = nextOrder,
                            width = bounds.outWidth.takeIf { it > 0 },
                            height = bounds.outHeight.takeIf { it > 0 },
                            sizeBytes = outFile.length()
                        )
                    )
                    nextOrder++
                    "\n【$alt】\n"
                } else {
                    "【$alt】"
                }
            }
        }.replace(Regex("""\n{3,}"""), "\n\n").trim()

        if (addedImages.isEmpty()) return question
        return question.copy(
            question = cleanedQuestion,
            images = question.images + addedImages
        )
    }

    private fun convertDataUriQuestionImages(question: Question, assetDir: File): Question {
        if (question.images.isEmpty()) return question
        var changed = false
        val convertedImages = question.images.mapIndexed { index, image ->
            val dataUri = image.localPath.trim()
            if (!dataUri.startsWith("data:image/", ignoreCase = true)) {
                image
            } else {
                val parsed = parseDataImageUri(dataUri)
                if (parsed == null) {
                    image
                } else {
                    val safeImageId = image.id.ifBlank { "json_image_${index + 1}" }
                        .replace(Regex("[^A-Za-z0-9_.-]"), "_")
                        .take(96)
                        .ifBlank { "json_image_${index + 1}" }
                    val outFile = File(assetDir, "$safeImageId.${parsed.extension}")
                    val saved = runCatching { outFile.writeBytes(parsed.bytes) }.isSuccess
                    if (saved) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(parsed.bytes, 0, parsed.bytes.size, bounds)
                        changed = true
                        image.copy(
                            localPath = outFile.absolutePath,
                            sourceName = image.sourceName.ifBlank { "题目图片${index + 1}.${parsed.extension}" },
                            order = image.order.takeIf { it > 0 } ?: (index + 1),
                            width = image.width ?: bounds.outWidth.takeIf { it > 0 },
                            height = image.height ?: bounds.outHeight.takeIf { it > 0 },
                            sizeBytes = outFile.length()
                        )
                    } else {
                        image
                    }
                }
            }
        }
        return if (changed) question.copy(images = convertedImages) else question
    }

    private data class ParsedDataImage(
        val extension: String,
        val bytes: ByteArray
    )

    private fun parseDataImageUri(dataUri: String): ParsedDataImage? {
        val match = Regex(
            "^data:image/([A-Za-z0-9.+-]+);base64,([A-Za-z0-9+/=\\r\\n\\s]+)$",
            RegexOption.IGNORE_CASE
        ).find(dataUri.trim()) ?: return null
        val mimeSuffix = match.groupValues[1].lowercase(Locale.ROOT)
        if (!isAllowedDataImageMimeSuffix(mimeSuffix)) return null
        val base64Text = match.groupValues[2].replace(Regex("\\s+"), "")
        val bytes = runCatching { Base64.decode(base64Text, Base64.DEFAULT) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return null
        return ParsedDataImage(
            extension = imageExtensionForMimeSuffix(mimeSuffix),
            bytes = bytes
        )
    }

    private fun imageExtensionForMimeSuffix(mimeSuffix: String): String {
        return when (mimeSuffix.lowercase(Locale.ROOT)) {
            "jpeg", "jpg" -> "jpg"
            "png" -> "png"
            "gif" -> "gif"
            "webp" -> "webp"
            "bmp" -> "bmp"
            else -> "bin"
        }
    }

    private fun isAllowedDataImageMimeSuffix(mimeSuffix: String): Boolean {
        return when (mimeSuffix.lowercase(Locale.ROOT)) {
            "jpeg", "jpg", "png", "gif", "webp", "bmp" -> true
            else -> false
        }
    }

    private fun looksLikeZip(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'K'.code.toByte() &&
            bytes[2] == 3.toByte() &&
            bytes[3] == 4.toByte()
    }

    fun findStudyRecord(recordId: String?): StudyRecord? {
        if (recordId.isNullOrBlank()) return null
        return studyRecords.firstOrNull { it.id == recordId }
    }

    fun deleteStudyRecord(recordId: String): Boolean {
        if (recordId.isBlank()) return false
        val removed = studyRecords.removeAll { record -> record.id == recordId }
        if (removed) {
            markContentDirty(KEY_STUDY_RECORDS)
            persist()
        }
        return removed
    }

    fun clearAllLocalData(context: Context) {
        appContext = context.applicationContext
        banks.clear()
        wrongBook.clear()
        slashedQuestions.clear()
        favoriteQuestions.clear()
        practiceSequentialProgress.clear()
        practiceReciteSequentialProgress.clear()
        studyRecords.clear()
        resetRememberedWrongBookState()
        activeBankId = null
        resetPracticeState()
        resetExam()
        runCatching { clearBankStorageFiles(context) }
        markAllContentDirty()
        persist()
    }

    internal fun resetForTesting() {
        awaitPendingPersists()
        banks.clear()
        wrongBook.clear()
        slashedQuestions.clear()
        favoriteQuestions.clear()
        practiceSequentialProgress.clear()
        practiceReciteSequentialProgress.clear()
        studyRecords.clear()
        resetRememberedWrongBookState()
        activeBankId = null
        markAllContentDirty()
        dirtyContentKeys.clear()
        dirtyBankIds.clear()
        unloadedBankIds.clear()
        indexedBankQuestionCounts.clear()
        indexedBankTypeCounts.clear()
        customBackgroundEnabled = false
        customBackgroundVersion = 0
        contentSurfaceAlpha = -1f
        resetPracticeState()
        initialized = false
        appContext = null
        resetExam()
    }


    private fun saveSequentialProgressForPracticeExit(): Boolean {
        if (practiceSequentialBankId == null) return false
        val scopeKey = currentPracticeScopeKey() // 读写同键，避免裸 bankId 与 "BANK:$bankId" 易错配
        val startIndex = practiceSequentialStartIndex ?: return false
        if (practiceQuestions.isEmpty()) return false

        if (practiceSequentialUsesReciteProgress) {
            val currentIndex = practiceIndex.coerceIn(0, practiceQuestions.lastIndex)
            practiceReciteSequentialProgress[scopeKey] = (startIndex + currentIndex).coerceAtLeast(0)
            markContentDirty(KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)
            return true
        }

        val targetInCurrentSession = if (practiceMode == PRACTICE_MODE_BATCH) {
            val batchStart = practiceCurrentBatchStartIndex()
            if (practiceBatchSubmitted) {
                (practiceCurrentBatchEndIndex() + 1).coerceAtMost(practiceQuestions.size)
            } else {
                batchStart
            }
        } else {
            val currentIndex = practiceIndex.coerceIn(0, practiceQuestions.lastIndex)
            val currentSubmitted = practiceSessionKeyAt(currentIndex)?.let(practiceAnswerResults::containsKey) == true
            if (currentSubmitted) {
                (currentIndex + 1).coerceAtMost(practiceQuestions.size)
            } else {
                currentIndex
            }
        }

        val nextProgressIndex = if (targetInCurrentSession >= practiceQuestions.size) {
            practiceSequentialNextIndexAfterComplete ?: (startIndex + practiceQuestions.size)
        } else {
            startIndex + targetInCurrentSession
        }
        practiceSequentialProgress[scopeKey] = nextProgressIndex.coerceAtLeast(0)
        markContentDirty(KEY_PRACTICE_SEQUENTIAL_PROGRESS)
        return true
    }

    /**
     * 会话快照：整场练习（队列、题号、草稿、已答结果）按「练习范围」落盘。
     * 退出、换库、进程被杀之后，回到同一范围可以把这一场原样接上。
     */
    private fun savedPracticeSessionsOrNull(): JSONObject? {
        val context = appContext ?: return null
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRACTICE_SESSION, null)
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    /** 跨设备同步：把本机所有未完成场次导成精简快照（不含题目正文）。 */
    fun exportPortablePracticeSnapshots(): JSONObject = runCatching {
        val map = savedPracticeSessionsOrNull() ?: return@runCatching JSONObject()
        val out = JSONObject()
        map.keys().forEach { scope ->
            val snap = map.optJSONObject(scope) ?: return@forEach
            val portable = JSONObject()
            snap.keys().forEach { key -> if (key != "questions") portable.put(key, snap.get(key)) }
            out.put(scope, portable)
        }
        out
    }.getOrDefault(JSONObject())

    /**
     * 跨设备同步：应用另一台设备的进度，只在对方更新时间更晚时覆盖。
     * 题目正文用本机题库按 sessionKeys 重建；题库缺失或对不齐的场次跳过。
     */
    fun applyRemotePracticeProgress(remote: JSONObject): Boolean = runCatching {
        if (remote.length() == 0) return@runCatching false
        val local = savedPracticeSessionsOrNull() ?: JSONObject()
        var changed = false
        remote.keys().forEach { scope ->
            val incoming = remote.optJSONObject(scope) ?: return@forEach
            val localUpdated = local.optJSONObject(scope)?.optLong("updatedAt", 0L) ?: 0L
            if (incoming.optLong("updatedAt", 0L) <= localUpdated) return@forEach
            val keys = incoming.optJSONArray("sessionKeys") ?: return@forEach
            if (keys.length() == 0) return@forEach
            val questions = ArrayList<Question>(keys.length())
            for (index in 0 until keys.length()) {
                val question = findQuestionBySessionKey(keys.optString(index)) ?: return@forEach
                questions += question
            }
            val rebuilt = JSONObject(incoming.toString())
            rebuilt.put("v", PracticeSessionSnapshot.VERSION)
            rebuilt.put("questions", questionsToJsonArray(questions))
            local.put(scope, rebuilt)
            changed = true
        }
        if (changed) {
            practiceProgressRevision += 1
            val context = appContext ?: return@runCatching false
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRACTICE_SESSION, local.toString())
                .apply()
            practiceSnapshotVersion++
        }
        changed
    }.getOrDefault(false)

    private fun findQuestionBySessionKey(sessionKey: String): Question? {
        val bankId = sessionKey.substringBefore('#')
        val questionId = sessionKey.substringAfter('#', "")
        if (bankId.isBlank() || questionId.isBlank()) return null
        val bank = banks.firstOrNull { it.id == bankId } ?: return null
        return bank.questions.firstOrNull { it.id == questionId }
    }

    private fun savedPracticeSessionForCurrentScope(): PracticeSessionSnapshot? = runCatching {
        PracticeSessionSnapshot.fromJson(
            savedPracticeSessionsOrNull()?.optJSONObject(currentPracticeScopeKey())
        )
    }.getOrNull()

    /**
     * 读取「答题即落盘」的新记录 practice_progress_v1，且与当前 scope 匹配时返回摘要。
     * 返回 Pair(当前题号1起, 题目总数)。旧记录无 questionsJson / scope 不符时返回 null。
     * 这是让「切到别的题库再切回来自动续旧局」的关键：判定层必须认得新 Key，
     * 否则界面只看旧 Key practice_session_snapshots，会误判「没有可恢复进度」而重新开局。
     */
    private fun savedPracticeProgressSummary(): Pair<Int, Int>? = runCatching {
        val context = appContext ?: return null
        val root = readPracticeProgressRoot(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ) ?: return null
        // readPracticeProgressRoot 已按 scopeKey/scopeValue 匹配当前 scope
        if (root.optString("scopeType", null) != practiceScopeType) return null
        // 只有新格式（带 questionsJson）才是「切回来能原样接回队列」的可靠快照
        if (root.optString("questionsJson", null).isNullOrBlank()) return null
        val count = root.optInt("questionCount", -1)
        if (count <= 0) return null
        (root.optInt("index", 0) + 1) to count
    }.getOrNull()

    fun hasSavedPracticeSession(): Boolean =
        savedPracticeSessionForCurrentScope() != null || savedPracticeProgressSummary() != null

    /** 界面用：当前停在第几题 / 共几题 / 已答几题。 */
    fun savedPracticeSessionSummary(): Triple<Int, Int, Int>? {
        val snapshot = savedPracticeSessionForCurrentScope()
        if (snapshot != null) {
            val answered = maxOf(snapshot.answers.size, snapshot.drafts.size)
            return Triple(snapshot.index + 1, snapshot.sessionKeys.size, answered)
        }
        // 旧快照没有，回退到新 Key 的答题即落盘记录
        val progress = savedPracticeProgressSummary() ?: return null
        val context = appContext ?: return Triple(progress.first, progress.second, 0)
        val root = readPracticeProgressRoot(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )
        val answered = root?.optJSONObject("answeredDetails")?.length() ?: 0
        return Triple(progress.first, progress.second, answered)
    }

    private fun writeSavedPracticeSession(scopeKey: String, snapshot: PracticeSessionSnapshot?, sync: Boolean) {
        val context = appContext ?: return
        val map = savedPracticeSessionsOrNull() ?: JSONObject()
        if (snapshot == null) map.remove(scopeKey) else map.put(scopeKey, snapshot.toJson())
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PRACTICE_SESSION, map.toString())
        if (sync) editor.commit() else editor.apply()
    }

    /** 答题即后台保存进度：供 UI 在每题作答后调用，不阻塞主线程，多次调用串行。
     * draftSelections 为每题当前已选选项草稿（草稿≠已提交，不进入 answeredKeys）。
     * answeredDetails 为每题已提交答案与对错：Map<sessionKey, Pair<userAnswer, correct>>。 */
    fun persistPracticeProgressNow(
        scopeKey: String,
        index: Int,
        answeredKeys: List<String>,
        draftSelections: Map<String, List<String>> = emptyMap(),
        answeredDetails: Map<String, Pair<List<String>, Boolean>> = emptyMap()
    ) {
        val epoch = progressSaveEpoch
        GlobalScope.launch(Dispatchers.IO) {
            progressMutex.lock()
            try {
                // 若在排队期间发生了同步退出保存（endPracticeSession 递增了 epoch），
                // 本协程读到的是已清空内存，写回会把进度冲成从头——直接跳过。
                if (progressSaveEpoch != epoch) return@launch
                savePracticeProgressSync(scopeKey, index, answeredKeys, draftSelections, answeredDetails)
            } finally {
                progressMutex.unlock()
            }
        }
    }

    /**
     * 按 scope 读取 practice_progress_v1 中「当前 scope」的进度 root。
     * 新格式为 map：{"BANK:xxx": {进度root}, ...}，切库互不覆盖；
     * 旧格式为单槽：{scopeType,scopeValue,index,...}。两种都兼容。
     */
    private fun readPracticeProgressRoot(prefs: android.content.SharedPreferences): JSONObject? {
        val json = prefs.getString(KEY_PRACTICE_PROGRESS, null) ?: return null
        if (json.isBlank()) return null
        val container = runCatching { JSONObject(json) }.getOrNull() ?: return null
        // 新 map 格式：键带 BANK:/GROUP: 前缀
        val scopeKey = currentPracticeScopeKey()
        val scoped = container.optJSONObject(scopeKey)
        if (scoped != null) return scoped
        // 兼容旧单槽：无 scopeKey 前缀键，且 scopeType/scopeValue 与当前一致
        if (container.has("scopeType") && container.has("index")) {
            if (container.optString("scopeType", null) == practiceScopeType &&
                container.optString("scopeValue", null) == practiceScopeValue) return container
        }
        return null
    }

    /** 同步保存答题进度到 prefs KEY_PRACTICE_PROGRESS（切章节/退出前调用，保证旧键落盘，不阻塞问题）。 */
    private fun savePracticeProgressSync(
        scopeKey: String,
        index: Int,
        answeredKeys: List<String>,
        draftSelections: Map<String, List<String>> = emptyMap(),
        answeredDetails: Map<String, Pair<List<String>, Boolean>> = emptyMap()
    ) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val poolSize = activePracticePoolSources().size
        val contentHash = computePracticeContentHash(questionsToJsonArray(practiceQuestions))
        val draftObj = JSONObject()
        draftSelections.forEach { (k, v) -> draftObj.put(k, JSONArray(v)) }
        val detailObj = JSONObject()
        answeredDetails.forEach { (k, v) ->
            detailObj.put(k, JSONObject().apply {
                put("userAnswer", JSONArray(v.first))
                put("correct", v.second)
                put("autoScored", true)
            })
        }
        val root = JSONObject().apply {
            put("scopeType", practiceScopeType)
            put("scopeValue", practiceScopeValue)
            put("contentHash", contentHash)
            put("index", index)
            put("answeredKeys", JSONArray(answeredKeys))
            put("questionCount", poolSize)
            put("draftSelections", draftObj)
            put("answeredDetails", detailObj)
            put("sessionKeys", JSONArray(practiceQuestionSessionKeys))
            // 存下当前练习队列的题目原文：恢复时用同一份数据重算 contentHash，
            // 避免"写盘用内存队列、读回用题库文件源"两套数据源指纹不符导致进度被丢弃。
            put("questionsJson", questionsToJsonArray(practiceQuestions).toString())
        }
        // 写成按 scope 分 map：只更新当前 scope 那份，切到别的题库不覆盖旧库进度。
        // 兼容旧单槽：若原内容是旧格式（无 BANK:/GROUP: 键），先丢弃旧单槽再写 map。
        val container = runCatching { JSONObject(prefs.getString(KEY_PRACTICE_PROGRESS, null).orEmpty()) }
            .getOrDefault(JSONObject())
        val hasScopedKeys = container.keys().asSequence().any {
            it.startsWith("BANK:") || it.startsWith("GROUP:")
        }
        val map = if (hasScopedKeys) container else JSONObject()
        map.put(scopeKey, root)
        prefs.edit().putString(KEY_PRACTICE_PROGRESS, map.toString()).commit()
    }

    /** 立即同步落盘当前练习进度（index/已答/草稿/详情），供 UI 在 onStop/onPause（App 退到后台、被划掉前）调用一次。
     * 返回即落盘完成（内部走 commit()，可安全在 IO 线程或主线程调用）。 */
    fun flushPracticeProgress() {
        val scopeKey = currentPracticeScopeKey()
        val answeredKeys = practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) }
        val answeredDetails = practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
        progressMutex.lock()
        try {
            savePracticeProgressSync(scopeKey, practiceIndex, answeredKeys, practiceDraftSelections.toMap(), answeredDetails)
        } finally {
            progressMutex.unlock()
        }
    }

    /** 轻量同步落盘：只更新 index（翻题/上一题/下一题/跳题时调用），其余字段沿用当前内存值。
     * 返回即落盘完成。 */
    fun savePracticeProgressIndexSync(index: Int) {
        val scopeKey = currentPracticeScopeKey()
        val answeredKeys = practiceQuestionSessionKeys.filter { practiceAnswerResults.containsKey(it) }
        val answeredDetails = practiceAnswerResults.mapValues { Pair(it.value.userAnswer, it.value.correct) }
        progressMutex.lock()
        try {
            savePracticeProgressSync(scopeKey, index, answeredKeys, practiceDraftSelections.toMap(), answeredDetails)
        } finally {
            progressMutex.unlock()
        }
    }

    /** 把当前内存里的这一场写成快照；每答一题、改草稿、切题、退出都会调用。 */
    fun persistPracticeSessionSnapshot(sync: Boolean = false) {
        runCatching { persistPracticeSessionSnapshotInternal(sync) }
            .onFailure { error ->
                runCatching { android.util.Log.e("QuizRepository", "练习会话快照写入失败", error) }
            }
    }

    /** 计算练习内容指纹（与题目顺序无关：按 question.id 升序序列化后再 SHA-256），保证顺序变更不改变 hash，老进度可兼容。 */
    private fun computePracticeContentHash(json: JSONArray): String {
        // 按 question.id 排序后再序列化，消除顺序对 hash 的影响
        val sortedJson = JSONArray()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until json.length()) list.add(json.getJSONObject(i))
        list.sortBy { it.optString("id", "") }
        list.forEach { sortedJson.put(it) }
        return java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(sortedJson.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** 兼容 801b184 之前写盘的旧快照：直接用 JSON 顺序算 SHA-256，勿删。 */
    private fun computePracticeContentHashLegacy(json: JSONArray): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(json.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun persistPracticeSessionSnapshotInternal(sync: Boolean) {
        val startedAt = practiceStartedAt ?: return
        if (practiceQuestions.isEmpty() || practiceQuestionSessionKeys.size != practiceQuestions.size) return
        val answers = buildMap {
            practiceQuestionSessionKeys.forEach { key ->
                practiceAnswerResults[key]?.let { result ->
                    put(
                        key,
                        SavedAnswer(
                            userAnswer = result.userAnswer,
                            userBlankAnswers = result.userBlankAnswers,
                            correct = result.correct,
                            answerText = result.answerText,
                            earnedScore = result.earnedScore,
                            maxScore = result.maxScore,
                            autoScored = result.autoScored,
                            sourceBankId = result.sourceBankId,
                            sourceBankName = result.sourceBankName
                        )
                    )
                }
            }
        }
        val drafts = buildMap {
            practiceQuestionSessionKeys.forEach { key ->
                practiceDraftAnswers[key]
                    ?.takeIf { draft -> draft.any { it.isNotBlank() } }
                    ?.let { put(key, it) }
            }
        }
        // 内容指纹缓存检查：若题目集未变，直接复用缓存，避免每次都新算 SHA-256
        // 判断依据：scopeKey + 题目数量 + 题目ID集合哈希（与顺序无关，配合 computePracticeContentHash 的顺序无关性）
        val idSetHash = practiceQuestions.map { it.id }.sorted().joinToString("").let { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 16) }
        val newContentKey = "${currentPracticeScopeKey()}-${practiceQuestions.size}-$idSetHash"
        val contentHash = if (cachedContentKey == newContentKey) cachedContentHash
            else {
                val hash = computePracticeContentHash(questionsToJsonArray(practiceQuestions))
                cachedContentHash = hash
                cachedContentKey = newContentKey
                hash
            }
        val snapshot = PracticeSessionSnapshot(
            startedAt = startedAt,
            practiceMode = practiceMode,
            sourceLabel = practiceSourceLabel,
            scopeType = practiceSessionScopeType,
            scopeName = practiceSessionScopeName,
            index = practiceIndex,
            batchGroupSize = practiceBatchGroupSize,
            batchSubmitted = practiceBatchSubmitted,
            batchGroupStartIndex = practiceBatchGroupStartIndex,
            shuffleSeed = practiceOptionShuffleSeed,
            sessionKeys = practiceQuestionSessionKeys.toList(),
            questionsJson = questionsToJsonArray(practiceQuestions).toString(),
            selectedAnswer = selectedAnswer.toList(),
            answers = answers,
            drafts = drafts,
            sequentialBankId = practiceSequentialBankId,
            sequentialStartIndex = practiceSequentialStartIndex,
            sequentialUsesRecite = practiceSequentialUsesReciteProgress,
            sequentialNextIndex = practiceSequentialNextIndexAfterComplete,
            updatedAt = System.currentTimeMillis(),
            contentHash = contentHash
        )
        writeSavedPracticeSession(currentPracticeScopeKey(), snapshot, sync)
        practiceSnapshotVersion++
    }

    fun discardSavedPracticeSession() {
        runCatching {
            val context = appContext ?: return@runCatching
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val scopeKey = currentPracticeScopeKey()
            // 旧 Key：删当前 scope 的快照
            val map = savedPracticeSessionsOrNull() ?: JSONObject()
            map.remove(scopeKey)
            // 新 Key：也删按 scope 分 map 里当前 scope 那份，"从头开始"才真的清空
            val progressContainer = runCatching {
                JSONObject(prefs.getString(KEY_PRACTICE_PROGRESS, null).orEmpty())
            }.getOrDefault(JSONObject())
            if (progressContainer.keys().asSequence().any {
                    it.startsWith("BANK:") || it.startsWith("GROUP:")
                }) {
                progressContainer.remove(scopeKey)
                prefs.edit().putString(KEY_PRACTICE_PROGRESS, progressContainer.toString()).commit()
            }
            prefs.edit().putString(KEY_PRACTICE_SESSION, map.toString()).apply()
            practiceSnapshotVersion++
        }
    }

    /** 把上次那一场原样接回来：队列、题号、已答结果、草稿、选项顺序都不变。 */
    fun resumeSavedPracticeSession(): Boolean =
        runCatching { resumeSavedPracticeSessionInternal() }.getOrDefault(false)

    private fun resumeSavedPracticeSessionInternal(): Boolean {
        // 优先读答题即进度持久化的新记录（KEY_PRACTICE_PROGRESS，含 answeredKeys + index + contentHash）
        val context = appContext ?: return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val root = readPracticeProgressRoot(prefs)
        if (root != null) {
            try {
                val savedScopeType = root.optString("scopeType", null)
                val savedScopeValue = root.optString("scopeValue", null)
                val savedContentHash = root.optString("contentHash", null)
                val savedIndex = root.optInt("index", 0)
                val savedAnsweredKeys = buildList<String> {
                    val arr = root.getJSONArray("answeredKeys")
                    for (i in 0 until arr.length()) add(arr.getString(i))
                }
                // 恢复每题草稿（供 UI 回填，草稿≠已提交，不进入 answeredKeys）
                practiceDraftSelections.clear()
                val draftObj = root.optJSONObject("draftSelections")
                if (draftObj != null) {
                    val keys = draftObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val arr = draftObj.optJSONArray(k) ?: JSONArray()
                        val list = buildList<String> {
                            for (i in 0 until arr.length()) add(arr.getString(i))
                        }
                        practiceDraftSelections[k] = list
                    }
                }
                // 恢复每题已提交答案与对错（缺栏则按空兼容旧记录）
                val answeredDetails = mutableMapOf<String, Triple<List<String>, Boolean, Boolean>>()
                val detailObj = root.optJSONObject("answeredDetails")
                if (detailObj != null) {
                    val keys = detailObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val obj = detailObj.optJSONObject(k) ?: JSONObject()
                        val ua = buildList<String> {
                            val arr = obj.optJSONArray("userAnswer") ?: JSONArray()
                            for (i in 0 until arr.length()) add(arr.getString(i))
                        }
                        val cor = obj.optBoolean("correct", false)
                        val auto = obj.optBoolean("autoScored", true)  // 旧存档无此字段时默认 true（有 correct 即已判分）
                        answeredDetails[k] = Triple(ua, cor, auto)
                    }
                }
                // 恢复用题目队列：优先用写盘时一并存下的 questionsJson（同一份数据），
                // 确保 contentHash 的写入端与读回端数据源一致；老记录无此字段时回退题库源。
                val currentPool = activePracticePoolSources()
                val savedQuestionsJson = root.optString("questionsJson", null)
                val savedQuestions: List<Question> = if (!savedQuestionsJson.isNullOrBlank()) {
                    runCatching { parseQuestionsArray(JSONArray(savedQuestionsJson)) }.getOrElse { emptyList() }
                } else emptyList()
                // 指纹校验：新记录有 questionsJson 就与写盘端用同一份原文严格比对；
                // 旧记录（无 questionsJson，写盘端用的是内存队列、无法复算）降级为
                // scope + 题数一致即接受——旧记录本就因双数据源不符被误丢，恢复优于从头。
                val hashSourceQuestions = if (savedQuestions.isNotEmpty()) savedQuestions
                    else currentPool.map { it.question }
                val scopeMatches = savedScopeType == practiceScopeType && savedScopeValue == practiceScopeValue
                val hashOrLegacyOk = if (savedQuestions.isNotEmpty()) {
                    savedContentHash?.isNotBlank() == true
                        && (savedContentHash == computePracticeContentHash(questionsToJsonArray(hashSourceQuestions))
                            || savedContentHash == computePracticeContentHashLegacy(questionsToJsonArray(hashSourceQuestions)))
                } else {
                    // 老记录：题数一致即认（questionCount 缺失时用当前池大小）
                    val savedCount = root.optInt("questionCount", -1)
                    savedCount < 0 || savedCount == currentPool.size
                }
                if (scopeMatches && hashOrLegacyOk) {
                    val currentId = hashSourceQuestions.getOrNull(savedIndex)?.id
                    // 按题型分组排序（单选→判断→多选），组内保持原顺序
                    practiceQuestions = sortByTypeRank(hashSourceQuestions.toMutableList()) { it }
                    // 排序后按原来的 questionId 重定位当前题，避免跳题
                    if (currentId != null) {
                        val newIndex = practiceQuestions.indexOfFirst { it.id == currentId }
                        if (newIndex >= 0) practiceIndex = newIndex
                    } else {
                        val poolSize = hashSourceQuestions.size
                        practiceIndex = savedIndex.coerceIn(0, (poolSize - 1).coerceAtLeast(0))
                    }
                    // 恢复题目队列与 sessionKeys（供 currentPracticeQuestion 使用）
                    // 用存下来的题目顺序原样接回，保证 index 指向当初那道题。
                    practiceQuestionSessionKeys = if (savedQuestions.isNotEmpty()) {
                        val savedKeys = buildList<String> {
                            val arr = root.optJSONArray("sessionKeys") ?: JSONArray()
                            for (i in 0 until arr.length()) add(arr.getString(i))
                        }
                        if (savedKeys.size == practiceQuestions.size) savedKeys
                        else practiceQuestions.indices.map { "UNKNOWN#${practiceQuestions[it].id}" }
                    } else {
                        practiceQuestions.indices.map {
                            practiceHistoryKey(currentPool[it].bankId, currentPool[it].question.id)
                        }
                    }
                    // 恢复已答集合与答题详情：answeredDetails 优先，缺栏时按 answeredKeys 只标「做过」
                    practiceSessionResults.clear()
                    practiceAnswerResults.clear()
                    if (answeredDetails.isNotEmpty()) {
                        for ((key, triple) in answeredDetails) {
                            practiceSessionResults[key] = triple.second
                            // 从已恢复的队列按 sessionKey 对位找题；savedQuestions 路径下
                            // currentPool 的顺序/来源可能与存下来的队列不同，不能再用它找。
                            val idx = practiceQuestionSessionKeys.indexOf(key)
                            val questionObj = if (idx in practiceQuestions.indices) practiceQuestions[idx]
                                else currentPool.find { practiceHistoryKey(it.bankId, it.question.id) == key }?.question
                                ?: continue
                            practiceAnswerResults[key] = StudyQuestionResult(
                                question = questionObj,
                                userAnswer = triple.first,
                                userBlankAnswers = emptyList(),
                                correct = triple.second,
                                answerText = "",
                                earnedScore = null,
                                maxScore = null,
                                autoScored = triple.third,  // 存档中的 autoScored；旧数据默认 true
                                sourceBankId = null,
                                sourceBankName = null
                            )
                        }
                    } else {
                        for (key in savedAnsweredKeys) {
                            practiceSessionResults[key] = true
                        }
                    }
                    practiceRestoredFromSnapshot = true
                    practiceLastResult = null
                    restorePracticeSelectionForCurrentQuestion()
                    return true
                }
            } catch (e: Exception) { /* 回落旧快照逻辑 */ }
        }
        val snapshot = savedPracticeSessionForCurrentScope() ?: return false
        // 仅以 scopeType + scopeName（bankId/组名）+ contentHash 判定「同一进度档」；不同库/内容已变则丢弃
        if (snapshot.scopeType != practiceScopeType || snapshot.scopeName != practiceScopeValue) {
            discardSavedPracticeSession()
            return false
        }
        if (snapshot.contentHash.isBlank()) return false
        // contentHash 为空或与新算结果不相等，均视为无可恢复进度，不恢复作答。
        // 非空且相等时才恢复；不删除快照，留给后续显式清理。
        // 校验端与写入端同用 computePracticeContentHash，保证一致性
        val snapshotJsonArray = JSONArray(snapshot.questionsJson.toString())
        val newContentHash = computePracticeContentHash(snapshotJsonArray)
        if (newContentHash != snapshot.contentHash) {
            discardSavedPracticeSession()
            return false
        }
        val parsed = runCatching { parseQuestionsArray(JSONArray(snapshot.questionsJson)) }
            .getOrNull()
            .orEmpty()
        if (parsed.isEmpty() || parsed.size != snapshot.sessionKeys.size) {
            discardSavedPracticeSession()
            return false
        }
        // 索引夹进当前池有效范围，换章节/换题量后不越界
        val poolSize = activePracticePoolSources().size
        practiceIndex = snapshot.index.coerceIn(0, (poolSize - 1).coerceAtLeast(0))
        val indexByKey = snapshot.sessionKeys.withIndex().associate { (index, key) -> key to index }
        practiceQuestions = parsed.toMutableList()
        practiceQuestionSessionKeys = snapshot.sessionKeys
        practiceMode = normalizePracticeMode(snapshot.practiceMode)
        practiceSourceLabel = snapshot.sourceLabel
        practiceSessionScopeType = snapshot.scopeType
        practiceSessionScopeName = snapshot.scopeName
        practiceBatchGroupSize = snapshot.batchGroupSize.coerceIn(1, parsed.size)
        practiceBatchSubmitted = snapshot.batchSubmitted
        practiceBatchGroupStartIndex = snapshot.batchGroupStartIndex.coerceIn(0, parsed.lastIndex)
        practiceOptionShuffleSeed = if (snapshot.shuffleSeed > 0L) snapshot.shuffleSeed else System.currentTimeMillis()
        practiceStartedAt = snapshot.startedAt
        practiceSessionResults.clear()
        practiceAnswerResults.clear()
        practiceDraftAnswers.clear()
        practiceQuestionBankIds.clear()
        snapshot.sessionKeys.forEach { key ->
            key.substringBefore('#').takeIf { it.isNotBlank() }?.let { practiceQuestionBankIds[key] = it }
        }
        snapshot.answers.forEach { (key, answer) ->
            val question = indexByKey[key]?.let { parsed.getOrNull(it) } ?: return@forEach
            practiceAnswerResults[key] = StudyQuestionResult(
                question = question,
                userAnswer = answer.userAnswer,
                userBlankAnswers = answer.userBlankAnswers,
                correct = answer.correct,
                answerText = answer.answerText,
                earnedScore = answer.earnedScore,
                maxScore = answer.maxScore,
                autoScored = answer.autoScored,
                sourceBankId = answer.sourceBankId,
                sourceBankName = answer.sourceBankName
            )
            practiceSessionResults[key] = answer.correct
        }
        snapshot.drafts.forEach { (key, draft) -> practiceDraftAnswers[key] = draft }

        // 即时反馈+顺序模式必须重排；分组练习不动，避免打乱批次边界
        val isBatchPractice = practiceMode == PRACTICE_MODE_BATCH
        if (!isBatchPractice && practiceQuestions.size == practiceQuestionSessionKeys.size) {
            val restoreKey = practiceQuestionSessionKeys.getOrNull(practiceIndex)
            val pairs = practiceQuestions.zip(practiceQuestionSessionKeys)
                .sortedBy { typeRankOf(it.first) }
            val sortedKeys = pairs.map { it.second }
            if (sortedKeys != practiceQuestionSessionKeys) {
                practiceQuestions = pairs.map { it.first }.toMutableList()
                practiceQuestionSessionKeys = sortedKeys
                practiceIndex = restoreKey?.let { sortedKeys.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            }
        }
        practiceSequentialBankId = snapshot.sequentialBankId
        practiceSequentialStartIndex = snapshot.sequentialStartIndex
        practiceSequentialUsesReciteProgress = snapshot.sequentialUsesRecite
        practiceSequentialNextIndexAfterComplete = snapshot.sequentialNextIndex
        practiceRestoredFromSnapshot = true
        practiceLastResult = null
        restorePracticeSelectionForCurrentQuestion()
        return true
    }

    /** 放弃上次进度：清掉快照并回到开始页。 */
    fun abandonSavedPracticeSession() {
        discardSavedPracticeSession()
        resetPracticeState()
        practiceRestoredFromSnapshot = false
        _retainedPracticeSession = null
    }

    /**
     * 答题即落盘：每答一题就把本场记录更新一次。
     * 这样无论是按返回、切 Tab、回桌面还是被系统回收，已答内容都已在 studyRecords 里。
     * 同一场用 practiceStartedAt 作 id 基，天然幂等（重复调用只更新不新增）。
     */
    private fun upsertPracticeRecordSnapshot() {
        val startedAt = practiceStartedAt ?: return
        if (practiceQuestions.isEmpty()) return
        val orderedResults = practiceQuestions.indices.mapNotNull { index ->
            practiceSessionKeyAt(index)?.let { key -> practiceAnswerResults[key] }
        }
        val draftAnswered = practiceQuestions.indices.count { index ->
            practiceSessionKeyAt(index)?.let { key -> practiceDraftAnswers[key]?.isNotEmpty() } == true
        }
        val answered = if (orderedResults.isNotEmpty()) orderedResults.size else draftAnswered
        if (answered == 0) return
        val now = System.currentTimeMillis()
        val correctCount = orderedResults.count { it.autoScored && it.correct }
        val involvedBankIds = practiceQuestionSessionKeys.mapNotNull { practiceQuestionBankIds[it] }.distinct()
        val isGroupSession = practiceSessionScopeType == PRACTICE_SCOPE_GROUP
        val recordBank = if (isGroupSession) null else involvedBankIds.singleOrNull()?.let { bankId -> banks.firstOrNull { it.id == bankId } }
        val recordSource = when (practiceSourceLabel) {
            "错题本" -> "错题练习"
            "今日复习" -> "今日复习"
            "收藏夹" -> "收藏练习"
            else -> "练习"
        }
        val record = StudyRecord(
            id = "practice_${startedAt}",
            bankId = recordBank?.id,
            bankName = if (isGroupSession) {
                practiceSessionScopeName ?: practiceSourceLabel.ifBlank { "分组练习" }
            } else {
                recordBank?.name ?: practiceSessionScopeName ?: practiceSourceLabel.ifBlank { "未命名题库" }
            },
            source = recordSource,
            title = if (practiceSessionScopeType == PRACTICE_SCOPE_GROUP) "${practiceSessionScopeName.orEmpty()} · 分组练习" else practiceSourceLabel.ifBlank { "练习记录" },
            total = answered,
            correct = correctCount,
            timestamp = now,
            durationSeconds = ((now - startedAt) / 1000L).toInt().coerceAtLeast(0),
            autoSubmitted = false,
            startedAt = startedAt,
            questionResults = orderedResults,
            scopeType = practiceSessionScopeType,
            scopeName = practiceSessionScopeName
        )
        val existingIndex = studyRecords.indexOfFirst { it.id == record.id }
        if (existingIndex >= 0) studyRecords[existingIndex] = record else studyRecords.add(0, record)
        markContentDirty(KEY_STUDY_RECORDS)
        persist()
    }

    private fun finishPracticeSessionIfNeeded(advanceSequentialProgress: Boolean = false) {
        val draftAnsweredCount = practiceQuestions.indices.count { index ->
            practiceSessionKeyAt(index)?.let { practiceDraftAnswers[it]?.isNotEmpty() } == true
        }
        if (practiceQuestions.isEmpty()) return
        if (practiceAnswerResults.isEmpty() && draftAnsweredCount == 0) return
        val now = System.currentTimeMillis()
        val startedAt = practiceStartedAt ?: now
        val orderedResults = practiceQuestions.indices.mapNotNull { index -> practiceSessionKeyAt(index)?.let { practiceAnswerResults[it] } }
        if (orderedResults.isEmpty() && draftAnsweredCount == 0) return
        val answeredCount = if (orderedResults.isNotEmpty()) orderedResults.size else draftAnsweredCount
        val correctCount = orderedResults.count { it.autoScored && it.correct }
        val involvedBankIds = practiceQuestionSessionKeys.mapNotNull { practiceQuestionBankIds[it] }.distinct()
        val isGroupSession = practiceSessionScopeType == PRACTICE_SCOPE_GROUP
        val recordBank = if (isGroupSession) null else involvedBankIds.singleOrNull()?.let { bankId -> banks.firstOrNull { it.id == bankId } }
        val recordSource = when (practiceSourceLabel) {
            "错题本" -> "错题练习"
            "今日复习" -> "今日复习"
            "收藏夹" -> "收藏练习"
            else -> "练习"
        }
        studyRecords.removeAll { it.id == "practice_${startedAt}" }
        studyRecords.add(
            0,
            StudyRecord(
                id = "practice_${startedAt}",
                bankId = recordBank?.id,
                bankName = if (isGroupSession) {
                    practiceSessionScopeName ?: practiceSourceLabel.ifBlank { "分组练习" }
                } else {
                    recordBank?.name ?: practiceSessionScopeName ?: practiceSourceLabel.ifBlank { "未命名题库" }
                },
                source = recordSource,
                title = if (practiceSessionScopeType == PRACTICE_SCOPE_GROUP) "${practiceSessionScopeName.orEmpty()} · 分组练习" else practiceSourceLabel.ifBlank { "练习记录" },
                total = answeredCount,
                correct = correctCount,
                timestamp = now,
                durationSeconds = ((now - startedAt) / 1000L).toInt().coerceAtLeast(0),
                autoSubmitted = false,
                startedAt = startedAt,
                questionResults = orderedResults,
                scopeType = practiceSessionScopeType,
                scopeName = practiceSessionScopeName
            )
        )
        pruneStudyRecords()
        markContentDirty(KEY_STUDY_RECORDS)
        if (advanceSequentialProgress) {
            advanceSequentialProgressAfterComplete()
        }
        persist()
    }

    private fun advanceSequentialProgressAfterComplete() {
        val bankId = practiceSequentialBankId ?: return
        val nextIndex = practiceSequentialNextIndexAfterComplete ?: return
        val progress = if (practiceSequentialUsesReciteProgress) practiceReciteSequentialProgress else practiceSequentialProgress
        progress[bankId] = nextIndex.coerceAtLeast(0)
        markContentDirty(KEY_PRACTICE_SEQUENTIAL_PROGRESS, KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)
    }

    private fun resetPracticeState() {
        practiceQuestions = emptyList()
        practiceSourceLabel = "当前题库"
        practiceIndex = 0
        selectedAnswer = emptyList()
        practiceLastResult = null
        practiceMode = PRACTICE_MODE_INSTANT
        practiceBatchSubmitted = false
        practiceBatchGroupSize = 10
        practiceBatchGroupStartIndex = 0
        practiceSessionResults.clear()
        practiceAnswerResults.clear()
        practiceDraftAnswers.clear()
        practiceQuestionBankIds.clear()
        practiceQuestionSessionKeys = emptyList()
        practiceOptionShuffleSeed = System.currentTimeMillis()
        practiceStartedAt = null
        practiceSessionScopeType = null
        practiceSessionScopeName = null
        practiceSequentialBankId = null
        practiceSequentialStartIndex = null
        practiceSequentialUsesReciteProgress = false
        practiceSequentialNextIndexAfterComplete = null
        _retainedPracticeSession = null
    }

    private fun restorePracticeSelectionForCurrentQuestion() {
        val question = currentPracticeQuestion()
        selectedAnswer = when {
            question == null -> emptyList()
            practiceMode == PRACTICE_MODE_BATCH && !practiceBatchSubmitted -> currentPracticeSessionKey()?.let { practiceDraftAnswers[it].orEmpty() }.orEmpty()
            question != null -> currentPracticeSessionKey()?.let { practiceAnswerResults[it]?.userAnswer.orEmpty() }.orEmpty()
            else -> emptyList()
        }
        practiceLastResult = if (question != null && practiceMode == PRACTICE_MODE_BATCH && practiceBatchSubmitted) {
            currentPracticeSessionKey()?.let { practiceAnswerResults[it] }?.let { result ->
                QuestionCheckResult(
                    question = question,
                    userAnswer = result.userAnswer,
                    userBlankAnswers = result.userBlankAnswers,
                    correct = result.correct,
                    answerText = result.answerText,
                    autoScored = result.autoScored
                )
            }
        } else {
            null
        }
    }


    fun objectiveQuestionTypes(): Set<QuestionType> = setOf(
        QuestionType.SINGLE,
        QuestionType.MULTIPLE,
        QuestionType.JUDGE,
        QuestionType.CLOZE
    )

    fun questionTypeCounts(questions: List<Question> = activePracticePoolQuestions()): Map<QuestionType, Int> {
        return QuestionType.values().associateWith { type -> questions.count { it.type == type } }
    }

    /** 按题型优先级排序：SINGLE→MULTIPLE→其他(JUDGE/CLOZE/BLANK)→SHORT，未知给9。
     *  稳定排序，同类型内部保持原有相对顺序。
     *  供测试访问（internal）。
     */
    internal val QUESTION_TYPE_RANK: Map<QuestionType, Int> = mapOf(
        QuestionType.SINGLE to 0,
        QuestionType.JUDGE to 15,
        QuestionType.MULTIPLE to 20,
        QuestionType.CLOZE to 30,
        QuestionType.BLANK to 35,
        QuestionType.SHORT to 40
    )

    /** 「(N-M题共用备选答案)」B 型题题干标记，特征与 PracticeScreen.SHARED_ANSWER_RANGE_REGEX 一致（此处只读，不改该文件）。 */
    private val B_TYPE_SHARED_ANSWER_REGEX = Regex("[（(]\\s*(\\d+)\\s*[-–~]\\s*(\\d+)\\s*题共用备选答案\\s*[）)]")

    /** B 型题排序优先级：落在 SINGLE(0) 与 MULTIPLE(20) 之间，带间隔编号便于后续插入题型。 */
    private const val B_TYPE_SHARED_ANSWER_RANK = 10

    private fun typeRankOf(q: Question): Int =
        if (q.type == QuestionType.SINGLE && B_TYPE_SHARED_ANSWER_REGEX.find(q.question) != null) B_TYPE_SHARED_ANSWER_RANK
        else QUESTION_TYPE_RANK[q.type] ?: 9

    internal fun <T> sortByTypeRank(items: List<T>, questionOf: (T) -> Question): List<T> =
        items.sortedBy { typeRankOf(questionOf(it)) }

    fun practiceAnsweredCount(): Int = practiceSessionResults.size

    fun practiceAutoScoredAnsweredCount(): Int = practiceAnswerResults.values.count { it.autoScored }

    fun practiceCorrectCount(): Int = practiceAnswerResults.values.count { it.autoScored && it.correct }

    private data class QuestionIdRepair(
        val original: Question,
        val repaired: Question
    )

    private data class BankQuestionIdRepair(
        val bank: QuizBank,
        val repairs: List<QuestionIdRepair>,
        val affectedLegacyIds: Set<String>,
        val idChanged: Boolean
    )

    private fun sanitizeBank(bank: QuizBank): QuizBank {
        return sanitizeBankWithQuestionIdRepair(bank).bank
    }

    private fun sanitizeBankWithoutQuestionIdRepair(bank: QuizBank): QuizBank {
        return bank.copy(
            name = bank.name.ifBlank { "未命名题库" },
            groupName = normalizeBankGroupName(bank.groupName),
            questions = bank.questions.map(::sanitizeQuestion)
        )
    }

    private fun sanitizeBankWithQuestionIdRepair(bank: QuizBank): BankQuestionIdRepair {
        val cleanQuestions = bank.questions.map(::sanitizeQuestion)
        val idCounts = cleanQuestions.groupingBy { it.id }.eachCount()
        val affectedLegacyIds = idCounts
            .filter { (id, count) -> id.isBlank() || count > 1 }
            .keys
        val usedIds = mutableSetOf<String>()
        val repairs = bank.questions.zip(cleanQuestions).map { (originalQuestion, cleanQuestion) ->
            val repairedId = if (cleanQuestion.id.isNotBlank() && usedIds.add(cleanQuestion.id)) {
                cleanQuestion.id
            } else {
                generateUniqueQuestionId(usedIds)
            }
            val repairedQuestion = if (repairedId == cleanQuestion.id) cleanQuestion else cleanQuestion.copy(id = repairedId)
            QuestionIdRepair(
                original = originalQuestion,
                repaired = repairedQuestion
            )
        }
        val repairedBank = bank.copy(
            name = bank.name.ifBlank { "未命名题库" },
            groupName = normalizeBankGroupName(bank.groupName),
            questions = repairs.map { it.repaired }
        )
        return BankQuestionIdRepair(
            bank = repairedBank,
            repairs = repairs,
            affectedLegacyIds = affectedLegacyIds,
            idChanged = affectedLegacyIds.isNotEmpty()
        )
    }

    private fun generateUniqueQuestionId(usedIds: MutableSet<String>): String {
        while (true) {
            val candidate = UUID.randomUUID().toString()
            if (usedIds.add(candidate)) return candidate
        }
    }

    private fun questionMigrationFingerprint(question: Question): String {
        fun normalize(value: String): String {
            return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .replace(Regex("""\s+"""), " ")
                .trim()
                .lowercase(Locale.ROOT)
        }
        return listOf(
            normalize(question.number),
            question.type.name,
            normalize(displayQuestionText(question)),
            question.options.joinToString("|") { option -> "${normalize(option.key)}:${normalize(option.text)}" },
            question.answer.joinToString("|") { normalize(it) },
            question.blankAnswers.joinToString("||") { answers -> answers.joinToString("|") { normalize(it) } },
            normalize(question.category),
            question.images.sortedBy { it.order }.joinToString("|") { image ->
                listOf(image.order.toString(), normalize(image.sourceName), image.width.orEmptyText(), image.height.orEmptyText())
                    .joinToString(":")
            }
        ).joinToString("#")
    }

    private fun Int?.orEmptyText(): String = this?.toString().orEmpty()

    private fun resolveRepairedQuestion(
        reference: Question,
        repair: BankQuestionIdRepair?
    ): Question? {
        if (repair == null) return null
        if (reference.id.isNotBlank() && reference.id !in repair.affectedLegacyIds) return null
        val sameLegacyId = repair.repairs.filter { item -> item.original.id == reference.id }
        val candidates = sameLegacyId.ifEmpty { repair.repairs }
        val fingerprint = questionMigrationFingerprint(reference)
        val exactMatches = candidates.filter { item -> questionMigrationFingerprint(item.original) == fingerprint }
        if (exactMatches.isNotEmpty()) return exactMatches.first().repaired

        val normalizedStem = Normalizer.normalize(reference.question, Normalizer.Form.NFKC).trim()
        if (normalizedStem.isNotBlank()) {
            val stemMatches = candidates.filter { item ->
                item.original.type == reference.type &&
                    Normalizer.normalize(item.original.question, Normalizer.Form.NFKC).trim() == normalizedStem
            }
            if (stemMatches.size == 1) return stemMatches.single().repaired
        }

        if (reference.number.isNotBlank()) {
            val numberMatches = candidates.filter { item ->
                item.original.type == reference.type && item.original.number.trim() == reference.number.trim()
            }
            if (numberMatches.size == 1) return numberMatches.single().repaired
        }

        if (reference.id.isNotBlank()) {
            repair.repairs.firstOrNull { item -> item.repaired.id == reference.id }?.let { return it.repaired }
            if (sameLegacyId.isNotEmpty()) return sameLegacyId.first().repaired
        }
        return null
    }

    private fun resolveRepairedQuestionByLegacyId(
        legacyId: String,
        repair: BankQuestionIdRepair?
    ): Question? {
        if (repair == null || legacyId !in repair.affectedLegacyIds) return null
        return repair.repairs.firstOrNull { item -> item.original.id == legacyId }?.repaired
    }

    private fun migrateWrongEntriesForQuestionIdRepair(
        entries: List<WrongQuestionEntry>,
        repairsByBankId: Map<String, BankQuestionIdRepair>
    ): List<WrongQuestionEntry> {
        return entries.map { entry ->
            val repair = repairsByBankId[entry.bankId] ?: return@map entry
            val repairedQuestion = resolveRepairedQuestion(entry.question, repair) ?: return@map entry
            entry.copy(
                bankName = repair.bank.name,
                question = repairedQuestion
            )
        }
    }

    private fun migrateFavoriteEntriesForQuestionIdRepair(
        entries: List<FavoriteQuestionEntry>,
        repairsByBankId: Map<String, BankQuestionIdRepair>
    ): List<FavoriteQuestionEntry> {
        return entries.map { entry ->
            val repair = repairsByBankId[entry.bankId] ?: return@map entry
            val repairedQuestion = resolveRepairedQuestion(entry.question, repair) ?: return@map entry
            entry.copy(
                bankName = repair.bank.name,
                question = repairedQuestion
            )
        }
    }

    private fun migrateStudyRecordsForQuestionIdRepair(
        records: List<StudyRecord>,
        repairsByBankId: Map<String, BankQuestionIdRepair>
    ): List<StudyRecord> {
        return records.map recordLoop@ { record ->
            val migratedResults = record.questionResults.map resultLoop@ { result ->
                val sourceBankId = result.sourceBankId ?: record.bankId
                val repair = sourceBankId?.let { repairsByBankId[it] } ?: return@resultLoop result
                val repairedQuestion = resolveRepairedQuestion(result.question, repair) ?: return@resultLoop result
                result.copy(
                    question = repairedQuestion,
                    sourceBankId = result.sourceBankId ?: repair.bank.id,
                    sourceBankName = result.sourceBankName?.takeIf { it.isNotBlank() } ?: repair.bank.name
                )
            }
            if (migratedResults == record.questionResults) record else record.copy(questionResults = migratedResults)
        }
    }

    private fun migrateSlashedEntriesForQuestionIdRepair(
        entries: List<SlashedQuestionEntry>,
        repairsByBankId: Map<String, BankQuestionIdRepair>
    ): List<SlashedQuestionEntry> {
        return entries.map { entry ->
            val repair = repairsByBankId[entry.bankId] ?: return@map entry
            val candidates = repair.repairs.filter { item ->
                item.original.id in repair.affectedLegacyIds && questionKey(item.original) == entry.questionKey
            }
            val repairedQuestion = when {
                candidates.size == 1 -> candidates.single().repaired
                candidates.isNotEmpty() && candidates.first().repaired.id == entry.questionKey -> candidates.first().repaired
                else -> null
            } ?: return@map entry
            entry.copy(questionKey = repairedQuestion.id)
        }
    }

    private fun sanitizeWrongEntry(entry: WrongQuestionEntry): WrongQuestionEntry {
        val normalizedStatus = WrongStatus.normalize(entry.status)
        val normalizedReviewRightCount = entry.reviewRightCount.coerceAtLeast(0)
        val normalizedStreakCorrectCount = entry.streakCorrectCount.coerceAtLeast(0)
        val sanitizedStatus = when {
            normalizedStatus == WrongStatus.MASTERED.label -> WrongStatus.MASTERED.label
            isWrongEntryMastered(normalizedReviewRightCount, normalizedStreakCorrectCount) -> WrongStatus.MASTERED.label
            else -> normalizedStatus
        }
        return entry.copy(
            question = sanitizeQuestion(entry.question),
            wrongCount = entry.wrongCount.coerceAtLeast(0),
            rightCount = entry.rightCount.coerceAtLeast(0),
            reviewRightCount = if (sanitizedStatus == WrongStatus.MASTERED.label && normalizedReviewRightCount == 0 && normalizedStreakCorrectCount == 0) 2 else normalizedReviewRightCount,
            streakCorrectCount = if (sanitizedStatus == WrongStatus.MASTERED.label && normalizedReviewRightCount == 0 && normalizedStreakCorrectCount == 0) 2 else normalizedStreakCorrectCount,
            lastWrongAt = if (entry.lastWrongAt > 0L) entry.lastWrongAt else entry.timestamp,
            status = sanitizedStatus,
            lastReviewedAt = entry.lastReviewedAt?.takeIf { it > 0L },
            nextReviewAt = entry.nextReviewAt?.takeIf { it > 0L },
            reviewLevel = entry.reviewLevel.coerceIn(0, 5)
        )
    }

    private fun sanitizeSlashedEntries(entries: List<SlashedQuestionEntry>, banks: List<QuizBank>): List<SlashedQuestionEntry> {
        val validKeysByBank = banks.associate { bank -> bank.id to bank.questions.map(::questionKey).toSet() }
        return entries
            .filter { entry -> entry.questionKey.isNotBlank() && validKeysByBank[entry.bankId]?.contains(entry.questionKey) == true }
            .distinctBy { it.bankId + "#" + it.questionKey }
    }

    private fun sanitizeFavoriteEntry(entry: FavoriteQuestionEntry): FavoriteQuestionEntry {
        return entry.copy(
            question = sanitizeQuestion(entry.question),
            favoritedAt = entry.favoritedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
    }

    private fun sanitizeFavoriteEntries(entries: List<FavoriteQuestionEntry>): List<FavoriteQuestionEntry> {
        // An embedded favorite snapshot remains usable after its source bank was removed.
        return entries
            .filter { entry -> entry.bankId.isNotBlank() && entry.question.id.isNotBlank() }
            .map(::sanitizeFavoriteEntry)
            .distinctBy { it.bankId + "#" + it.question.id }
    }

    private fun sanitizeSequentialProgress(progress: Map<String, Int>, banks: List<QuizBank>): Map<String, Int> {
        val bankById = banks.associateBy { it.id }
        val groups = banks.groupBy { normalizeBankGroupName(it.groupName) }
        return progress.mapNotNull { (rawKey, index) ->
            when {
                rawKey.startsWith("BANK:") -> {
                    val bankId = rawKey.removePrefix("BANK:")
                    val bank = bankById[bankId] ?: return@mapNotNull null
                    if (bank.questions.isEmpty()) return@mapNotNull null
                    rawKey to index.coerceIn(0, bank.questions.lastIndex)
                }
                rawKey.startsWith("GROUP:") -> {
                    val groupName = normalizeBankGroupName(rawKey.removePrefix("GROUP:"))
                    val total = groups[groupName].orEmpty().sumOf { it.questions.size }
                    if (total <= 0) return@mapNotNull null
                    "GROUP:$groupName" to index.coerceIn(0, total - 1)
                }
                else -> {
                    val bank = bankById[rawKey] ?: return@mapNotNull null
                    if (bank.questions.isEmpty()) return@mapNotNull null
                    "BANK:${bank.id}" to index.coerceIn(0, bank.questions.lastIndex)
                }
            }
        }.toMap()
    }

    private fun questionKey(question: Question): String {
        return question.id.ifBlank {
            listOf(
                question.type.name,
                displayQuestionText(question).trim(),
                question.options.joinToString("|") { option -> "${option.key}:${option.text}" },
                question.answer.joinToString("|"),
                question.blankAnswers.joinToString("||") { it.joinToString("|") }
            ).joinToString("#").lowercase(Locale.ROOT)
        }
    }

    private fun sanitizeQuestion(question: Question): Question {
        val blankSanitized = MultiBlankSupport.sanitizeQuestion(question)
        val cleanQuestion = stripEmbeddedAnswerBracket(blankSanitized.question, blankSanitized.answer)
        return if (cleanQuestion == blankSanitized.question) blankSanitized else blankSanitized.copy(question = cleanQuestion, sharedGroup = question.sharedGroup)
    }

    // Compiled once per JVM: sanitize runs per question (5k+ questions at import/migration), so these
    // must never be rebuilt inside the per-question path.
    private val embeddedAnswerBracketRegex = Regex(
        """[（(]\s*([A-Ha-h]{1,8}|正确|错误|对|错|是|否|√|×|True|False)\s*[）)]""",
        RegexOption.IGNORE_CASE
    )
    private val spaceBeforePunctuationRegex = Regex("""\s+([?？。；;，,])""")
    private val whitespaceRunRegex = Regex("""\s+""")
    private val objectiveKeyRegex = Regex("""^[A-H]{1,8}$""")

    private fun stripEmbeddedAnswerBracket(stem: String, answer: List<String>): String {
        if (stem.isBlank() || answer.isEmpty()) return stem
        val expected = answer.flatMap(::answerToObjectiveKeys).filter { it.isNotBlank() }.sorted()
        if (expected.isEmpty()) return stem

        val match = embeddedAnswerBracketRegex.findAll(stem).toList().asReversed().firstOrNull { hit ->
            embeddedAnswerToKeys(hit.groupValues[1]) == expected
        } ?: return stem

        return stem.removeRange(match.range)
            .replace(spaceBeforePunctuationRegex, "$1")
            .replace(whitespaceRunRegex, " ")
            .trim()
            .trimEnd('，', ',', '；', ';', ':', '：')
            .trim()
    }

    private fun embeddedAnswerToKeys(raw: String): List<String> {
        return answerToObjectiveKeys(raw)
    }

    private fun answerToObjectiveKeys(raw: String): List<String> {
        val value = raw.trim().uppercase()
        return when {
            value.matches(objectiveKeyRegex) -> value.map { it.toString() }.distinct().sorted()
            value in listOf("正确", "对", "是", "√", "TRUE", "T") -> listOf("A")
            value in listOf("错误", "错", "否", "×", "X", "FALSE", "F") -> listOf("B")
            else -> emptyList()
        }
    }

    private fun normalizeJudgeAnswersForCompare(answer: List<String>): List<String> {
        return answer.flatMap(::answerToObjectiveKeys).distinct().sorted()
    }

    private fun scoreForExamQuestion(question: Question): Double {
        question.score?.let { return it }
        val unit = examTypeScores[question.type] ?: defaultExamTypeScores()[question.type] ?: 1.0
        return if (question.type == QuestionType.CLOZE) unit * question.clozeItems.size else unit
    }

    private fun defaultExamTypeScores(): Map<QuestionType, Double> = mapOf(
        QuestionType.SINGLE to 1.0,
        QuestionType.MULTIPLE to 2.0,
        QuestionType.JUDGE to 1.0,
        QuestionType.CLOZE to 1.0,
        QuestionType.BLANK to 2.0,
        QuestionType.SHORT to 5.0
    )

    private fun evaluateQuestion(
        question: Question,
        userAnswer: List<String>,
        temporaryReferenceAnswer: List<String>? = null,
        temporaryReferenceAnswerText: String? = null,
        skipAutoScoreWhenReferenceMissing: Boolean = false
    ): QuestionCheckResult {
        val structuredBlank = MultiBlankSupport.hasStructuredAnswers(question)
        val normalizedUserAnswer = if (question.type == QuestionType.CLOZE) {
            ClozeSupport.padAnswers(userAnswer, question.clozeItems.size)
        } else if (structuredBlank) {
            MultiBlankSupport.padUserAnswers(userAnswer, question.blankAnswers.size)
        } else if (question.type == QuestionType.SHORT) {
            userAnswer.map(::normalizeJsonAnswerText).filter { it.isNotBlank() }
        } else {
            userAnswer.map { it.trim() }.filter { it.isNotBlank() }
        }
        val referenceAnswer = temporaryReferenceAnswer
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?: effectiveCorrectAnswers(question)
        val hasReferenceAnswer = if (question.type == QuestionType.CLOZE) {
            ClozeSupport.hasCompleteReference(question)
        } else if (structuredBlank && temporaryReferenceAnswer == null) {
            question.blankAnswers.any { group -> group.any { it.isNotBlank() } }
        } else {
            referenceAnswer.isNotEmpty()
        }
        val answerText = if (question.type == QuestionType.CLOZE) {
            ClozeSupport.answerSummary(question, normalizedUserAnswer)
        } else temporaryReferenceAnswerText?.trim()?.takeIf { it.isNotBlank() } ?: if (structuredBlank) {
            MultiBlankSupport.expectedAnswerText(question.blankAnswers)
        } else {
            referenceAnswer
                .joinToString(if (question.type == QuestionType.SHORT) "\n\n" else " / ")
                .ifBlank { "未识别答案" }
        }
        val correct = when (question.type) {
            QuestionType.SINGLE,
            QuestionType.MULTIPLE,
            QuestionType.JUDGE -> hasReferenceAnswer &&
                normalizeJudgeAnswersForCompare(normalizedUserAnswer) == normalizeJudgeAnswersForCompare(referenceAnswer) &&
                normalizedUserAnswer.isNotEmpty()
            QuestionType.CLOZE -> hasReferenceAnswer &&
                ClozeSupport.correctCount(question, normalizedUserAnswer) == question.clozeItems.size &&
                ClozeSupport.allAnswered(question, normalizedUserAnswer)
            QuestionType.BLANK -> if (!hasReferenceAnswer) {
                false
            } else if (structuredBlank && temporaryReferenceAnswer == null) {
                isStructuredBlankAnswerCorrect(
                    userAnswers = normalizedUserAnswer,
                    acceptedAnswers = question.blankAnswers
                )
            } else {
                isBlankAnswerCorrect(
                    userAnswer = normalizedUserAnswer.joinToString(" "),
                    acceptedAnswers = referenceAnswer
                )
            }
            QuestionType.SHORT -> false
        }

        return QuestionCheckResult(
            question = question,
            userAnswer = normalizedUserAnswer,
            userBlankAnswers = if (structuredBlank) normalizedUserAnswer else emptyList(),
            correct = correct,
            answerText = answerText,
            autoScored = isAutoScoredQuestionType(question.type) &&
                (hasReferenceAnswer || (question.type != QuestionType.CLOZE && !skipAutoScoreWhenReferenceMissing))
        )
    }

    private fun isAutoScoredQuestionType(type: QuestionType): Boolean {
        return type == QuestionType.SINGLE ||
            type == QuestionType.MULTIPLE ||
            type == QuestionType.JUDGE ||
            type == QuestionType.CLOZE ||
            type == QuestionType.BLANK
    }


    private fun isStructuredBlankAnswerCorrect(
        userAnswers: List<String>,
        acceptedAnswers: List<List<String>>
    ): Boolean {
        if (acceptedAnswers.isEmpty() || userAnswers.size != acceptedAnswers.size) return false
        return acceptedAnswers.indices.all { index ->
            val user = normalizeBlankAnswer(userAnswers[index])
            if (user.isBlank()) return@all false
            acceptedAnswers[index]
                .map(::normalizeBlankAnswer)
                .filter { it.isNotBlank() }
                .any { it == user }
        }
    }

    private fun isBlankAnswerCorrect(userAnswer: String, acceptedAnswers: List<String>): Boolean {
        val normalizedUserAnswer = normalizeBlankAnswer(userAnswer)
        if (normalizedUserAnswer.isBlank()) return false
        return acceptedAnswers
            .flatMap(::splitAcceptedBlankAnswers)
            .map(::normalizeBlankAnswer)
            .filter { it.isNotBlank() }
            .any { it == normalizedUserAnswer }
    }

    private fun splitAcceptedBlankAnswers(answer: String): List<String> {
        return answer
            .split("/", "／", "|", "｜")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf(answer.trim()) }
    }

    private fun normalizeBlankAnswer(value: String): String {
        val compactAnswer = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .trim()
            .lowercase(Locale.ROOT)
            .replace('，', ',')
            .replace('。', '.')
            .replace('；', ';')
            .replace('：', ':')
            .replace('（', '(')
            .replace('）', ')')
            .replace('！', '!')
            .replace('？', '?')
            .replace(Regex("[\\s　]+"), "")

        return compactAnswer.trim { it in blankAnswerBoundaryPunctuation }
    }

    private val blankAnswerBoundaryPunctuation = setOf('.', ',', ';', ':', '!', '?', '。', '，', '；', '：', '！', '？', '、')

    private fun recordPracticeResult(bank: QuizBank?, question: Question, result: QuestionCheckResult) {
        markContentDirty(KEY_STUDY_RECORDS)
        studyRecords.add(
            0,
            StudyRecord(
                id = "practice_${question.id}_${System.currentTimeMillis()}",
                bankId = bank?.id,
                bankName = bank?.name ?: "未命名题库",
                source = "练习",
                title = displayQuestionText(question).take(24),
                total = 1,
                correct = if (result.correct) 1 else 0,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun addWrongQuestion(
        bank: QuizBank?,
        question: Question,
        userAnswer: List<String>,
        source: String
    ) {
        // 双写：答错事件先落盘，再推进错题本的累计字段。
        recordAnswerEvent(bank, question, correct = false, source = source)
        val bankId = bank?.id ?: return
        val bankName = bank.name
        val now = System.currentTimeMillis()
        markContentDirty(KEY_WRONG_BOOK)
        val index = wrongBook.indexOfFirst { it.bankId == bankId && it.question.id == question.id }
        if (index >= 0) {
            val current = wrongBook[index]
            val nextWrongCount = current.wrongCount + 1
            wrongBook[index] = current.copy(
                bankName = bankName,
                question = selfContainedQuestion(question),
                lastAnswer = userAnswer,
                source = source,
                timestamp = now,
                wrongCount = nextWrongCount,
                reviewRightCount = 0,
                streakCorrectCount = 0,
                lastWrongAt = now,
                status = WrongStatus.NOT_MASTERED.label,
                lastReviewedAt = now,
                nextReviewAt = nextDayStart(now),
                reviewLevel = 0
            )
        } else {
            wrongBook.add(
                0,
                WrongQuestionEntry(
                    bankId = bankId,
                    bankName = bankName,
                    question = selfContainedQuestion(question),
                    lastAnswer = userAnswer,
                    source = source,
                    timestamp = now,
                    wrongCount = 1,
                    rightCount = 0,
                    reviewRightCount = 0,
                    streakCorrectCount = 0,
                    lastWrongAt = now,
                    lastCorrectAt = null,
                    status = WrongStatus.NOT_MASTERED.label,
                    lastReviewedAt = now,
                    nextReviewAt = nextDayStart(now),
                    reviewLevel = 0
                )
            )
        }
    }

    /**
     * 学习记录裁剪：按 timestamp 倒序保留最近 [STUDY_RECORD_KEEP_RECENT] 条，
     * 再对每个题库保底它自己最近的 [STUDY_RECORD_KEEP_PER_BANK] 条，两者取并集，其余删除。
     * 没到上限时直接返回（每次练习结束都会调用，必须廉价）。
     */
    private fun pruneStudyRecords() {
        if (studyRecords.size <= STUDY_RECORD_KEEP_RECENT) return
        val ordered = studyRecords.withIndex().sortedByDescending { it.value.timestamp }
        val keepIndices = HashSet<Int>(STUDY_RECORD_KEEP_RECENT + STUDY_RECORD_KEEP_PER_BANK * 8)
        ordered.take(STUDY_RECORD_KEEP_RECENT).forEach { keepIndices.add(it.index) }
        ordered
            .filter { !it.value.bankId.isNullOrBlank() }
            .groupBy { it.value.bankId }
            .values
            .forEach { group -> group.take(STUDY_RECORD_KEEP_PER_BANK).forEach { keepIndices.add(it.index) } }
        if (keepIndices.size == studyRecords.size) return
        val kept = studyRecords.filterIndexed { index, _ -> keepIndices.contains(index) }
        studyRecords.clear()
        studyRecords.addAll(kept)
        markContentDirty(KEY_STUDY_RECORDS)
    }

    private fun markWrongQuestionRight(bank: QuizBank?, question: Question) {
        // 双写：答对也落事件。放在早退之前——不在错题本里的题答对了同样要记（旧字段覆盖不到）。
        recordAnswerEvent(bank, question, correct = true, source = "review")
        val bankId = bank?.id ?: return
        val index = wrongBook.indexOfFirst { it.bankId == bankId && it.question.id == question.id }
        if (index < 0) return
        val now = System.currentTimeMillis()
        val current = wrongBook[index]
        markContentDirty(KEY_WRONG_BOOK)
        val nextRightCount = current.rightCount + 1
        val nextReviewRightCount = current.reviewRightCount + 1
        val nextStreakCorrectCount = current.streakCorrectCount + 1
        val mastered = isWrongEntryMastered(nextReviewRightCount, nextStreakCorrectCount)
        val nextStatus = if (mastered) WrongStatus.MASTERED.label else WrongStatus.REVIEWING.label
        val nextReviewLevel = nextReviewLevelAfterCorrect(current, mastered)
        wrongBook[index] = current.copy(
            question = question,
            timestamp = now,
            rightCount = nextRightCount,
            reviewRightCount = nextReviewRightCount,
            streakCorrectCount = nextStreakCorrectCount,
            lastCorrectAt = now,
            status = nextStatus,
            lastReviewedAt = now,
            reviewLevel = nextReviewLevel,
            nextReviewAt = nextReviewTimeForLevel(now, nextReviewLevel)
        )
    }

    private fun isWrongEntryMastered(reviewRightCount: Int, streakCorrectCount: Int): Boolean {
        return streakCorrectCount >= 2
    }

    private fun clampGroupSequentialProgress(groupName: String) {
        // 组内题数需要真实题目体（占位库 questions 为空会算小）：只补全该分组。
        ensureBanksLoaded(groupBankIdsOf(groupName))
        val cleanGroup = normalizeBankGroupName(groupName)
        val key = "GROUP:$cleanGroup"
        val total = banks
            .filter { normalizeBankGroupName(it.groupName) == cleanGroup }
            .sumOf { bank -> bank.questions.count { question -> !isQuestionSlashed(bank.id, question) } }
        markContentDirty(KEY_PRACTICE_SEQUENTIAL_PROGRESS, KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)
        if (total <= 0) {
            practiceSequentialProgress.remove(key)
            practiceReciteSequentialProgress.remove(key)
        } else {
            if (practiceSequentialProgress.containsKey(key)) {
                practiceSequentialProgress[key] = (practiceSequentialProgress[key] ?: 0).coerceIn(0, total - 1)
            }
            if (practiceReciteSequentialProgress.containsKey(key)) {
                practiceReciteSequentialProgress[key] = (practiceReciteSequentialProgress[key] ?: 0).coerceIn(0, total - 1)
            }
        }
    }

    private fun normalizePracticeScopeType(value: String?): String {
        return if (value == PRACTICE_SCOPE_GROUP) PRACTICE_SCOPE_GROUP else PRACTICE_SCOPE_BANK
    }

    private fun ensureValidPracticeScope() {
        if (practiceScopeType == PRACTICE_SCOPE_GROUP) {
            val cleanGroup = normalizeBankGroupName(practiceScopeValue)
            if (banks.any { normalizeBankGroupName(it.groupName) == cleanGroup }) {
                practiceScopeValue = cleanGroup
                return
            }
        } else if (banks.any { it.id == practiceScopeValue }) {
            return
        }
        fallbackPracticeScopeToActiveBank()
    }

    private fun fallbackPracticeScopeToActiveBank() {
        val fallbackBank = activeBank()
        practiceScopeType = PRACTICE_SCOPE_BANK
        practiceScopeValue = fallbackBank?.id.orEmpty()
    }

    private fun normalizeWrongBookScopeMode(mode: String?): String {
        return when (mode) {
            WRONG_BOOK_SCOPE_CURRENT_BANK -> WRONG_BOOK_SCOPE_CURRENT_BANK
            WRONG_BOOK_SCOPE_ALL_BANKS -> WRONG_BOOK_SCOPE_ALL_BANKS
            else -> WRONG_BOOK_SCOPE_ALL_BANKS
        }
    }

    private fun defaultWrongBookTypeNames(): String = QuestionType.entries
        .map { it.name }
        .sorted()
        .joinToString(",")

    private fun normalizeRememberedWrongBookScopeKey(value: String?, availableBanks: List<QuizBank>): String {
        val normalized = value?.trim().orEmpty()
        if (normalized == "all") return "all"
        if (!normalized.startsWith("bank:")) return "all"
        val bankId = normalized.removePrefix("bank:")
        return normalized.takeIf { bankId.isNotBlank() && availableBanks.any { it.id == bankId } } ?: "all"
    }

    private fun normalizeRememberedWrongBookFilter(value: String?): String = when (value) {
        "MASTERED" -> "MASTERED"
        "ALL" -> "ALL"
        else -> "NOT_MASTERED"
    }

    private fun normalizeRememberedWrongBookSort(value: String?): String = when (value) {
        "WRONG_COUNT" -> "WRONG_COUNT"
        "MASTERY" -> "MASTERY"
        else -> "RECENT_WRONG"
    }

    private fun normalizeRememberedWrongBookTypeNames(value: String?): String {
        val raw = value ?: return defaultWrongBookTypeNames()
        return raw
            .split(',')
            .mapNotNull { name -> runCatching { QuestionType.valueOf(name.trim()) }.getOrNull() }
            .map { it.name }
            .distinct()
            .sorted()
            .joinToString(",")
    }

    private fun normalizeRememberedWrongBookReviewCountMode(value: String?): String = when (value) {
        "TEN" -> "TEN"
        "TWENTY" -> "TWENTY"
        "CUSTOM" -> "CUSTOM"
        else -> "ALL"
    }

    private fun resetRememberedWrongBookState() {
        rememberedWrongBookScopeKey = "all"
        rememberedWrongBookFilter = "NOT_MASTERED"
        rememberedWrongBookSort = "RECENT_WRONG"
        rememberedWrongBookTypeNames = defaultWrongBookTypeNames()
        rememberedWrongBookReviewCountMode = "ALL"
        rememberedWrongBookCustomCount = 10
    }

    private fun persistWrongBookRememberedStatePreferences() {
        val context = appContext ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REMEMBER_WRONG_BOOK_STATE, rememberWrongBookStateEnabled)
            .putString(KEY_WRONG_BOOK_REMEMBERED_SCOPE_KEY, rememberedWrongBookScopeKey)
            .putString(KEY_WRONG_BOOK_REMEMBERED_FILTER, rememberedWrongBookFilter)
            .putString(KEY_WRONG_BOOK_REMEMBERED_SORT, rememberedWrongBookSort)
            .putString(KEY_WRONG_BOOK_REMEMBERED_TYPE_NAMES, rememberedWrongBookTypeNames)
            .putString(KEY_WRONG_BOOK_REMEMBERED_REVIEW_COUNT_MODE, rememberedWrongBookReviewCountMode)
            .putInt(KEY_WRONG_BOOK_REMEMBERED_CUSTOM_COUNT, rememberedWrongBookCustomCount)
            .apply()
    }

    private fun currentPracticeWrongSource(): String {
        return when (practiceSourceLabel) {
            "错题本" -> "错题练习"
            "今日复习" -> "今日复习"
            "收藏夹" -> "收藏练习"
            else -> "练习"
        }
    }

    private fun bankForPracticeIndex(index: Int): QuizBank? {
        val sessionKey = practiceSessionKeyAt(index)
        val mappedBankId = sessionKey?.let { practiceQuestionBankIds[it] }
        return mappedBankId?.let { bankId -> banks.firstOrNull { it.id == bankId } } ?: activeBank()
    }

    private fun bankForPracticeQuestion(question: Question): QuizBank? {
        val index = practiceQuestions.indices.firstOrNull { practiceQuestions[it] === question }
            ?: practiceQuestions.indexOfFirst { it == question }.takeIf { it >= 0 }
        return index?.let(::bankForPracticeIndex) ?: activeBank()
    }

    private fun bankForExamQuestion(question: Question): QuizBank? {
        val mappedBankId = examQuestionBankIds[question.id]
        return mappedBankId?.let { bankId -> banks.firstOrNull { it.id == bankId } } ?: activeBank()
    }

    private fun isWrongEntryDueForSmartReview(entry: WrongQuestionEntry, now: Long): Boolean {
        val dueAt = entry.nextReviewAt ?: when (entry.status) {
            WrongStatus.MASTERED.label -> return false
            else -> startOfDay(now)
        }
        return dueAt <= now
    }

    private fun nextReviewLevelAfterCorrect(entry: WrongQuestionEntry, mastered: Boolean): Int {
        return if (mastered) {
            (entry.reviewLevel.coerceAtLeast(1) + 1).coerceIn(2, 5)
        } else {
            1
        }
    }

    private fun nextReviewTimeForLevel(now: Long, level: Int): Long {
        val days = when (level.coerceAtLeast(0)) {
            0, 1 -> 1
            2 -> 3
            3 -> 7
            4 -> 15
            else -> 30
        }
        return startOfDay(now) + days * DAY_MILLIS
    }

    private fun startOfDay(timestamp: Long): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = timestamp
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private fun nextDayStart(timestamp: Long): Long = startOfDay(timestamp) + DAY_MILLIS

    private fun normalizeBankGroupName(rawName: String?): String {
        return rawName?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_BANK_GROUP_NAME
    }

    private fun uniqueBankNameForRename(rawName: String, groupName: String, bankId: String): String {
        val cleanGroupName = normalizeBankGroupName(groupName)
        val baseName = rawName.ifBlank { "未命名题库" }
        val existingNames = banks
            .filterNot { it.id == bankId }
            .filter { normalizeBankGroupName(it.groupName) == cleanGroupName }
            .map { it.name }
            .toSet()
        if (baseName !in existingNames) return baseName
        var index = 2
        var candidate: String
        do {
            candidate = "$baseName $index"
            index += 1
        } while (candidate in existingNames)
        return candidate
    }

    private fun uniqueBankNameInGroup(rawName: String, groupName: String): String {
        val cleanGroupName = normalizeBankGroupName(groupName)
        val baseName = rawName.ifBlank { "导入题库" }
        val existingNames = banks
            .filter { normalizeBankGroupName(it.groupName) == cleanGroupName }
            .map { it.name }
            .toSet()
        if (baseName !in existingNames) return baseName
        var index = 2
        var candidate: String
        do {
            candidate = "$baseName $index"
            index += 1
        } while (candidate in existingNames)
        return candidate
    }

    private fun uniqueImportedBankName(
        rawName: String,
        groupName: String,
        reservedNames: Set<String> = emptySet()
    ): String {
        val cleanGroupName = normalizeBankGroupName(groupName)
        val baseName = rawName.ifBlank { "导入题库" }
        val existingNames = banks
            .filter { normalizeBankGroupName(it.groupName) == cleanGroupName }
            .map { it.name }
            .toSet()
            .plus(reservedNames)
        if (baseName !in existingNames) return baseName
        var index = 2
        var candidate: String
        do {
            candidate = "$baseName 导入$index"
            index += 1
        } while (candidate in existingNames)
        return candidate
    }

    private fun normalizeReadingSizeMode(mode: String?): String {
        return when (mode) {
            "small", "standard", "large" -> mode
            else -> "standard"
        }
    }

    private fun normalizePracticeMode(mode: String): String {
        return when (mode) {
            PRACTICE_MODE_BATCH -> PRACTICE_MODE_BATCH
            else -> PRACTICE_MODE_INSTANT
        }
    }

    private fun normalizePracticeBatchSizeMode(mode: String): String {
        return when (mode) {
            "20", "custom" -> mode
            else -> "10"
        }
    }


    private fun normalizePracticeCountMode(mode: String): String {
        return when (mode) {
            "50", "100", "half", "all" -> mode
            else -> "custom"
        }
    }

    private fun normalizePracticeOrderMode(mode: String): String {
        return when (mode) {
            PRACTICE_ORDER_SEQUENTIAL -> PRACTICE_ORDER_SEQUENTIAL
            else -> PRACTICE_ORDER_RANDOM
        }
    }

    private fun normalizeExamCountMode(mode: String): String {
        return when (mode) {
            "50", "100", "all" -> mode
            else -> "custom"
        }
    }

    private fun normalizeExamGroupMode(mode: String): String {
        return when (mode) {
            "custom" -> "custom"
            else -> "random"
        }
    }

    private fun encodeQuestionTypeTextMap(values: Map<QuestionType, String>): String {
        return values.entries
            .sortedBy { it.key.name }
            .joinToString(";") { (type, value) -> "${type.name}=${value.trim()}" }
    }

    private fun decodeQuestionTypeTextMap(raw: String): Map<QuestionType, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split(';')
            .mapNotNull { pair ->
                val index = pair.indexOf('=')
                if (index <= 0) return@mapNotNull null
                val type = runCatching { QuestionType.valueOf(pair.substring(0, index)) }.getOrNull() ?: return@mapNotNull null
                type to pair.substring(index + 1)
            }
            .toMap()
    }

    private fun Double.toPreferenceNumberText(): String {
        return if (this % 1.0 == 0.0) this.toInt().toString() else this.toString().trimEnd('0').trimEnd('.')
    }

    /** Content keys whose in-memory value changed since the last persist(). */
    private val dirtyContentKeys: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 题库正文按库脏标记：persist() 只重写这些库的文件。 */
    private val dirtyBankIds: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun markBankDirty(vararg bankIds: String) {
        // 占位对象（题目体未解析）从未被修改过，绝不能进脏集：否则 replacePlaceholderBank
        // 会拒绝把它们换成真实对象，冷启动后首个页面就永远拿不到题目。
        bankIds.filter { it.isNotBlank() && !unloadedBankIds.contains(it) }.forEach { dirtyBankIds.add(it) }
    }

    private fun markContentDirty(vararg keys: String) {
        dirtyContentKeys.addAll(keys)
    }

    private fun markAllContentDirty() {
        markContentDirty(
            KEY_BANKS,
            KEY_ACTIVE_BANK_ID,
            KEY_WRONG_BOOK,
            KEY_SLASHED_QUESTIONS,
            KEY_FAVORITE_QUESTIONS,
            KEY_STUDY_RECORDS,
            KEY_PRACTICE_SEQUENTIAL_PROGRESS,
            KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS
        )
        markBankDirty(*banks.map { it.id }.toTypedArray())
        forceSyncContentPersist = true
    }

    /**
     * 整库级变更（init 的 sanitize 回写、删除题库、云恢复发布）之后的那一次 persist
     * 必须同步落盘：这类写入是「重置/恢复」语义的边界，调用返回时就应当已经落盘。
     */
    private var forceSyncContentPersist = false

    /** 异步落盘的单线程写入者（FIFO 保序）。 */
    private val persistExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "quiz-persist").apply { isDaemon = true }
        }

    private fun persist() {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putString(KEY_PRACTICE_SCOPE_TYPE, practiceScopeType)
            .putString(KEY_PRACTICE_SCOPE_VALUE, practiceScopeValue)
            .putBoolean(KEY_PRACTICE_NEXT_REQUIRES_RESULT, practiceNextRequiresResult)
            .putBoolean(KEY_REMEMBER_PRACTICE_SETTINGS, rememberPracticeSettingsEnabled)
            .putBoolean(KEY_SWIPE_NAVIGATION_ENABLED, swipeNavigationEnabled)
            .putBoolean(KEY_PRACTICE_AUTO_SUBMIT_ENABLED, practiceAutoSubmitEnabled)
            .putBoolean(KEY_PRACTICE_AUTO_NEXT_ENABLED, practiceAutoNextEnabled)
            .putBoolean(KEY_PRACTICE_BATCH_AUTO_NEXT_ENABLED, practiceBatchAutoNextEnabled)
            .putBoolean(KEY_PRACTICE_INLINE_ANSWER_SETTINGS_ENABLED, practiceInlineAnswerSettingsEnabled)
            .putBoolean(KEY_PRACTICE_RECITE_MODE_ENABLED, practiceReciteModeEnabled)
            .putBoolean(KEY_PRACTICE_SLASH_ENABLED, practiceSlashEnabled)
            .putBoolean(KEY_PRACTICE_QUICK_EDIT_ENABLED, practiceQuickEditEnabled)
            .putBoolean(KEY_PRACTICE_OPTION_SHUFFLE_ENABLED, practiceOptionShuffleEnabled)
            .putBoolean(KEY_PRACTICE_PREFER_UNSEEN_ENABLED, practicePreferUnseenEnabled)
            .putBoolean(KEY_SCREEN_READER_ASSIST_ENABLED, screenReaderAssistEnabled)
            .putBoolean(KEY_EXAM_AUTO_NEXT_ENABLED, examAutoNextEnabled)
            .putBoolean(KEY_EXAM_OPTION_SHUFFLE_ENABLED, examOptionShuffleEnabled)
            .putBoolean(KEY_WRONG_BOOK_SMART_REVIEW_ENABLED, wrongBookSmartReviewEnabled)
            .putString(KEY_WRONG_BOOK_SCOPE_MODE, wrongBookScopeMode)
            .putBoolean(KEY_WRONG_BOOK_ADVANCED_REVIEW_SETTINGS_ENABLED, wrongBookAdvancedReviewSettingsEnabled)
            .putBoolean(KEY_REMEMBER_WRONG_BOOK_STATE, rememberWrongBookStateEnabled)
            .putString(KEY_WRONG_BOOK_REMEMBERED_SCOPE_KEY, rememberedWrongBookScopeKey)
            .putString(KEY_WRONG_BOOK_REMEMBERED_FILTER, rememberedWrongBookFilter)
            .putString(KEY_WRONG_BOOK_REMEMBERED_SORT, rememberedWrongBookSort)
            .putString(KEY_WRONG_BOOK_REMEMBERED_TYPE_NAMES, rememberedWrongBookTypeNames)
            .putString(KEY_WRONG_BOOK_REMEMBERED_REVIEW_COUNT_MODE, rememberedWrongBookReviewCountMode)
            .putInt(KEY_WRONG_BOOK_REMEMBERED_CUSTOM_COUNT, rememberedWrongBookCustomCount)
            .putString(KEY_PRACTICE_PREFERRED_COUNT_MODE, preferredPracticeQuestionCountMode)
            .putInt(KEY_PRACTICE_PREFERRED_CUSTOM_COUNT, preferredPracticeCustomQuestionCount)
            .putString(KEY_PRACTICE_PREFERRED_ORDER_MODE, preferredPracticeOrderMode)
            .putString(KEY_PRACTICE_PREFERRED_TYPE_NAMES, preferredPracticeTypeNames)
            .putString(KEY_PRACTICE_PREFERRED_MODE, preferredPracticeMode)
            .putString(KEY_PRACTICE_PREFERRED_BATCH_SIZE_MODE, preferredPracticeBatchSizeMode)
            .putInt(KEY_PRACTICE_PREFERRED_BATCH_CUSTOM_SIZE, preferredPracticeBatchCustomSize)
            .putBoolean(KEY_REMEMBER_EXAM_SETTINGS, rememberExamSettingsEnabled)
            .putString(KEY_EXAM_PREFERRED_COUNT_MODE, preferredExamQuestionCountMode)
            .putInt(KEY_EXAM_PREFERRED_CUSTOM_COUNT, preferredExamCustomQuestionCount)
            .putInt(KEY_EXAM_PREFERRED_DURATION_MINUTES, preferredExamDurationMinutes)
            .putString(KEY_EXAM_PREFERRED_GROUP_MODE, preferredExamGroupMode)
            .putString(KEY_EXAM_PREFERRED_TYPE_COUNTS, preferredExamTypeCountsText)
            .putString(KEY_EXAM_PREFERRED_TYPE_SCORES, preferredExamTypeScoresText)
            .putBoolean(KEY_STARTUP_SPLASH_ENABLED, startupSplashEnabled)
            .putBoolean(KEY_DARK_THEME_ENABLED, darkThemeEnabled)
            .putBoolean(KEY_CUSTOM_BACKGROUND_ENABLED, customBackgroundEnabled)
            .putInt(KEY_CUSTOM_BACKGROUND_VERSION, customBackgroundVersion)
            .putFloat(KEY_CONTENT_SURFACE_ALPHA, contentSurfaceAlpha)
            .putBoolean(KEY_CARD_ANIMATION_ENABLED, cardAnimationEnabled)
            .putBoolean(KEY_SHIROHA_MODE_ENABLED, shirohaModeEnabled)
            .putBoolean(KEY_TABLET_SIDE_NAVIGATION_ENABLED, tabletSideNavigationEnabled)
            .putBoolean(KEY_PHONE_INK_ANNOTATIONS_ENABLED, phoneInkAnnotationsEnabled)
            .putBoolean(KEY_LATEX_RENDER_ENABLED, latexRenderEnabled)
            .putString(KEY_QUESTION_FONT_SIZE_MODE, questionFontSizeMode)
            .putString(KEY_OPTION_FONT_SIZE_MODE, optionFontSizeMode)
            .putBoolean(KEY_COMPACT_OPTIONS_ENABLED, compactOptionsEnabled)
            .putString(KEY_AI_PROVIDER, aiProvider)
            .putString(KEY_AI_API_BASE_URL, aiApiBaseUrl)
            .putString(KEY_AI_MODEL_NAME, aiModelName)
            .putBoolean(KEY_AI_REFACTOR_ENABLED, aiRefactorEnabled)
            .putBoolean(KEY_AI_REVIEW_ENABLED, aiReviewEnabled)
            .putBoolean(KEY_AI_ANALYSIS_ENABLED, aiAnalysisEnabled)
            .putBoolean(KEY_AI_SINGLE_QUESTION_ANALYSIS_ENABLED, aiSingleQuestionAnalysisEnabled)
            .putBoolean(KEY_AI_STREAM_ENABLED, aiStreamEnabled)
            .putBoolean(KEY_AI_MISSING_ANSWER_REFERENCE_ENABLED, aiMissingAnswerReferenceEnabled)
            .putBoolean(KEY_AI_ONLY_ANOMALY, aiOnlyAnomaly)
            .putBoolean(KEY_AI_REQUIRE_CONFIRM, aiRequireConfirm)
            .putInt(KEY_AI_MAX_QUESTIONS, aiMaxQuestions)
            .putInt(KEY_AI_TIMEOUT_SECONDS, aiTimeoutSeconds)
            .putInt(KEY_AI_REFACTOR_MAX_CHARS, aiRefactorMaxChars)
        // Large JSON content keys are re-serialized only when their in-memory value actually changed.
        // Settings above are cheap scalars and stay unconditional on purpose (43 setters would be a
        // much larger missed-marker risk than the microseconds they cost).
        val banksDirty = dirtyContentKeys.contains(KEY_BANKS)
        val banksFlushed = !banksDirty || runCatching { flushDirtyBankFiles(context) }.isSuccess
        if (banksDirty && banksFlushed) {
            // 题库正文写分文件存储；prefs 只留 KB 级索引（迁移/新鲜安装后 KEY_BANKS 一律清空）。
            editor.putString(KEY_BANK_INDEX, bankIndexJson(banks))
            editor.putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION)
            editor.putString(KEY_BANKS, "")
        }
        if (dirtyContentKeys.contains(KEY_ACTIVE_BANK_ID)) editor.putString(KEY_ACTIVE_BANK_ID, activeBankId)

        // 整库级变更后的第一次落盘：同步写，保证调用返回时已经落地（恢复/重置语义）。
        if (forceSyncContentPersist) {
            forceSyncContentPersist = false
            if (dirtyContentKeys.contains(KEY_WRONG_BOOK)) editor.putString(KEY_WRONG_BOOK, wrongBookToJson(wrongBook))
            if (dirtyContentKeys.contains(KEY_SLASHED_QUESTIONS)) {
                editor.putString(KEY_SLASHED_QUESTIONS, slashedQuestionsToJson(slashedQuestions))
            }
            if (dirtyContentKeys.contains(KEY_FAVORITE_QUESTIONS)) {
                editor.putString(KEY_FAVORITE_QUESTIONS, favoriteQuestionsToJson(favoriteQuestions))
            }
            if (dirtyContentKeys.contains(KEY_STUDY_RECORDS)) {
                editor.putString(KEY_STUDY_RECORDS, studyRecordsToJson(studyRecords))
            }
            if (dirtyContentKeys.contains(KEY_PRACTICE_SEQUENTIAL_PROGRESS)) {
                editor.putString(KEY_PRACTICE_SEQUENTIAL_PROGRESS, sequentialProgressToJson(practiceSequentialProgress))
            }
            if (dirtyContentKeys.contains(KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)) {
                editor.putString(
                    KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS,
                    sequentialProgressToJson(practiceReciteSequentialProgress)
                )
            }
            editor.commit()
            dirtyContentKeys.clear()
            if (banksDirty && !banksFlushed) dirtyContentKeys.add(KEY_BANKS)
            return
        }

        // 大 JSON 内容键：主线程只取不可变快照（元素全是 val 的浅拷贝），序列化与落盘交给
        // 单线程写入者排队执行。设置项与题库索引仍在上面同步写完：它们廉价，而且导入/恢复
        // 路径依赖「调用返回时已经落盘」。
        val wrongBookSnapshot = if (dirtyContentKeys.contains(KEY_WRONG_BOOK)) wrongBook.toList() else null
        val slashedSnapshot = if (dirtyContentKeys.contains(KEY_SLASHED_QUESTIONS)) slashedQuestions.toList() else null
        val favoritesSnapshot = if (dirtyContentKeys.contains(KEY_FAVORITE_QUESTIONS)) favoriteQuestions.toList() else null
        val recordsSnapshot = if (dirtyContentKeys.contains(KEY_STUDY_RECORDS)) studyRecords.toList() else null
        val seqSnapshot = if (dirtyContentKeys.contains(KEY_PRACTICE_SEQUENTIAL_PROGRESS)) {
            practiceSequentialProgress.toMap()
        } else null
        val reciteSnapshot = if (dirtyContentKeys.contains(KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS)) {
            practiceReciteSequentialProgress.toMap()
        } else null

        editor.commit()
        dirtyContentKeys.clear()
        if (banksDirty && !banksFlushed) dirtyContentKeys.add(KEY_BANKS)

        if (wrongBookSnapshot != null || slashedSnapshot != null || favoritesSnapshot != null ||
            recordsSnapshot != null || seqSnapshot != null || reciteSnapshot != null
        ) {
            // 单一写入者：同一个单线程执行器按提交顺序执行，最后一次提交的最后落盘，
            // 不会出现「旧快照晚到覆盖新值」。
            persistExecutor.execute {
                runCatching {
                    val contentEditor = prefs.edit()
                    wrongBookSnapshot?.let { contentEditor.putString(KEY_WRONG_BOOK, wrongBookToJson(it)) }
                    slashedSnapshot?.let { contentEditor.putString(KEY_SLASHED_QUESTIONS, slashedQuestionsToJson(it)) }
                    favoritesSnapshot?.let { contentEditor.putString(KEY_FAVORITE_QUESTIONS, favoriteQuestionsToJson(it)) }
                    recordsSnapshot?.let { contentEditor.putString(KEY_STUDY_RECORDS, studyRecordsToJson(it)) }
                    seqSnapshot?.let {
                        contentEditor.putString(KEY_PRACTICE_SEQUENTIAL_PROGRESS, sequentialProgressToJson(it))
                    }
                    reciteSnapshot?.let {
                        contentEditor.putString(KEY_PRACTICE_RECITE_SEQUENTIAL_PROGRESS, sequentialProgressToJson(it))
                    }
                    contentEditor.commit()
                }
            }
        }
    }

    /**
     * 等待已排队的异步内容落盘完成。只在「重置/初始化」这类边界调用，保证
     * 测试与重启语义确定（内存已清空时必须先让上一批快照落地）。
     */
    private fun awaitPendingPersists() {
        runCatching { persistExecutor.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS) }
    }
    // ---- 惰性加载：索引占位 + 后台逐库补全 ----

    /** 仍是索引占位对象（题目体未解析）的库 id。占位对象永远不许写盘。 */
    private val unloadedBankIds: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 索引里的题数；占位库以它为准（内存占位对象 questions 为空）。 */
    private val indexedBankQuestionCounts: MutableMap<String, Int> =
        java.util.Collections.synchronizedMap(mutableMapOf<String, Int>())

    /** 索引里的题型分布，供列表/详情在题目体未解析时显示。 */
    private val indexedBankTypeCounts: MutableMap<String, Map<QuestionType, Int>> =
        java.util.Collections.synchronizedMap(mutableMapOf<String, Map<QuestionType, Int>>())

    private fun readStoredBankIndex(prefs: SharedPreferences): List<QuizBank>? {
        val raw = prefs.getString(KEY_BANK_INDEX, null)
        if (raw.isNullOrBlank()) return null
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val restored = ArrayList<QuizBank>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            val questionCount = item.optInt("questionCount", 0)
            indexedBankQuestionCounts[id] = questionCount
            item.optJSONObject("typeCounts")?.let { counts ->
                indexedBankTypeCounts[id] = mapOf(
                    QuestionType.SINGLE to counts.optInt("single", 0),
                    QuestionType.MULTIPLE to counts.optInt("multiple", 0),
                    QuestionType.JUDGE to counts.optInt("judge", 0),
                    QuestionType.SHORT to counts.optInt("subjective", 0)
                )
            }
            if (questionCount > 0) unloadedBankIds.add(id)
            restored.add(
                QuizBank(
                    id = id,
                    name = item.optString("name"),
                    questions = emptyList(),
                    groupName = normalizeBankGroupName(item.optString("groupName", DEFAULT_BANK_GROUP_NAME)),
                    bookName = item.optString("bookName")
                )
            )
        }
        return restored
    }

    private fun loadBankFromStorage(context: Context, bankId: String): QuizBank? {
        val parsed = runCatching {
            bankStorageFile(context, bankId).takeIf { it.isFile }?.let { file ->
                parseBanksJson(file.readText(Charsets.UTF_8)).firstOrNull()
            }
        }.getOrNull() ?: return null
        return runCatching { sanitizeBankWithoutQuestionIdRepair(parsed) }.getOrDefault(parsed)
    }

    /** 只替换「索引生成的占位对象」：题目体仍为空、元数据一致、且不在脏集里。 */
    private fun replacePlaceholderBank(bankId: String, loaded: QuizBank): Boolean {
        if (dirtyBankIds.contains(bankId)) return false
        if (!unloadedBankIds.contains(bankId)) return false
        val index = banks.indexOfFirst { it.id == bankId }
        if (index < 0) return false
        val current = banks[index]
        if (current.questions.isNotEmpty()) return false
        if (current.name != loaded.name) return false
        banks[index] = loaded
        registerMaterials(loaded)
        unloadedBankIds.remove(bankId)
        indexedBankQuestionCounts[bankId] = loaded.questions.size
        return true
    }

    private fun groupBankIdsOf(groupName: String?): List<String> {
        val cleanGroup = normalizeBankGroupName(groupName ?: DEFAULT_BANK_GROUP_NAME)
        return banks.filter { normalizeBankGroupName(it.groupName) == cleanGroup }.map { it.id }
    }

    /** 按 id 补全题目体：只解析传入的库，缓存命中（已加载）直接返回。 */
    private fun ensureBanksLoaded(bankIds: Collection<String>) {
        if (unloadedBankIds.isEmpty()) return
        val context = appContext ?: return
        bankIds.filter { unloadedBankIds.contains(it) }.forEach { bankId ->
            val loaded = loadBankFromStorage(context, bankId) ?: return@forEach
            replacePlaceholderBank(bankId, loaded)
        }
    }

    /** 仅阻塞式导出/恢复（以及调用它们的单测）使用；生产入口必须走 suspend 版本。 */
    private fun loadAllBanksBlocking() {
        ensureBanksLoaded(unloadedBankIds.toList())
    }

    /** UI 进入某库时在 IO 线程解析该库；主线程只做占位替换。 */
    suspend fun preloadBankContent(bankId: String) {
        if (bankId.isBlank() || !unloadedBankIds.contains(bankId)) return
        val context = appContext ?: return
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadBankFromStorage(context, bankId)
        } ?: return
        replacePlaceholderBank(bankId, loaded)
    }

    /** 尚未解析题目体的库 id 快照（搜索等按需读取场景用）。 */
    fun pendingBankContentIds(): List<String> = unloadedBankIds.toList()

    /**
     * 读取单个库的题目体但不驻留内存（搜索用）：已加载的库直接返回内存对象，
     * 未加载的在 IO 线程解析后返回，不替换占位对象，避免为搜索把全部题库灌进内存。
     */
    suspend fun readBankContentForSearch(bankId: String): QuizBank? {
        if (bankId.isBlank()) return null
        if (!unloadedBankIds.contains(bankId)) return banks.firstOrNull { it.id == bankId }
        val context = appContext ?: return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadBankFromStorage(context, bankId)
        }
    }

    /** 练习/考试开始前，在 IO 线程解析本次范围（通常 1 个库），主线程只做占位替换。 */
    suspend fun preloadPracticeScopeBanks() {
        val ids = currentPracticeScopeBanks().map { it.id }.filter { unloadedBankIds.contains(it) }
        if (ids.isEmpty()) return
        val context = appContext ?: return
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ids.mapNotNull { id -> loadBankFromStorage(context, id)?.let { id to it } }
        }
        val loadedIds = loaded.map { it.first }.toSet()
        ids.filterNot { it in loadedIds }.forEach { failedId ->
            // 文件缺失/损坏时不能一直显示加载中：退化成空库，让 UI 走「没有可练习题目」。
            unloadedBankIds.remove(failedId)
            indexedBankQuestionCounts[failedId] = 0
        }
        loaded.forEach { (id, bank) -> replacePlaceholderBank(id, bank) }
    }

    /** 该库题目体是否尚未解析（UI 用来显示加载态）。 */
    fun isBankContentPending(bankId: String): Boolean = unloadedBankIds.contains(bankId)

    /** 斩题数：未加载的库只能按斩题记录数估算（此时题目体未解析）。 */
    private fun slashedProblemCount(bank: QuizBank): Int =
        if (unloadedBankIds.contains(bank.id)) {
            slashedQuestions.count { it.bankId == bank.id }
        } else {
            bank.questions.count { isQuestionSlashed(bank.id, it) }
        }

    /** 题目数：未加载的库以索引为准，绝不为此解析题目体。excludeSubjective 为真时只统计客观题。 */
    fun bankQuestionCount(bankId: String, excludeSubjective: Boolean = false): Int {
        val bank = banks.firstOrNull { it.id == bankId } ?: return 0
        val count = if (unloadedBankIds.contains(bankId)) {
            indexedBankQuestionCounts[bankId] ?: bank.questions.size
        } else {
            bank.questions.size
        }
        return if (excludeSubjective) {
            bank.questions.filter { it.type in objectiveQuestionTypes() }.size
        } else {
            count
        }
    }

    /** 题型分布（SINGLE/MULTIPLE/JUDGE/SHORT，主观题并入 SHORT）：未加载的库读索引。 */
    fun bankTypeCounts(bankId: String): Map<QuestionType, Int> {
        if (!unloadedBankIds.contains(bankId)) {
            val questions = banks.firstOrNull { it.id == bankId }?.questions.orEmpty()
            return mapOf(
                QuestionType.SINGLE to questions.count { it.type == QuestionType.SINGLE },
                QuestionType.MULTIPLE to questions.count { it.type == QuestionType.MULTIPLE },
                QuestionType.JUDGE to questions.count { it.type == QuestionType.JUDGE },
                QuestionType.SHORT to questions.count { it.type == QuestionType.BLANK || it.type == QuestionType.SHORT }
            )
        }
        return indexedBankTypeCounts[bankId]?.let { counts ->
            mapOf(
                QuestionType.SINGLE to (counts[QuestionType.SINGLE] ?: 0),
                QuestionType.MULTIPLE to (counts[QuestionType.MULTIPLE] ?: 0),
                QuestionType.JUDGE to (counts[QuestionType.JUDGE] ?: 0),
                QuestionType.SHORT to (counts[QuestionType.SHORT] ?: 0)
            )
        }.orEmpty()
    }

    /** 同步补全单个库（改名/改题等单库入口；调用前该库通常已由 preloadBankContent 载入）。 */
    /**
     * 同步前**强制加载全部题库**（数据安全级）。
     *
     * 背景：`readStoredBankIndex()` 建的是轻量索引（`questions = emptyList()`），题目靠
     * `ensureBankLoaded()` 惰性加载。同步如果直接读这份索引，未加载的库会被算成「空库哈希」，
     * 于是把 43 个库都当成同一份空内容往外传——另一台设备照这个 manifest 同步就会把题库清空。
     *
     * @return 加载**失败**的 bankId 集合（调用方须跳过这些库，绝不能上传）
     */
    fun ensureAllBanksLoaded(): Set<String> {
        val pending = unloadedBankIds.toList()
        if (pending.isEmpty()) return emptySet()
        pending.forEach { id -> ensureBankLoaded(id) }
        return pending.filter { id -> unloadedBankIds.contains(id) }.toSet()
    }

    /** 索引记录里声明的题数（轻量索引自带；未收录返回 0）。 */
    fun indexedQuestionCount(bankId: String): Int = indexedBankQuestionCounts[bankId] ?: 0

    /** 该库当前是否仍是「只有索引、题目未加载」状态。 */
    fun isBankPendingLoad(bankId: String): Boolean = unloadedBankIds.contains(bankId)

    private fun ensureBankLoaded(bankId: String) {
        if (bankId.isBlank() || !unloadedBankIds.contains(bankId)) return
        val context = appContext ?: return
        val loaded = loadBankFromStorage(context, bankId) ?: return
        replacePlaceholderBank(bankId, loaded)
    }

    /** 同步补全全部库（导出/恢复/练习池等需要全量题目体的入口先调用）。 */
    // ---- 材料（阅读/完形原文）访问器 ----

    private val materialsById: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(mutableMapOf<String, String>())

    private fun registerMaterials(bank: QuizBank) {
        if (bank.materials.isNotEmpty()) materialsById.putAll(bank.materials)
    }

    /** 材料原文；找不到返回 null（旧数据没有材料，等价于题干自包含）。 */
    fun materialForQuestion(question: Question): String? {
        val id = question.materialId?.takeIf { it.isNotBlank() } ?: return null
        materialsById[id]?.let { return it }
        banks.forEach { bank ->
            bank.materials[id]?.let { text ->
                materialsById[id] = text
                return text
            }
        }
        return null
    }

    /** 唯一展示入口：材料 + 残余（逐字不改）；无材料返回原题干。 */
    fun displayQuestionText(question: Question): String =
        QuestionText.display(question, materialForQuestion(question))

    /** 编辑框文本：与展示一致，保证用户看到的就是完整题干。 */
    fun editableQuestionText(question: Question): String =
        QuestionText.editable(question, materialForQuestion(question))

    /** 编辑写回：仍以材料开头则只存残余，否则整段替换并清掉 materialId。 */
    fun applyQuestionTextEdit(question: Question, editedText: String): Question =
        QuestionText.applyEdit(question, materialForQuestion(question), editedText)

    /** 错题本/收藏副本必须自包含：把材料拼平进题干。 */
    private fun selfContainedQuestion(question: Question): Question =
        QuestionText.flatten(question, materialForQuestion(question))

    // ---- 题库分文件存储（见 docs/存储根治-设计.md）----

    private fun bankStorageDir(context: Context): File = File(context.filesDir, BANK_STORAGE_DIR_NAME)

    private fun bankStorageSafeId(bankId: String): String {
        val safe = bankId.trim().map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")
        return safe.ifBlank { "anonymous" }
    }

    private fun bankStorageFile(context: Context, bankId: String): File =
        File(bankStorageDir(context), bankStorageSafeId(bankId) + ".json")

    private fun bankStorageLegacyFile(context: Context): File =
        File(bankStorageDir(context), BANK_STORAGE_LEGACY_FILE_NAME)

    private fun bankIndexJson(banks: List<QuizBank>): String {
        val array = JSONArray()
        banks.forEach { bank ->
            val indexJson = JSONObject()
                .put("id", bank.id)
                .put("name", bank.name)
                .put("groupName", normalizeBankGroupName(bank.groupName))
                .put(
                    "questionCount",
                    if (unloadedBankIds.contains(bank.id)) {
                        indexedBankQuestionCounts[bank.id] ?: bank.questions.size
                    } else {
                        bank.questions.size
                    }
                )
                .put("typeCounts", bankTypeCountsJson(bank))
                .put("file", bankStorageSafeId(bank.id) + ".json")
                .put("version", System.currentTimeMillis())
            if (bank.bookName.isNotBlank()) indexJson.put("bookName", bank.bookName)
            array.put(indexJson)
        }
        return array.toString()
    }

    private fun bankTypeCountsJson(bank: QuizBank): JSONObject {
        val counts = if (unloadedBankIds.contains(bank.id)) {
            indexedBankTypeCounts[bank.id].orEmpty()
        } else {
            mapOf(
                QuestionType.SINGLE to bank.questions.count { it.type == QuestionType.SINGLE },
                QuestionType.MULTIPLE to bank.questions.count { it.type == QuestionType.MULTIPLE },
                QuestionType.JUDGE to bank.questions.count { it.type == QuestionType.JUDGE },
                QuestionType.SHORT to bank.questions.count {
                    it.type == QuestionType.BLANK || it.type == QuestionType.SHORT
                }
            )
        }
        return JSONObject()
            .put("single", counts[QuestionType.SINGLE] ?: 0)
            .put("multiple", counts[QuestionType.MULTIPLE] ?: 0)
            .put("judge", counts[QuestionType.JUDGE] ?: 0)
            .put("subjective", counts[QuestionType.SHORT] ?: 0)
    }

    private fun writeBankStorageFile(context: Context, bank: QuizBank) {
        val dir = bankStorageDir(context)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建题库目录" }
        val target = bankStorageFile(context, bank.id)
        val temp = File(dir, target.name + ".tmp")
        temp.writeText(banksToJson(listOf(bank)), Charsets.UTF_8)
        if (target.exists() && !target.delete()) error("无法替换题库文件")
        if (!temp.renameTo(target)) error("无法提交题库文件")
    }

    private fun flushDirtyBankFiles(context: Context) {
        val candidates = banks.filterNot { unloadedBankIds.contains(it.id) }
        val targets = if (dirtyBankIds.isEmpty()) candidates else candidates.filter { dirtyBankIds.contains(it.id) }
        targets.forEach { bank -> writeBankStorageFile(context, bank) }
        dirtyBankIds.clear()
    }

    private fun readBankStorageFiles(context: Context): List<QuizBank> {
        val dir = bankStorageDir(context)
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles()
            ?.filter { it.isFile && it.extension == "json" && it.name != BANK_STORAGE_LEGACY_FILE_NAME }
            ?: return emptyList()
        val restored = ArrayList<QuizBank>(files.size)
        files.sortedBy { it.name }.forEach { file ->
            runCatching { parseBanksJson(file.readText(Charsets.UTF_8)) }
                .getOrDefault(emptyList())
                .forEach { bank ->
                    registerMaterials(bank)
                    restored.add(bank)
                }
        }
        return restored
    }

    private fun readStoredBanks(context: Context, prefs: SharedPreferences): List<QuizBank> {
        // ≥1 就说明题库已经在分文件存储里；即使材料拆分迁移（1→2）失败也必须从文件读，
        // 否则会退回去读已被清空的 KEY_BANKS，用户会看到空库。
        if (prefs.getInt(KEY_BANK_STORAGE_VERSION, 0) >= 1) return readBankStorageFiles(context)
        return parseBanksJson(prefs.getString(KEY_BANKS, null))
    }

    private fun clearBankStorageFiles(context: Context) {
        val dir = bankStorageDir(context)
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name != BANK_STORAGE_LEGACY_FILE_NAME) file.delete()
        }
    }

    /** 恢复事务提交：题库正文落文件 + 索引 + 清掉旧的整体 JSON（失败由上层回滚 prefs）。 */
    private fun commitBankStorage(context: Context, content: List<QuizBank>) {
        val dir = bankStorageDir(context)
        check(dir.isDirectory || dir.mkdirs()) { "无法创建题库目录" }
        val staging = File(dir, BANK_STORAGE_STAGING_DIR_NAME)
        staging.deleteRecursively()
        check(staging.mkdirs()) { "无法创建暂存目录" }
        content.forEach { bank ->
            File(staging, bankStorageSafeId(bank.id) + ".json")
                .writeText(banksToJson(listOf(bank)), Charsets.UTF_8)
        }
        clearBankStorageFiles(context)
        staging.listFiles()?.forEach { file ->
            if (!file.renameTo(File(dir, file.name))) error("无法提交题库文件")
        }
        check(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_BANK_INDEX, bankIndexJson(content))
                .putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION)
                .putString(KEY_BANKS, "")
                .commit()
        ) { "无法写入题库索引" }
    }

    /**
     * 1 → 2：把「文章 + 小题」的题干拆成 材料 + 残余。
     * 拆前把原文件整份拷到 banks/_pre_split/（全程不覆写，回滚用）；任一步失败不写版本号，下次重试。
     */
    private fun migrateQuestionMaterialsIfNeeded(context: Context, prefs: SharedPreferences) {
        val version = prefs.getInt(KEY_BANK_STORAGE_VERSION, 0)
        if (version >= BANK_STORAGE_VERSION) return
        if (version < 1) return
        val dir = bankStorageDir(context)
        val files = dir.listFiles()
            ?.filter { it.isFile && it.extension == "json" && it.name != BANK_STORAGE_LEGACY_FILE_NAME }
            .orEmpty()
        if (files.isEmpty()) {
            prefs.edit().putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION).commit()
            return
        }
        try {
            files.forEach { file ->
                val original = file.readText(Charsets.UTF_8)
                val bank = parseBanksJson(original).firstOrNull() ?: return@forEach
                if (bank.materials.isNotEmpty()) return@forEach
                val outcome = QuestionMaterialSplitter.split(bank.questions)
                if (outcome.materials.isEmpty()) return@forEach
                backupOriginalBankFile(context, file.name, original)
                writeBankStorageFile(context, bank.copy(questions = outcome.questions, materials = outcome.materials))
            }
            check(prefs.edit().putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION).commit()) { "无法写入版本号" }
        } catch (_: Throwable) {
            // 失败：不写版本号、不删回滚件，下次启动重试。
        }
    }

    private fun backupOriginalBankFile(context: Context, fileName: String, content: String) {
        val backupDir = File(bankStorageDir(context), BANK_STORAGE_PRE_SPLIT_DIR_NAME)
        check(backupDir.isDirectory || backupDir.mkdirs()) { "无法创建回滚目录" }
        val target = File(backupDir, fileName)
        if (target.exists()) return // 全程不覆写
        target.writeText(content, Charsets.UTF_8)
    }

    /** 把旧 KEY_BANKS 拆成每库一个文件 + 索引。任一步失败：不写版本号、不清旧值，下次启动可重试。 */
    private fun migrateBankStorageIfNeeded(context: Context, prefs: SharedPreferences) {
        if (prefs.getInt(KEY_BANK_STORAGE_VERSION, 0) >= BANK_STORAGE_VERSION) return
        val legacy = prefs.getString(KEY_BANKS, null)
        if (legacy.isNullOrBlank()) return
        val dir = bankStorageDir(context)
        val staging = File(dir, BANK_STORAGE_STAGING_DIR_NAME)
        try {
            check(dir.isDirectory || dir.mkdirs()) { "无法创建题库目录" }
            staging.deleteRecursively()
            check(staging.mkdirs()) { "无法创建暂存目录" }
            val parsed = parseBanksJson(legacy)
            parsed.forEach { bank ->
                // 回滚件：迁移前「未拆分」的原样单库 JSON，全程不覆写。
                backupOriginalBankFile(context, bankStorageSafeId(bank.id) + ".json", banksToJson(listOf(bank)))
                val outcome = QuestionMaterialSplitter.split(bank.questions)
                val target = if (outcome.materials.isEmpty()) {
                    bank
                } else {
                    bank.copy(questions = outcome.questions, materials = outcome.materials)
                }
                File(staging, bankStorageSafeId(bank.id) + ".json")
                    .writeText(banksToJson(listOf(target)), Charsets.UTF_8)
            }
            staging.listFiles()?.forEach { file ->
                if (!file.renameTo(File(dir, file.name))) error("无法提交题库文件")
            }
            bankStorageLegacyFile(context).writeText(legacy, Charsets.UTF_8)
            check(
                prefs.edit()
                    .putString(KEY_BANK_INDEX, bankIndexJson(parsed))
                    .putInt(KEY_BANK_STORAGE_VERSION, BANK_STORAGE_VERSION)
                    .putString(KEY_BANKS, "")
                    .commit()
            ) { "无法写入题库索引" }
        } catch (_: Throwable) {
            staging.deleteRecursively()
        }
    }

    private fun parseMaterialsJson(json: JSONObject?): Map<String, String> {
        if (json == null || json.length() == 0) return emptyMap()
        val materials = LinkedHashMap<String, String>(json.length())
        json.keys().forEach { id ->
            val text = json.optString(id)
            if (id.isNotBlank() && text.isNotEmpty()) materials[id] = text
        }
        return materials
    }

    private fun banksToJson(banks: List<QuizBank>, assetMapping: MutableMap<String, BackupAsset>? = null): String {
        val bankArray = JSONArray()
        banks.forEach { bank ->
            val bankJson = JSONObject()
            bankJson.put("id", bank.id)
            bankJson.put("name", bank.name)
            bankJson.put("groupName", normalizeBankGroupName(bank.groupName))
            if (bank.bookName.isNotBlank()) bankJson.put("bookName", bank.bookName)
            bankJson.put("questions", questionsToJsonArray(bank.questions, assetMapping))
            if (bank.materials.isNotEmpty()) {
                val materialsJson = JSONObject()
                bank.materials.forEach { (id, text) -> materialsJson.put(id, text) }
                bankJson.put("materials", materialsJson)
            }
            bankArray.put(bankJson)
        }
        return bankArray.toString()
    }

    private fun wrongBookToJson(entries: List<WrongQuestionEntry>, assetMapping: MutableMap<String, BackupAsset>? = null): String {
        val array = JSONArray()
        entries.forEach { entry ->
            val item = JSONObject()
            item.put("bankId", entry.bankId)
            item.put("bankName", entry.bankName)
            item.put("source", entry.source)
            item.put("timestamp", entry.timestamp)
            item.put("lastAnswer", JSONArray(entry.lastAnswer))
            item.put("wrongCount", entry.wrongCount)
            item.put("rightCount", entry.rightCount)
            item.put("reviewRightCount", entry.reviewRightCount)
            item.put("streakCorrectCount", entry.streakCorrectCount)
            item.put("lastWrongAt", entry.lastWrongAt)
            if (entry.lastCorrectAt != null) item.put("lastCorrectAt", entry.lastCorrectAt)
            if (entry.lastReviewedAt != null) item.put("lastReviewedAt", entry.lastReviewedAt)
            if (entry.nextReviewAt != null) item.put("nextReviewAt", entry.nextReviewAt)
            item.put("reviewLevel", entry.reviewLevel)
            item.put("status", entry.status)
            item.put("question", questionToJson(entry.question, assetMapping))
            array.put(item)
        }
        return array.toString()
    }

    private fun slashedQuestionsToJson(entries: List<SlashedQuestionEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            val item = JSONObject()
            item.put("bankId", entry.bankId)
            item.put("questionKey", entry.questionKey)
            item.put("slashedAt", entry.slashedAt)
            array.put(item)
        }
        return array.toString()
    }

    private fun favoriteQuestionsToJson(entries: List<FavoriteQuestionEntry>, assetMapping: MutableMap<String, BackupAsset>? = null): String {
        val array = JSONArray()
        entries.forEach { entry ->
            val item = JSONObject()
            item.put("bankId", entry.bankId)
            item.put("bankName", entry.bankName)
            item.put("favoritedAt", entry.favoritedAt)
            item.put("question", questionToJson(entry.question, assetMapping))
            array.put(item)
        }
        return array.toString()
    }

    private fun sequentialProgressToJson(progress: Map<String, Int>): String {
        val root = JSONObject()
        progress.forEach { (bankId, index) ->
            if (bankId.isNotBlank()) root.put(bankId, index.coerceAtLeast(0))
        }
        return root.toString()
    }

    private fun studyRecordsToJson(records: List<StudyRecord>, assetMapping: MutableMap<String, BackupAsset>? = null): String {
        val array = JSONArray()
        records.forEach { record ->
            val item = JSONObject()
            item.put("id", record.id)
            item.put("bankId", record.bankId)
            item.put("bankName", record.bankName)
            item.put("source", record.source)
            item.put("title", record.title)
            item.put("total", record.total)
            item.put("correct", record.correct)
            item.put("timestamp", record.timestamp)
            item.put("durationSeconds", record.durationSeconds)
            item.put("autoSubmitted", record.autoSubmitted)
            item.put("startedAt", record.startedAt)
            item.put("earnedScore", record.earnedScore)
            item.put("totalScore", record.totalScore)
            item.put("scopeType", record.scopeType)
            item.put("scopeName", record.scopeName)
            item.put("questionResults", studyQuestionResultsToJson(record.questionResults, assetMapping))
            array.put(item)
        }
        return array.toString()
    }


    private fun studyQuestionResultsToJson(results: List<StudyQuestionResult>, assetMapping: MutableMap<String, BackupAsset>? = null): JSONArray {
        val array = JSONArray()
        results.forEach { result ->
            val item = JSONObject()
            item.put("question", questionToJson(result.question, assetMapping))
            item.put("userAnswer", JSONArray(result.userAnswer))
            if (result.userBlankAnswers.isNotEmpty() || MultiBlankSupport.hasStructuredAnswers(result.question)) {
                item.put("userBlankAnswers", JSONArray(result.userBlankAnswers))
            }
            item.put("correct", result.correct)
            item.put("answerText", result.answerText)
            item.put("earnedScore", result.earnedScore)
            item.put("maxScore", result.maxScore)
            item.put("autoScored", result.autoScored)
            item.put("sourceBankId", result.sourceBankId)
            item.put("sourceBankName", result.sourceBankName)
            array.put(item)
        }
        return array
    }

    private fun parseBanksJson(text: String?): List<QuizBank> {
        if (text.isNullOrBlank()) return emptyList()
        val bankArray = JSONArray(text)

        return buildList {
            for (i in 0 until bankArray.length()) {
                val bankJson = bankArray.optJSONObject(i) ?: continue
                add(
                    QuizBank(
                        id = bankJson.optString("id"),
                        name = bankJson.optString("name"),
                        questions = parseQuestionsArray(bankJson.optJSONArray("questions")),
                        groupName = normalizeBankGroupName(bankJson.optString("groupName", DEFAULT_BANK_GROUP_NAME)),
                        bookName = bankJson.optString("bookName"),
                        materials = parseMaterialsJson(bankJson.optJSONObject("materials"))
                    )
                )
            }
        }
    }

    private fun parseWrongBookJson(text: String?): List<WrongQuestionEntry> {
        if (text.isNullOrBlank()) return emptyList()
        val array = JSONArray(text)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val questionJson = item.optJSONObject("question") ?: continue
                val answerArray = item.optJSONArray("lastAnswer") ?: JSONArray()
                val lastAnswer = buildList {
                    for (index in 0 until answerArray.length()) {
                        add(answerArray.optString(index))
                    }
                }
                val normalizedStatus = WrongStatus.normalize(item.optString("status", WrongStatus.NOT_MASTERED.label))
                val fallbackReviewRightCount = if (normalizedStatus == WrongStatus.MASTERED.label) 2 else 0
                val fallbackStreakCorrectCount = if (normalizedStatus == WrongStatus.MASTERED.label) 2 else 0
                add(
                    WrongQuestionEntry(
                        bankId = item.optString("bankId"),
                        bankName = item.optString("bankName"),
                        question = parseQuestion(questionJson),
                        lastAnswer = lastAnswer,
                        source = item.optString("source"),
                        timestamp = item.optLong("timestamp"),
                        wrongCount = item.optInt("wrongCount", 1),
                        rightCount = item.optInt("rightCount", 0),
                        reviewRightCount = item.optInt("reviewRightCount", fallbackReviewRightCount),
                        streakCorrectCount = item.optInt("streakCorrectCount", fallbackStreakCorrectCount),
                        lastWrongAt = item.optLong("lastWrongAt", item.optLong("timestamp")),
                        lastCorrectAt = if (item.has("lastCorrectAt") && !item.isNull("lastCorrectAt")) item.optLong("lastCorrectAt") else null,
                        status = normalizedStatus,
                        lastReviewedAt = if (item.has("lastReviewedAt") && !item.isNull("lastReviewedAt")) item.optLong("lastReviewedAt") else null,
                        nextReviewAt = if (item.has("nextReviewAt") && !item.isNull("nextReviewAt")) item.optLong("nextReviewAt") else null,
                        reviewLevel = item.optInt("reviewLevel", if (normalizedStatus == WrongStatus.MASTERED.label) 2 else 0)
                    )
                )
            }
        }
    }

    private fun parseSlashedQuestionsJson(text: String?): List<SlashedQuestionEntry> {
        if (text.isNullOrBlank()) return emptyList()
        val array = JSONArray(text)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val bankId = item.optString("bankId")
                val key = item.optString("questionKey")
                if (bankId.isBlank() || key.isBlank()) continue
                add(
                    SlashedQuestionEntry(
                        bankId = bankId,
                        questionKey = key,
                        slashedAt = item.optLong("slashedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun parseFavoriteQuestionsJson(text: String?): List<FavoriteQuestionEntry> {
        if (text.isNullOrBlank()) return emptyList()
        val array = JSONArray(text)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val questionJson = item.optJSONObject("question") ?: continue
                val bankId = item.optString("bankId")
                if (bankId.isBlank()) continue
                add(
                    FavoriteQuestionEntry(
                        bankId = bankId,
                        bankName = item.optString("bankName"),
                        question = parseQuestion(questionJson),
                        favoritedAt = item.optLong("favoritedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun parseSequentialProgressJson(text: String?): Map<String, Int> {
        if (text.isNullOrBlank()) return emptyMap()
        val root = JSONObject(text)
        val result = mutableMapOf<String, Int>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.isNotBlank()) result[key] = root.optInt(key, 0).coerceAtLeast(0)
        }
        return result
    }

    private fun parseStudyRecordsJson(text: String?): List<StudyRecord> {
        if (text.isNullOrBlank()) return emptyList()
        val array = JSONArray(text)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(
                    StudyRecord(
                        id = item.optString("id"),
                        bankId = if (item.has("bankId") && !item.isNull("bankId")) {
                            item.optString("bankId").ifBlank { null }
                        } else {
                            null
                        },
                        bankName = item.optString("bankName"),
                        source = item.optString("source"),
                        title = item.optString("title"),
                        total = item.optInt("total"),
                        correct = item.optInt("correct"),
                        timestamp = item.optLong("timestamp"),
                        durationSeconds = if (item.has("durationSeconds") && !item.isNull("durationSeconds")) {
                            item.optInt("durationSeconds")
                        } else {
                            null
                        },
                        autoSubmitted = item.optBoolean("autoSubmitted"),
                        startedAt = if (item.has("startedAt") && !item.isNull("startedAt")) {
                            item.optLong("startedAt")
                        } else {
                            val durationSeconds = if (item.has("durationSeconds") && !item.isNull("durationSeconds")) item.optInt("durationSeconds") else 0
                            item.optLong("timestamp") - durationSeconds * 1000L
                        },
                        earnedScore = if (item.has("earnedScore") && !item.isNull("earnedScore")) item.optDouble("earnedScore") else null,
                        totalScore = if (item.has("totalScore") && !item.isNull("totalScore")) item.optDouble("totalScore") else null,
                        questionResults = parseStudyQuestionResults(item.optJSONArray("questionResults")),
                        scopeType = item.optString("scopeType").ifBlank { null },
                        scopeName = item.optString("scopeName").ifBlank { null }
                    )
                )
            }
        }
    }


    private fun parseStudyQuestionResults(array: JSONArray?): List<StudyQuestionResult> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val questionJson = item.optJSONObject("question") ?: continue
                val userAnswerArray = item.optJSONArray("userAnswer") ?: JSONArray()
                val userAnswer = buildList {
                    for (index in 0 until userAnswerArray.length()) {
                        add(userAnswerArray.optString(index))
                    }
                }
                val question = parseQuestion(questionJson)
                val userBlankAnswers = parseOrderedStringArray(item.optJSONArray("userBlankAnswers")).ifEmpty {
                    if (MultiBlankSupport.hasStructuredAnswers(question)) userAnswer else emptyList()
                }
                add(
                    StudyQuestionResult(
                        question = question,
                        userAnswer = userAnswer,
                        userBlankAnswers = userBlankAnswers,
                        correct = item.optBoolean("correct"),
                        answerText = item.optString("answerText"),
                        earnedScore = if (item.has("earnedScore") && !item.isNull("earnedScore")) item.optDouble("earnedScore") else null,
                        maxScore = if (item.has("maxScore") && !item.isNull("maxScore")) item.optDouble("maxScore") else null,
                        autoScored = item.optBoolean("autoScored", true),
                        sourceBankId = item.optString("sourceBankId").ifBlank { null },
                        sourceBankName = item.optString("sourceBankName").ifBlank { null }
                    )
                )
            }
        }
    }

    private fun parseQuestionsArray(array: JSONArray?): List<Question> {
        if (array == null) return emptyList()
        val questions = buildList {
            for (i in 0 until array.length()) {
                val questionJson = array.optJSONObject(i) ?: continue
                add(parseQuestion(questionJson))
            }
        }
        return questions
    }

    /** 按题干+选项+答案去重：归一化题干(去空白/LaTeX) + 选项文本拼接 + 答案排序拼接做 key，仅保留首次出现 */
    internal fun dedupeQuestions(questions: List<Question>): List<Question> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<Question>()
        var dropped = 0
        for (q in questions) {
            val key = deduplicationKey(q)
            if (key.isNotBlank() && seen.add(key)) {
                result.add(q)
            } else {
                dropped++
            }
        }
        if (dropped > 0) {
            // println("[QuizRepository] dedupeQuestions: dropped $dropped duplicate(s), ${questions.size} -> ${result.size}")
        }
        return result
    }

    private fun deduplicationKey(q: Question): String {
        // 题干：去空白、去 LaTeX 命令、统一换行
        val stem = q.question
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\\\[a-zA-Z]+\\{?[^}]*\\}?"), "") // 粗略去 LaTeX 命令
            .trim()
        // 选项：按 key 排序拼接
        val opts = q.options
            .sortedBy { it.key }
            .joinToString("|") { it.text.trim() }
        // 答案：排序拼接（防止题干相同、选项相同、但答案不同的题被误合并）
        val ans = q.answer.sorted().joinToString(",")
        return "$stem||$opts||$ans"
    }

    private fun optionKeyForIndex(index: Int): String {
        return ('A'.code + index).toChar().toString()
    }

    private fun parseFlexibleAnswer(questionJson: JSONObject, questionType: QuestionType): List<String> {
        val answerArray = listOf(
            questionJson.optJSONArray("answer"),
            questionJson.optJSONArray("answers"),
            questionJson.optJSONArray("correctAnswer"),
            questionJson.optJSONArray("correctAnswers")
        ).firstOrNull { it != null }
        if (answerArray != null) {
            return buildList {
                for (k in 0 until answerArray.length()) {
                    val value = normalizeJsonAnswerText(answerArray.optString(k))
                    if (value.isNotBlank()) add(value)
                }
            }
        }
        val answerText = listOf(
            questionJson.optString("answer"),
            questionJson.optString("answers"),
            questionJson.optString("correctAnswer"),
            questionJson.optString("correctAnswers")
        ).firstOrNull { it.isNotBlank() }.orEmpty().let(::normalizeJsonAnswerText)
        if (answerText.isBlank()) return emptyList()
        if (questionType == QuestionType.SHORT) return listOf(answerText)
        return answerText
            .split(Regex("[\\s,，;；/|]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    private fun parseQuestion(questionJson: JSONObject): Question {
        val questionType = parseQuestionType(questionJson.optString("type"))
        val optionsArray = questionJson.optJSONArray("options")
        val optionsObject = questionJson.optJSONObject("options")

        val options = buildList {
            when {
                optionsArray != null -> {
                    for (k in 0 until optionsArray.length()) {
                        val optionJson = optionsArray.optJSONObject(k)
                        if (optionJson != null) {
                            val key = optionJson.optString("key").ifBlank { optionKeyForIndex(k) }
                            val text = listOf(
                                optionJson.optString("text"),
                                optionJson.optString("value"),
                                optionJson.optString("content"),
                                optionJson.optString("label")
                            ).firstOrNull { it.isNotBlank() }.orEmpty()
                            add(Option(key = key, text = text))
                        } else {
                            val text = optionsArray.optString(k).trim()
                            if (text.isNotBlank()) add(Option(key = optionKeyForIndex(k), text = text))
                        }
                    }
                }
                optionsObject != null -> {
                    val keys = optionsObject.keys()
                    while (keys.hasNext()) {
                        val key = keys.next().toString()
                        val value = optionsObject.opt(key)
                        val text = when (value) {
                            is JSONObject -> listOf(
                                value.optString("text"),
                                value.optString("value"),
                                value.optString("content"),
                                value.optString("label")
                            ).firstOrNull { it.isNotBlank() }.orEmpty()
                            else -> value?.toString().orEmpty()
                        }.trim()
                        if (key.isNotBlank() && text.isNotBlank()) add(Option(key = key, text = text))
                    }
                }
            }
        }

        val answers = parseFlexibleAnswer(questionJson, questionType)
        val clozeItems = buildList {
            val array = questionJson.optJSONArray("clozeItems") ?: JSONArray()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val optionArray = obj.optJSONArray("options") ?: JSONArray()
                val itemOptions = buildList {
                    for (j in 0 until optionArray.length()) {
                        val choice = optionArray.optJSONObject(j) ?: continue
                        val key = choice.optString("key").trim().uppercase()
                        if (key.isNotBlank()) add(Option(key, choice.optString("text")))
                    }
                }
                add(ClozeItem(
                    number = obj.optInt("number", i + 1),
                    options = itemOptions,
                    answer = obj.optString("answer").trim().uppercase(),
                    analysis = obj.optString("analysis")
                ))
            }
        }

        val imagesArray = questionJson.optJSONArray("images") ?: JSONArray()
        val images = buildList {
            for (k in 0 until imagesArray.length()) {
                val imageJson = imagesArray.optJSONObject(k) ?: continue
                val path = listOf(
                    imageJson.optString("localPath"),
                    imageJson.optString("dataUrl"),
                    imageJson.optString("dataUri"),
                    imageJson.optString("src"),
                    imageJson.optString("url")
                ).firstOrNull { it.isNotBlank() }.orEmpty()
                if (path.isBlank()) continue
                add(
                    QuestionImage(
                        id = imageJson.optString("id"),
                        localPath = path,
                        sourceName = listOf(
                            imageJson.optString("sourceName"),
                            imageJson.optString("name"),
                            imageJson.optString("alt")
                        ).firstOrNull { it.isNotBlank() }.orEmpty(),
                        order = imageJson.optInt("order", k + 1),
                        width = if (imageJson.has("width") && !imageJson.isNull("width")) imageJson.optInt("width") else null,
                        height = if (imageJson.has("height") && !imageJson.isNull("height")) imageJson.optInt("height") else null,
                        sizeBytes = imageJson.optLong("sizeBytes")
                    )
                )
            }
        }

        val rawInk = questionJson.optJSONArray("inkStrokes")
        val cleanInk = parseInkStrokes(rawInk)
        val inkWarning = if (questionJson.has("inkStrokes") &&
            (rawInk == null || cleanInk.size != rawInk.length())) {
            listOf("部分无效或超限手写批注已跳过，题目及答案已正常导入")
        } else emptyList()
        return sanitizeQuestion(
            Question(
                id = questionJson.optString("id"),
                number = questionJson.optString("number"),
                type = questionType,
                question = normalizeJsonMultilineText(questionJson.optString("question")),
                materialId = questionJson.optString("materialId").ifBlank { null },
                sharedGroup = questionJson.optString("sharedGroup").ifBlank { null },
                options = options,
                answer = if (questionType == QuestionType.CLOZE) clozeItems.map { it.answer } else answers,
                clozeItems = clozeItems,
                blankAnswers = parseNestedStringArray(questionJson.optJSONArray("blankAnswers")),
                inkStrokes = cleanInk,
                analysis = normalizeJsonMultilineText(questionJson.optString("analysis")),
                personalAnalysis = questionJson.optString("personalAnalysis", ""),
                category = listOf(
                    questionJson.optString("category"),
                    questionJson.optString("group"),
                    questionJson.optString("volume")
                ).firstOrNull { it.isNotBlank() }.orEmpty(),
                images = images,
                score = parseNullableFiniteDouble(questionJson, "score"),
                subject = questionJson.optString("subject"),
                grade = questionJson.optString("grade"),
                difficulty = questionJson.optString("difficulty"),
                knowledgePoints = parseStringArray(questionJson.optJSONArray("knowledgePoints")),
                tags = parseStringArray(questionJson.optJSONArray("tags")),
                source = questionJson.optString("source"),
                sourceFileId = questionJson.optString("sourceFileId"),
                version = questionJson.optInt("version", 1),
                reviewStatus = questionJson.optString("reviewStatus", "approved"),
                aiConfidence = parseNullableFiniteDouble(questionJson, "aiConfidence"),
                warnings = (parseStringArray(questionJson.optJSONArray("warnings")) + inkWarning).distinct()
            )
        )
    }

    private fun normalizeJsonMultilineText(value: String): String {
        return value.replace("\r\n", "\n").replace('\r', '\n')
    }

    private fun normalizeJsonAnswerText(value: String): String {
        val normalized = normalizeJsonMultilineText(value)
        if ('\n' !in normalized && '\t' !in normalized && "```" !in normalized) {
            return normalized.trim()
        }
        val rows = normalized.split('\n').toMutableList()
        while (rows.isNotEmpty() && rows.first().isBlank()) rows.removeAt(0)
        while (rows.isNotEmpty() && rows.last().isBlank()) rows.removeAt(rows.lastIndex)
        return rows.joinToString("\n")
    }

    private fun parseNullableFiniteDouble(json: JSONObject, key: String): Double? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.optDouble(key).takeIf { it.isFinite() }
    }

    private fun parseQuestionType(rawType: String?): QuestionType {
        val value = rawType.orEmpty().trim()
        if (value.isBlank()) return QuestionType.SINGLE
        return when (value.lowercase(Locale.ROOT).replace("-", "_").replace(" ", "_")) {
            "single", "single_choice", "singlechoice", "choice", "radio" -> QuestionType.SINGLE
            "multiple", "multiple_choice", "multiplechoice", "multi", "checkbox" -> QuestionType.MULTIPLE
            "judge", "judgement", "judgment", "true_false", "truefalse", "boolean" -> QuestionType.JUDGE
            "cloze", "cloze_test", "clozetest" -> QuestionType.CLOZE
            "blank", "fill_blank", "fillblank", "fill_in_blank" -> QuestionType.BLANK
            "short", "subjective", "essay", "qa", "question_answer" -> QuestionType.SHORT
            else -> runCatching { QuestionType.valueOf(value.uppercase(Locale.ROOT)) }.getOrDefault(QuestionType.SINGLE)
        }
    }

    private fun parseStringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val value = array.optString(i).trim()
                if (value.isNotBlank()) add(value)
            }
        }
    }

    private fun parseOrderedStringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                add(array.optString(i))
            }
        }
    }

    private fun parseInkStrokes(array: JSONArray?): List<InkStroke> {
        if (array == null) return emptyList()
        var totalPoints = 0
        return buildList {
            for (index in 0 until minOf(array.length(), InkGeometry.MAX_STROKES)) {
                val item = array.optJSONObject(index) ?: continue
                val pointsJson = item.optJSONArray("points") ?: continue
                if (pointsJson.length() !in 1..InkGeometry.MAX_POINTS_PER_STROKE) continue
                if (totalPoints + pointsJson.length() > InkGeometry.MAX_TOTAL_POINTS) continue
                val points = buildList {
                    for (pointIndex in 0 until pointsJson.length()) {
                        val coords = pointsJson.optJSONArray(pointIndex) ?: continue
                        if (coords.length() != 2) continue
                        add(InkPoint(coords.optDouble(0).toFloat(), coords.optDouble(1).toFloat()))
                    }
                }
                val stroke = InkStroke(
                    tool = item.optString("tool", "pen"),
                    argb = item.optLong("argb", 0xFF2855B1L),
                    widthDp = item.optDouble("widthDp", 2.6).toFloat(),
                    points = points,
                    anchor = item.optString("anchor", ""),
                    referenceHeightDp = item.optDouble("referenceHeightDp", 0.0).toFloat()
                )
                if (InkGeometry.isValid(stroke)) {
                    add(stroke)
                    totalPoints += points.size
                }
            }
        }
    }

    private fun parseNestedStringArray(array: JSONArray?): List<List<String>> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val inner = array.optJSONArray(i)
                if (inner != null) {
                    add(buildList {
                        for (j in 0 until inner.length()) {
                            add(inner.optString(j))
                        }
                    })
                } else {
                    val value = array.optString(i)
                    add(if (value.isBlank()) emptyList() else listOf(value))
                }
            }
        }
    }

    private fun questionsToJsonArray(questions: List<Question>, assetMapping: MutableMap<String, BackupAsset>? = null): JSONArray {
        val questionsArray = JSONArray()
        questions.forEach { question ->
            questionsArray.put(questionToJson(question, assetMapping))
        }
        return questionsArray
    }

    private fun questionToJson(question: Question, assetMapping: MutableMap<String, BackupAsset>? = null): JSONObject {
        val questionJson = JSONObject()
        questionJson.put("id", question.id)
        questionJson.put("number", question.number)
        questionJson.put("type", question.type.name)
        questionJson.put("question", question.question)
        question.materialId?.takeIf { it.isNotBlank() }?.let { questionJson.put("materialId", it) }
        if (!question.sharedGroup.isNullOrBlank()) questionJson.put("sharedGroup", question.sharedGroup)
        questionJson.put("analysis", question.analysis)
        questionJson.put("personalAnalysis", question.personalAnalysis)
        questionJson.put("category", question.category)
        question.score?.takeIf { it.isFinite() }?.let { questionJson.put("score", it) }

        val optionsArray = JSONArray()
        question.options.forEach { option ->
            val optionJson = JSONObject()
            optionJson.put("key", option.key)
            optionJson.put("text", option.text)
            optionsArray.put(optionJson)
        }
        questionJson.put("options", optionsArray)

        val answersArray = JSONArray()
        question.answer.forEach { answersArray.put(it) }
        questionJson.put("answer", answersArray)
        if (question.inkStrokes.isNotEmpty()) {
            val ink = JSONArray()
            question.inkStrokes.forEach { stroke ->
                val points = JSONArray()
                stroke.points.forEach { point ->
                    points.put(JSONArray()
                        .put(kotlin.math.round(point.x * 1000f) / 1000.0)
                        .put(kotlin.math.round(point.yDp * 4f) / 4.0))
                }
                ink.put(JSONObject()
                    .put("tool", stroke.tool)
                    .put("argb", stroke.argb)
                    .put("widthDp", stroke.widthDp.toDouble())
                    .put("points", points)
                    .also { item ->
                        if (stroke.anchor.isNotEmpty()) {
                            item.put("anchor", stroke.anchor)
                            item.put("referenceHeightDp", stroke.referenceHeightDp.toDouble())
                        }
                    })
            }
            questionJson.put("inkStrokes", ink)
        }
        if (question.clozeItems.isNotEmpty()) {
            questionJson.put("clozeItems", JSONArray().also { array ->
                question.clozeItems.forEach { item ->
                    array.put(JSONObject()
                        .put("number", item.number)
                        .put("answer", item.answer)
                        .put("analysis", item.analysis)
                        .put("options", JSONArray().also { opts ->
                            item.options.forEach { option ->
                                opts.put(JSONObject().put("key", option.key).put("text", option.text))
                            }
                        }))
                }
            })
        }
        if (question.blankAnswers.isNotEmpty()) {
            val blankAnswersArray = JSONArray()
            question.blankAnswers.forEach { answers ->
                blankAnswersArray.put(JSONArray(answers))
            }
            questionJson.put("blankAnswers", blankAnswersArray)
        }

        val imagesArray = JSONArray()
        question.images.forEach { image ->
            val imageJson = JSONObject()
            imageJson.put("id", image.id)
            val exportPath = registerBackupAsset(image, assetMapping, question.id)
            imageJson.put("localPath", exportPath ?: image.localPath)
            imageJson.put("sourceName", image.sourceName)
            imageJson.put("order", image.order)
            imageJson.put("width", image.width)
            imageJson.put("height", image.height)
            imageJson.put("sizeBytes", image.sizeBytes)
            imagesArray.put(imageJson)
        }
        questionJson.put("images", imagesArray)
        if (question.subject.isNotBlank()) questionJson.put("subject", question.subject)
        if (question.grade.isNotBlank()) questionJson.put("grade", question.grade)
        if (question.difficulty.isNotBlank()) questionJson.put("difficulty", question.difficulty)
        if (question.knowledgePoints.isNotEmpty()) questionJson.put("knowledgePoints", JSONArray(question.knowledgePoints))
        if (question.tags.isNotEmpty()) questionJson.put("tags", JSONArray(question.tags))
        if (question.source.isNotBlank()) questionJson.put("source", question.source)
        if (question.sourceFileId.isNotBlank()) questionJson.put("sourceFileId", question.sourceFileId)
        questionJson.put("version", question.version)
        if (question.reviewStatus != "approved") questionJson.put("reviewStatus", question.reviewStatus)
        question.aiConfidence?.takeIf { it.isFinite() }?.let { questionJson.put("aiConfidence", it) }
        if (question.warnings.isNotEmpty()) questionJson.put("warnings", JSONArray(question.warnings))
        return questionJson
    }
    private fun registerBackupAsset(image: QuestionImage, assetMapping: MutableMap<String, BackupAsset>?, questionId: String): String? {
        if (assetMapping == null || image.localPath.isBlank()) return null
        // Repeated snapshots may share a file but have different question/image IDs.
        // Every JSON reference must use the one path actually included in the ZIP.
        assetMapping[image.localPath]?.let { return it.backupPath }
        val file = File(image.localPath)
        if (!file.exists() || !file.isFile) return null
        val ext = file.extension.ifBlank { File(image.sourceName).extension.ifBlank { "bin" } }
        val safeQuestionId = questionId.ifBlank { "question" }
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
            .take(80)
            .ifBlank { "question" }
        val safeId = image.id.ifBlank { file.nameWithoutExtension }
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
            .take(80)
            .ifBlank { "asset" }
        val pathHash = java.lang.Integer.toUnsignedString(image.localPath.hashCode(), 36)
        val basePath = "assets/${safeQuestionId}_${image.order.coerceAtLeast(1)}_${safeId}_${pathHash}"
        var backupPath = "$basePath.$ext"
        if (assetMapping.values.any { it.backupPath == backupPath }) {
            backupPath = "${basePath}_${UUID.randomUUID()}.$ext"
        }
        assetMapping[image.localPath] = BackupAsset(backupPath = backupPath, file = file)
        return backupPath
    }

    data class BankImportRequest(
        val groupName: String,   // 科目
        val bookName: String,    // 书（可空串，默认退化回一级）
        val name: String,        // 章节 / 题库名
        val questions: List<Question>
    )

    /** 批量导入结果汇总 */
    data class BankImportSummary(
        val imported: Int,     // 成功导入的数量
        val skipped: Int,      // 已跳过（含重名）
        val failed: Int,       // 失败的数量
        val messages: List<String>  // 失败消息列表
    )

    /**
     * 批量导入函数
     * - 逐条处理每个请求
     * - 当 skipExisting=true 且 groupName+bookName+name 全同时，计入 skipped 并记录消息，不重复落库
     * - 否则调用现有 importBank 落库
     * - 单条失败不影响其它条目（try/catch，计入 failed）
     * - 返回汇总信息
     */
    fun importBanksBatch(
        context: Context,
        requests: List<BankImportRequest>,
        skipExisting: Boolean = true
    ): BankImportSummary {
        var imported = 0
        var skipped = 0
        var failed = 0
        val messages = mutableListOf<String>()

        for (request in requests) {
            try {
                // 检查重名：groupName + bookName + name 全同则视为同一库
                val alreadyExists = banks.any {
                    it.groupName == request.groupName &&
                        it.bookName == request.bookName &&
                        it.name == request.name
                }
                if (skipExisting && alreadyExists) {
                    skipped++
                    messages.add("跳过: 已存在相同科目“${request.groupName}”书“${request.bookName}”章节“${request.name}”")
                    continue
                }

                // 调用现有 importBank 落库
                importBank(
                    context,
                    request.name,
                    request.questions,
                    request.groupName,
                    request.bookName
                )
                imported++
            } catch (e: Exception) {
                failed++
                messages.add("${request.name}: ${e.message ?: "未知错误"}")
            }
        }

        return BankImportSummary(imported = imported, skipped = skipped, failed = failed, messages = messages.toList())
    }
}

/**
 * 批量导入请求数据类
 */
