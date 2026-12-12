package com.yiqiu.shirohaquiz.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.Result
import kotlin.math.sqrt

/**
 * 知识库：按科目导入 Markdown/纯文本，切块后用 embedding 建索引，供 AI 补解析检索。
 *
 * 存储格式（files/knowledge/）：
 *   index.json            —— 元数据：{"subjects":{"科目":{"docs":[{id,title,addedAt,chunks,vectorized}]}}}
 *   chunks_<docId>.json   —— 每本书一个分片：[{id,subject,docId,docTitle,text,chapter,section,page,vec,vectorized}]
 *   .migrated-v2          —— 迁移标记：旧单 index.json（含 chunks）已拆分
 *
 * 这样重建某一本书的向量只重写它自己的分片（20-25MB），不再反复全量重写 45MB 大索引，
 * 根治大文件重建向量卡死/闪退。
 */
object KnowledgeBase {

    data class DocInfo(val id: String, val title: String, val addedAt: Long, val chunkCount: Int, val vectorized: Boolean = false)
    data class ChunkPiece(val text: String, val chapter: String = "", val section: String = "", val page: String = "")
    data class Hit(val subject: String, val docTitle: String, val text: String, val score: Float, val chapter: String = "", val section: String = "", val page: String = "")
    data class ImportResult(val chunks: Int, val vectorized: Boolean, val docId: String)
    data class RebuildResult(val built: Int, val remaining: Int)

    private const val CHUNK_SIZE = 600
    private const val CHUNK_OVERLAP = 100
    private const val TOP_K = 5

    private fun dir(context: Context): File =
        File(context.filesDir, "knowledge").apply { mkdirs() }

    private fun indexFile(context: Context): File = File(dir(context), "index.json")
    private fun migratedFlag(context: Context): File = File(dir(context), ".migrated-v2")
    private fun chunkFile(context: Context, docId: String): File = File(dir(context), "chunks_$docId.json")

    private fun emptyRoot(): JSONObject = JSONObject().put("subjects", JSONObject())

    /**
     * 读取元数据 index.json。首次会自动迁移旧格式（chunks 内嵌在 index.json）到每书分片。
     */
    private fun load(context: Context): JSONObject {
        migrateIfNeeded(context)
        val f = indexFile(context)
        if (!f.exists()) return emptyRoot()
        return runCatching { JSONObject(f.readText()) }
            .getOrElse { emptyRoot() }
    }

    private fun save(context: Context, root: JSONObject) {
        val f = indexFile(context)
        val tmp = File(f.parentFile, "index.json.tmp")
        tmp.writeText(root.toString())
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }

    /** 读取某本书的 chunks 分片。 */
    private fun loadChunks(context: Context, docId: String): JSONArray {
        val f = chunkFile(context, docId)
        if (!f.exists()) return JSONArray()
        return runCatching { JSONArray(f.readText()) }.getOrElse { JSONArray() }
    }

    /** 原子写某本书的 chunks 分片（tmp+rename）。 */
    private fun saveChunks(context: Context, docId: String, chunks: JSONArray) {
        val f = chunkFile(context, docId)
        val tmp = File(f.parentFile, "chunks_${docId}.tmp")
        tmp.writeText(chunks.toString())
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }

    /**
     * 一次性迁移：旧 index.json 里 chunks 内嵌，按 docId 拆成每书分片，index.json 只留元数据。
     * 迁移前备份旧文件；失败保留旧文件、下次再试。
     */
    private fun migrateIfNeeded(context: Context) {
        if (migratedFlag(context).exists()) return
        val f = indexFile(context)
        if (!f.exists()) { migratedFlag(context).writeText("v2"); return }
        val old = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return
        val chunks = old.optJSONArray("chunks") ?: run {
            migratedFlag(context).writeText("v2")
            return
        }
        try {
            // 备份旧单索引
            val bak = File(dir(context), "index.json.bak-pre-split")
            if (!bak.exists()) f.copyTo(bak, overwrite = true)
            // 按 docId 分组
            val byDoc = LinkedHashMap<String, JSONArray>()
            (0 until chunks.length()).forEach { i ->
                val c = chunks.optJSONObject(i) ?: return@forEach
                val docId = c.optString("docId").ifBlank { "unknown" }
                byDoc.getOrPut(docId) { JSONArray() }.put(c)
            }
            byDoc.forEach { (docId, arr) -> saveChunks(context, docId, arr) }
            // index.json 去掉 chunks，只留 subjects 等元数据
            old.remove("chunks")
            save(context, old)
            migratedFlag(context).writeText("v2")
        } catch (e: Exception) {
            // 迁移失败：保留旧文件不动，下次再试
        }
    }

    /** 遍历所有分片汇总 chunks（search/docs/totalChunks 用）。 */
    private fun allChunks(context: Context): JSONArray {
        val out = JSONArray()
        dir(context).listFiles()?.forEach { f ->
            if (f.name.startsWith("chunks_") && f.name.endsWith(".json")) {
                runCatching { JSONArray(f.readText()) }.getOrNull()?.let { arr ->
                    (0 until arr.length()).forEach { i -> arr.optJSONObject(i)?.let { out.put(it) } }
                }
            }
        }
        return out
    }

    fun subjects(context: Context): List<String> {
        val subs = load(context).optJSONObject("subjects") ?: return emptyList()
        return subs.keys().asSequence().toList()
    }

    fun docs(context: Context, subject: String): List<DocInfo> {
        val root = load(context)
        val subs = root.optJSONObject("subjects") ?: return emptyList()
        val s = subs.optJSONObject(subject) ?: return emptyList()
        val arr = s.optJSONArray("docs") ?: return emptyList()
        val chunks = allChunks(context)
        val docsWithoutVec = mutableSetOf<String>()
        (0 until chunks.length()).forEach { i ->
            chunks.optJSONObject(i)?.let { c ->
                val docId = c.optString("docId")
                if (docId.isNotEmpty() && c.optString("vec").isEmpty()) docsWithoutVec.add(docId)
            }
        }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                DocInfo(
                    id = it.optString("id"),
                    title = it.optString("title"),
                    addedAt = it.optLong("addedAt"),
                    chunkCount = it.optInt("chunks"),
                    vectorized = !docsWithoutVec.contains(it.optString("id"))
                )
            }
        }
    }

    fun totalChunks(context: Context): Int = allChunks(context).length()

    /** 把长文切成带重叠的块。 */
    fun chunk(text: String): List<String> {
        val clean = text.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= CHUNK_SIZE) return listOf(clean)
        val out = ArrayList<String>()
        var start = 0
        while (start < clean.length) {
            val end = minOf(start + CHUNK_SIZE, clean.length)
            var cut = end
            if (end < clean.length) {
                val window = clean.substring(start, end)
                val idx = window.lastIndexOfAny(charArrayOf('\n', '。', '；', '.', ';'))
                if (idx > CHUNK_SIZE / 2) cut = start + idx + 1
            }
            out.add(clean.substring(start, cut).trim())
            if (cut >= clean.length) break
            start = maxOf(cut - CHUNK_OVERLAP, start + 1)
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * 带章/节/页定位的切块：逐行扫描章/节/页标记，每块携带当时所在的章/节/页。
     * 标题行本身计入块正文；无任何标记时回退 600 字切块。
     */
    fun chunkWithPos(text: String): List<ChunkPiece> {
        val clean = text.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) return emptyList()
        if (!HAS_POS_MARKER.containsMatchIn(clean)) {
            return chunk(clean).map { ChunkPiece(it, "", "", "") }
        }
        val out = ArrayList<ChunkPiece>()
        val lines = clean.lines()
        var cur = StringBuilder()
        var curChap = ""
        var curSec = ""
        var curPage = ""
        fun flush() {
            val t = cur.toString().trim()
            if (t.isNotEmpty()) out.add(ChunkPiece(t, curChap, curSec, curPage))
            cur.setLength(0)
        }
        fun applyMarkers(line: String) {
            val chap = CHAPTER_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (chap != null) { curChap = "第${chap}章"; curSec = ""; curPage = ""; return }
            val sec = SECTION_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (sec != null) { curSec = "第${sec}节"; curPage = ""; return }
            val page = PAGE_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (page != null) curPage = "第${page}页"
        }
        for (line in lines) {
            applyMarkers(line)
            if (cur.length + line.length + 1 > CHUNK_SIZE && cur.isNotEmpty()) flush()
            cur.append(line).append('\n')
        }
        flush()
        return out.filter { it.text.isNotBlank() }
    }

    private val CHAPTER_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)章""")
    private val SECTION_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)节""")
    private val PAGE_MARKER = Regex("""第([0-9]+)页""")
    private val HAS_POS_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)[章节]|第[0-9]+页""")

    /**
     * 导入一篇文档：切块 → 调 embedding → 落库（分片）。
     */
    fun importDocument(
        context: Context,
        subject: String,
        title: String,
        text: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ): ImportResult {
        onProgress?.invoke("切块中", 0, 0)
        val pieces = chunkWithPos(text)
        require(pieces.isNotEmpty()) { "文档内容为空，无法导入。" }

        val root = load(context)
        val subjects = root.optJSONObject("subjects") ?: JSONObject().also { root.put("subjects", it) }
        val subjectObj = subjects.optJSONObject(subject) ?: JSONObject()
            .put("docs", JSONArray()).also { subjects.put(subject, it) }
        val docs = subjectObj.optJSONArray("docs") ?: JSONArray().also { subjectObj.put("docs", it) }

        val docId = "doc_" + System.currentTimeMillis()
        val piecesJson = JSONArray()
        pieces.forEachIndexed { i, piece ->
            piecesJson.put(
                JSONObject()
                    .put("id", "${docId}_$i")
                    .put("subject", subject)
                    .put("docId", docId)
                    .put("docTitle", title)
                    .put("text", piece.text)
                    .put("chapter", piece.chapter)
                    .put("section", piece.section)
                    .put("page", piece.page)
                    .put("vec", "")
                    .put("vectorized", false)
            )
        }
        // 写入该书分片 + 元数据
        saveChunks(context, docId, piecesJson)
        docs.put(
            JSONObject()
                .put("id", docId)
                .put("title", title)
                .put("addedAt", System.currentTimeMillis())
                .put("chunks", pieces.size)
                .put("vectorized", false)
        )
        save(context, root)

        onProgress?.invoke("建向量", 0, pieces.size)
        val rebuild = rebuildVectors(
            context = context,
            docId = docId,
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            embeddingModel = embeddingModel
        ) { done, total -> onProgress?.invoke("建向量", done, total) }
        val vectorized = rebuild.getOrNull()?.let { it.built + it.remaining > 0 } ?: false
        return ImportResult(pieces.size, vectorized, docId)
    }

    /**
     * 给已有文档补建向量（断点续传）：只改该书的 chunks 分片（20-25MB），
     * 每批成功后写回该书分片，中断不丢进度。每 SAVE_EVERY 批落盘一次，降低 IO。
     */
    fun rebuildVectors(
        context: Context,
        docId: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String,
        batchSize: Int = 8,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): Result<RebuildResult> {
        val chunks = loadChunks(context, docId)
        if (chunks.length() == 0) return Result.failure(IllegalStateException("没有可用的文本块"))

        val targetIndices = mutableListOf<Int>()
        val texts = mutableListOf<String>()
        var alreadyVecCount = 0
        for (i in 0 until chunks.length()) {
            val c = chunks.optJSONObject(i) ?: continue
            if (c.optString("vec").isBlank()) {
                val text = c.optString("text")
                if (text.isNotBlank()) { targetIndices.add(i); texts.add(text) }
            } else alreadyVecCount++
        }

        val remainingTotal = targetIndices.size
        if (remainingTotal == 0) {
            markDocVectorized(context, docId)
            onProgress?.invoke(alreadyVecCount, alreadyVecCount)
            return Result.success(RebuildResult(built = 0, remaining = alreadyVecCount))
        }

        onProgress?.invoke(0, remainingTotal)
        val batches = texts.chunked(batchSize)
        val saveEvery = 8 // 每 8 批（64 块）落盘一次，减少全分片重写次数
        var built = 0
        var dirty = false
        batches.forEachIndexed { batchIndex, batch ->
            val batchNo = batchIndex + 1
            val batchVecs = runCatching {
                ShirohaAiClient.embedTexts(apiBaseUrl, apiKey, embeddingModel, batch, inputType = "passage", batchSize = batchSize)
            }.getOrElse {
                if (dirty) saveChunks(context, docId, chunks)
                return Result.failure(IllegalStateException("网络中断（第 $batchNo/${batches.size} 批失败，已成功 $built 块）。可再点一次继续，会从断点接着补。"))
            }
            if (batchVecs.size != batch.size) {
                if (dirty) saveChunks(context, docId, chunks)
                return Result.failure(IllegalStateException("向量数量不匹配：期望 ${batch.size}，实际 ${batchVecs.size}"))
            }
            for (i in batch.indices) {
                val c = chunks.optJSONObject(targetIndices[batchIndex * batchSize + i]) ?: continue
                c.put("vec", encode(batchVecs[i]))
                c.put("vectorized", true)
            }
            built += batch.size
            dirty = true
            if (batchNo % saveEvery == 0 || batchNo == batches.size) {
                saveChunks(context, docId, chunks)
                dirty = false
            }
            onProgress?.invoke(built, remainingTotal)
        }
        if (dirty) saveChunks(context, docId, chunks)
        markDocVectorized(context, docId)
        return Result.success(RebuildResult(built = built, remaining = alreadyVecCount))
    }

    private fun markDocVectorized(context: Context, docId: String): Boolean {
        val root = load(context)
        val subjects = root.optJSONObject("subjects") ?: return false
        var found = false
        subjects.keys().forEach { subjName ->
            val subjectObj = subjects.optJSONObject(subjName) ?: return@forEach
            val docs = subjectObj.optJSONArray("docs") ?: return@forEach
            for (i in 0 until docs.length()) {
                val d = docs.optJSONObject(i) ?: continue
                if (d.optString("id") == docId) { d.put("vectorized", true); found = true }
            }
        }
        if (found) save(context, root)
        return found
    }

    fun deleteDocument(context: Context, subject: String, docId: String) {
        val root = load(context)
        val subjects = root.optJSONObject("subjects") ?: return
        val subjectObj = subjects.optJSONObject(subject) ?: return
        val docs = subjectObj.optJSONArray("docs") ?: return
        val keptDocs = JSONArray()
        for (i in 0 until docs.length()) {
            val d = docs.optJSONObject(i) ?: continue
            if (d.optString("id") != docId) keptDocs.put(d)
        }
        subjectObj.put("docs", keptDocs)
        save(context, root)
        chunkFile(context, docId).delete()
    }

    /** 检索：先取向量按余弦相似度取 topK；向量不可用时降级为中文二元组重叠打分。 */
    fun search(
        context: Context,
        subject: String?,
        query: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String,
        topK: Int = TOP_K,
        useVector: Boolean = false
    ): List<Hit> {
        if (query.isBlank()) return emptyList()
        val chunks = allChunks(context)
        if (chunks.length() == 0) return emptyList()
        val qVec = if (useVector) {
            runCatching {
                ShirohaAiClient.embedTexts(apiBaseUrl, apiKey, embeddingModel, listOf(query), inputType = "query").firstOrNull()
            }.getOrNull()
        } else null
        val scored = ArrayList<Triple<Float, String, JSONObject>>()
        for (i in 0 until chunks.length()) {
            val c = chunks.optJSONObject(i) ?: continue
            if (subject != null && c.optString("subject") != subject) continue
            val score = if (qVec != null) {
                val v = decode(c.optString("vec")) ?: continue
                cosine(qVec, v)
            } else bigramOverlapScore(query, c.optString("text"))
            scored.add(Triple(score, c.optString("text"), c))
        }
        // 保护：向量检索若最高分过低（模型不匹配/语义不相关），自动回退 bigram 重算，
        // 保证"改向量"只会让命中变好、不会更差。
        val useBigramFallback = qVec != null &&
            (scored.isEmpty() || scored.maxOf { it.first } < 0.25f)
        if (useBigramFallback) {
            scored.clear()
            for (i in 0 until chunks.length()) {
                val c = chunks.optJSONObject(i) ?: continue
                if (subject != null && c.optString("subject") != subject) continue
                scored.add(Triple(bigramOverlapScore(query, c.optString("text")), c.optString("text"), c))
            }
        }
        return scored.sortedByDescending { it.first }.take(topK).map {
            Hit(it.third.optString("subject"), it.third.optString("docTitle"), it.second, it.first,
                it.third.optString("chapter"), it.third.optString("section"), it.third.optString("page"))
        }
    }

    private fun bigramOverlapScore(query: String, text: String): Float {
        val qBigrams = bigrams(query)
        if (qBigrams.isEmpty()) return 0f
        val tBigrams = bigrams(text)
        if (tBigrams.isEmpty()) return 0f
        return qBigrams.intersect(tBigrams).size.toFloat() / qBigrams.size
    }

    private fun bigrams(s: String): Set<String> {
        val out = mutableSetOf<String>()
        for (i in 0 until s.length - 1) out.add(s.substring(i, i + 2))
        return out
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        val d = sqrt(na) * sqrt(nb)
        return if (d == 0f) 0f else dot / d
    }

    private fun encode(v: FloatArray): String {
        val bytes = ByteArray(v.size * 4)
        for (i in v.indices) {
            val bits = java.lang.Float.floatToIntBits(v[i])
            bytes[i * 4] = (bits and 0xFF).toByte()
            bytes[i * 4 + 1] = ((bits shr 8) and 0xFF).toByte()
            bytes[i * 4 + 2] = ((bits shr 16) and 0xFF).toByte()
            bytes[i * 4 + 3] = ((bits shr 24) and 0xFF).toByte()
        }
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    private fun decode(s: String): FloatArray? {
        if (s.isBlank()) return null
        val bytes = runCatching { android.util.Base64.decode(s, android.util.Base64.NO_WRAP) }.getOrNull() ?: return null
        if (bytes.size % 4 != 0) return null
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) {
            val b0 = bytes[i * 4].toInt() and 0xFF
            val b1 = bytes[i * 4 + 1].toInt() and 0xFF
            val b2 = bytes[i * 4 + 2].toInt() and 0xFF
            val b3 = bytes[i * 4 + 3].toInt() and 0xFF
            out[i] = java.lang.Float.intBitsToFloat(b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24))
        }
        return out
    }
}
