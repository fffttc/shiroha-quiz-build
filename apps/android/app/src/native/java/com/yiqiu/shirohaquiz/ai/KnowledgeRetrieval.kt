package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.util.Log
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 知识库检索入口：把「题干 + 选项 + 我的作答」当查询，取回最相关的若干资料片段，
 * 交给 AI 补解析时一并参考。任何失败都静默降级为空列表，不能影响正常补解析。
 */
object KnowledgeRetrieval {

    /**
     * 知识库检索入口：把「题干 + 选项 + 我的作答」当查询，取回最相关的若干资料片段，
     * 交给 AI 补解析时一并参考。任何失败都静默降级为空列表，不能影响正常补解析。
     *
     * @param topK 返回片段数上限，默认 5。同一 subject 范围内全部章节均可命中（不限当前章节）。
     *             单段仍限 200 字，总条数不超过 topK。若命中跨章片段，至少保留 1 条。
     */
    suspend fun snippets(
        context: Context,
        question: Question,
        userAnswer: List<String> = emptyList(),
        topK: Int = 5,
        subject: String? = null,
        // 默认改用向量（语义）检索：旧的 bigram 2字匹配容易被"药物/作用"等泛词干扰，
        // 导致措辞对不上就检索不到（时好时坏）。向量检索按语义相似度排序，命中更稳。
        // 若向量接口失败（换模型/网络抖动），KnowledgeBase.search 内部会自动降级回 bigram，安全。
        useVector: Boolean = true
    ): List<String> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        runCatching {
        if (KnowledgeBase.totalChunks(context) == 0) return@withContext emptyList()
        val query = buildString {
            append(question.question).append('\n')
            question.options.forEach { append(it.text).append('\n') }
            if (userAnswer.isNotEmpty()) append("我的作答：").append(userAnswer.joinToString(","))
        }
        // 放宽章节限制：subject 不再用于过滤，同一 subject 范围内全部章节均可命中
        val hits = KnowledgeBase.search(
            context = context,
            subject = null,
            query = query,
            apiBaseUrl = QuizRepository.aiApiBaseUrl,
            apiKey = QuizRepository.aiApiKey,
            embeddingModel = QuizRepository.aiEmbeddingModel,
            topK = topK * 2, // 多取一倍，以便从中挑出跨章片段
            useVector = useVector
        )
        val questionCategory = question.category
        val sameChapter = hits.filter { it.subject == questionCategory }
        val otherChapter = hits.filter { it.subject != questionCategory }
        val result = mutableListOf<String>()
        // 片段前缀统一带章/节定位（章/节是导入时按标题写入的；旧索引无此字段则显示"无"）
        fun prefix(index: Int, hit: KnowledgeBase.Hit): String {
            val chap = hit.chapter.ifBlank { "无" }
            val sec = hit.section.ifBlank { "无" }
            val page = hit.page.ifBlank { "无" }
            return "【片段$index｜来源:${hit.docTitle}｜科目:${hit.subject}｜章:$chap｜节:$sec｜页码:$page】"
        }
        // 第0条：来源说明——出处照抄片段前缀里的章/节（不强求页码）
        result.add("【片段来源说明】列表里的【片段N｜来源:书名｜科目:…｜章:…｜节:…｜页码:…】仅供判断相关性。出处照抄片段前缀的「来源」书名+章/节（格式〔书名·第X章 第Y节〕）；书名逐字照抄来源字段、不得改写，页码仅当正文确实出现时才写。若章/节都为「无」，才写〔出处待补〕。")
        // 先取本章节（相关度优先），再补跨章（至少 1 条，若有候选）
        for (hit in sameChapter) {
            if (result.size >= topK + 1) break
            result.add("${prefix(result.size, hit)}${hit.text.take(200)}")
        }
        var crossAdded = false
        for (hit in otherChapter) {
            if (result.size >= topK + 1) break
            result.add("${prefix(result.size, hit)}${hit.text.take(200)}")
            crossAdded = true
        }
        // 若本章节已满 topK 且有跨章候选但尚未加入，替换掉最后一条本章节
        if (result.size == topK + 1 && sameChapter.size >= topK && otherChapter.isNotEmpty() && !crossAdded) {
            result.removeAt(topK)
            val h = otherChapter.first()
            result.add("${prefix(topK, h)}${h.text.take(200)}")
        }
        val snippets = result
        val dt = System.currentTimeMillis() - t0
        Log.i("AiAnalysis", "retrieval ${dt}ms, snippets=${snippets.size}, vector=$useVector")
        snippets
    }.getOrDefault(emptyList())
}
}
