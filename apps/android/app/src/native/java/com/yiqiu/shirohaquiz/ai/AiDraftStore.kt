package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.content.SharedPreferences

/**
 * 补解析草稿纯字符串持久化（禁止 Gson/TypeToken）。
 * key = sessionKey (bankId#qid#occ)，value = 解析文本；另存 key+".ts" 为写入时间戳。
 * 不写题库 analysis 字段，不碰 personalAnalysis。
 */
object AiDraftStore {

    private const val PREFS_NAME = "ai_drafts"
    private const val MAX_ENTRIES = 200
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    fun save(ctx: Context, sessionKey: String, text: String) {
        val prefs: SharedPreferences = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(sessionKey, text).putLong("${sessionKey}.ts", System.currentTimeMillis()).apply()
        trimIfNeeded(prefs)
    }

    fun load(ctx: Context, sessionKey: String): String? {
        val prefs: SharedPreferences = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ts = prefs.getLong("${sessionKey}.ts", 0L)
        if (ts == 0L || System.currentTimeMillis() - ts > MAX_AGE_MS) return null
        return prefs.getString(sessionKey, null)
    }

    fun clear(ctx: Context, sessionKey: String) {
        val prefs: SharedPreferences = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(sessionKey).remove("${sessionKey}.ts").apply()
    }

    private fun trimIfNeeded(prefs: SharedPreferences) {
        val all = prefs.getAll()
        if (all.size <= MAX_ENTRIES) return
        val tsEntries = all.filterKeys { it.endsWith(".ts") }.map { it.key to it.value }
            .sortedBy { (it.second as? Long) ?: 0L }
        val toRemove = tsEntries.take(20).map { it.first.removeSuffix(".ts") }
        prefs.edit().apply { toRemove.forEach { remove(it); remove("$it.ts") } }
    }
}
