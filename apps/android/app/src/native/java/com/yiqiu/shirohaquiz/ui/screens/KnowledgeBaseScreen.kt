package com.yiqiu.shirohaquiz.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yiqiu.shirohaquiz.ai.KnowledgeBase
import com.yiqiu.shirohaquiz.state.QuizRepository
import com.yiqiu.shirohaquiz.ui.components.GlassCard
import com.yiqiu.shirohaquiz.ui.components.ShirohaHeader
import com.yiqiu.shirohaquiz.ui.theme.ShirohaSpacing
import kotlin.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 知识库：按科目导入 Markdown / 纯文本，导入时切块并建向量索引；
 * 练习页「AI 补解析」会检索相关片段一并送给模型。
 */
@Composable
fun KnowledgeBaseScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var subject by remember { mutableStateOf(KnowledgeBase.subjects(context).firstOrNull() ?: "分析化学") }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    var newSubjectDialog by remember { mutableStateOf(false) }
    var newSubjectName by remember { mutableStateOf("") }

    var rebuildProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var rebuildingDocId by remember { mutableStateOf<String?>(null) }
    // 导入进度：stage=切块中/建向量，done/total。让用户看得见进度、知道是否卡住。
    var importProgress by remember { mutableStateOf<Triple<String, Int, Int>?>(null) }

    val allSubjects = (KnowledgeBase.subjects(context) + QuizRepository.banks.map { it.groupName }).distinct()

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = "正在读取文件…"
        importProgress = Triple("读取文件", 0, 0)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val name = queryDisplayName(context, uri) ?: "未命名文档"
                    val text = context.contentResolver.openInputStream(uri)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    } ?: throw IllegalStateException("无法读取该文件")
                    val result = KnowledgeBase.importDocument(
                        context = context,
                        subject = subject.trim(),
                        title = name,
                        text = text,
                        apiBaseUrl = QuizRepository.aiApiBaseUrl,
                        apiKey = QuizRepository.aiApiKey,
                        embeddingModel = QuizRepository.aiEmbeddingModel
                    ) { stage, done, total ->
                        importProgress = Triple(stage, done, total)
                    }
                    "已导入《$name》，切块 ${result.chunks} 个，${if (result.vectorized) "已建向量" else "未建向量（可点重建向量补，断点续传）"}"
                }
            }
            busy = false
            importProgress = null
            status = result.getOrElse { "导入失败：${it.message ?: "未知错误"}" }
            refreshTick++
        }
    }

    Column(
        modifier = Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = ShirohaSpacing.Xl, vertical = ShirohaSpacing.Sm),
        verticalArrangement = Arrangement.spacedBy(ShirohaSpacing.Lg)
    ) {
        ShirohaHeader(
            kicker = "知识库",
            title = "知识库",
            subtitle = "导入 Markdown/纯文本，按科目建索引；AI 补解析会引用相关片段"
        )

        GlassCard {
            Text("导入不需要 AI 接口：先切块落本地，向量接口不可用时降级为关键词匹配。", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "科目：$subject",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    enabled = !busy,
                    onClick = { expanded = true }
                ) { Text("选择科目 ▾") }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                allSubjects.forEach { sub ->
                    DropdownMenuItem(
                        text = { Text(sub) },
                        onClick = { subject = sub; expanded = false }
                    )
                }
                DropdownMenuItem(
                    text = { Text("＋ 新建科目…") },
                    onClick = { newSubjectDialog = true; expanded = false }
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    enabled = !busy && subject.isNotBlank(),
                    onClick = { picker.launch(arrayOf("text/plain", "text/markdown", "application/octet-stream")) }
                ) { Text(if (busy) "处理中…" else "选择 Markdown/TXT 导入") }
                Spacer(Modifier.weight(1f))
                Text(
                    "共 ${KnowledgeBase.totalChunks(context)} 块（刷新 $refreshTick）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            importProgress?.let { (stage, done, total) ->
                Spacer(Modifier.height(6.dp))
                val label = if (total > 0) "$stage $done / $total（${done * 100 / total}%）" else "$stage…"
                Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                LinearProgressIndicator(
                    progress = if (total > 0) done.toFloat() / total else 0f,
                    modifier = Modifier.fillMaxWidth().height(4.dp)
                )
            }
            status?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        val subjects = KnowledgeBase.subjects(context)
        if (subjects.isEmpty()) {
            GlassCard { Text("还没有导入任何资料。", style = MaterialTheme.typography.bodyMedium) }
        } else {
            subjects.forEach { sub ->
                GlassCard {
                    Text(sub, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    val docs = KnowledgeBase.docs(context, sub)
                    if (docs.isEmpty()) {
                        Text("（空）", style = MaterialTheme.typography.bodySmall)
                    } else {
                        docs.forEach { doc ->
                            val isRebuilding = rebuildingDocId == doc.id
                            val progress = if (isRebuilding) rebuildProgress else null
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(doc.title, style = MaterialTheme.typography.bodyMedium)
                                    Text("${doc.chunkCount} 块 ${if (doc.vectorized) "·已建向量" else "·未建向量"}", style = MaterialTheme.typography.bodySmall)
                                    if (progress != null) {
                                        Text("重建向量 ${progress.first} / ${progress.second}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                        LinearProgressIndicator(
                                            modifier = Modifier.fillMaxWidth(),
                                            progress = progress.first.toFloat() / progress.second
                                        )
                                    }
                                }
                                TextButton(onClick = {
                                    KnowledgeBase.deleteDocument(context, sub, doc.id)
                                    refreshTick++
                                }) { Text("删除") }
                                TextButton(
                                    enabled = !busy && !isRebuilding,
                                    onClick = {
                                        val total = doc.chunkCount
                                        rebuildingDocId = doc.id
                                        rebuildProgress = 0 to total
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                val result = KnowledgeBase.rebuildVectors(
                                                    context = context,
                                                    docId = doc.id,
                                                    apiBaseUrl = QuizRepository.aiApiBaseUrl,
                                                    apiKey = QuizRepository.aiApiKey,
                                                    embeddingModel = QuizRepository.aiEmbeddingModel,
                                                    onProgress = { done, total ->
                                                        scope.launch(Dispatchers.Main.immediate) {
                                                            rebuildProgress = done to total
                                                        }
                                                    }
                                                )
                                                scope.launch(Dispatchers.Main.immediate) {
                                                    rebuildingDocId = null
                                                    rebuildProgress = null
                                                    when {
                                                        result.isSuccess -> {
                                                            val rb = result.getOrElse { KnowledgeBase.RebuildResult(0, 0) }
                                                            status = if (rb.remaining > 0) "已为《${doc.title}》补 ${rb.built} 块向量，还剩 ${rb.remaining} 块" else "已为《${doc.title}》补 ${rb.built} 块向量"
                                                        }
                                                        result.isFailure -> {
                                                            val e = result.exceptionOrNull()
                                                            val msg = e?.message ?: "未知错误"
                                                            status = "重建失败：$msg 可再点一次「重建向量」继续，已完成的不会重算。"
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                ) { Text(if (isRebuilding) "重建中…" else "重建向量") }
                            }
                        }
                    }
                }
            }
        }

        TextButton(onClick = onBack) { Text("返回") }
    }

    if (newSubjectDialog) {
        AlertDialog(
            onDismissRequest = { newSubjectDialog = false },
            title = { Text("新建科目") },
            text = {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    OutlinedTextField(
                        value = newSubjectName,
                        onValueChange = { newSubjectName = it },
                        label = { Text("科目名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newSubjectName.isNotBlank(),
                    onClick = {
                        subject = newSubjectName.trim()
                        newSubjectDialog = false
                        newSubjectName = ""
                    }
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        newSubjectDialog = false
                        newSubjectName = ""
                    }
                ) { Text("取消") }
            }
        )
    }
}

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String? {
    val cursor = context.contentResolver.query(uri, null, null, null, null) ?: return null
    return cursor.use {
        val idx = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && it.moveToFirst()) it.getString(idx) else null
    }
}
