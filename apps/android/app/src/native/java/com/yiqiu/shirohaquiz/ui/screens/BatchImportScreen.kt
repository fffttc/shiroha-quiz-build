package com.yiqiu.shirohaquiz.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yiqiu.shirohaquiz.state.QuizBank
import com.yiqiu.shirohaquiz.state.QuizRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/** 单个待导入库的可编辑副本。 */
private data class EditingBank(
    val index: Int,
    val bank: QuizBank,
    val groupName: String,
    val bookName: String,
    val name: String
)

private const val MAX_FILE_BYTES = 50L * 1024 * 1024

/** 从字节里提取出所有待解析的 JSON 文本；支持 zip 包（包内多个 .json）与单个 json 文件。 */
private fun extractJsonTexts(fileName: String, bytes: ByteArray): List<Pair<String, String>> {
    val isZip = bytes.size >= 4 &&
        bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
    if (!isZip) {
        return listOf(fileName to bytes.toString(StandardCharsets.UTF_8))
    }
    val out = mutableListOf<Pair<String, String>>()
    java.util.zip.ZipInputStream(bytes.inputStream().buffered()).use { zis ->
        while (true) {
            val entry = zis.nextEntry ?: break
            if (!entry.isDirectory && entry.name.lowercase().endsWith(".json")) {
                val text = zis.readBytes().toString(StandardCharsets.UTF_8)
                out.add(entry.name to text)
            }
            zis.closeEntry()
        }
    }
    return out
}

@Composable
fun BatchImportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var pending by remember { mutableStateOf<List<EditingBank>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    var resultText by remember { mutableStateOf("") }
    var askLeave by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        loading = true
        message = ""
        errors = emptyList()
        resultText = ""
        scope.launch {
            val parsed = withContext(Dispatchers.IO) { parsePicked(context, uris) }
            pending = parsed.first
            errors = parsed.second
            loading = false
            message = if (pending.isEmpty()) "没有解析到可导入的题库" else "已解析 ${pending.size} 个题库"
        }
    }

    BackHandler {
        if (importing) askLeave = true else onBack()
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(onClick = { if (importing) askLeave = true else onBack() }) { Text("返回") }
            Text(
                text = "批量导入",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 4.dp)
            )
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "选择多个 JSON 题库文件，逐个确认归属后一次性导入。重复（科目+书+章节全同）会自动跳过。",
            style = MaterialTheme.typography.bodySmall
        )

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { picker.launch(arrayOf("application/json", "application/zip", "application/x-zip-compressed", "*/*")) },
                enabled = !loading && !importing
            ) { Text("选择 JSON/压缩包") }
            TextButton(
                onClick = {
                    pending = emptyList()
                    errors = emptyList()
                    resultText = ""
                    message = ""
                },
                enabled = !loading && !importing
            ) { Text("清空") }
        }

        if (message.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(text = message, style = MaterialTheme.typography.bodySmall)
        }

        if (loading) {
            Spacer(Modifier.height(10.dp))
            CircularProgressIndicator()
        }

        if (errors.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            errors.forEach { err ->
                Text(
                    text = "· $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Column(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            pending.forEachIndexed { i, item ->
                Text(
                    text = "${item.bank.name}　${item.bank.questions.size} 题",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = "原归属：${item.bank.groupName.ifBlank { "未分组" }} / ${item.bank.bookName.ifBlank { "—" }}",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = item.groupName,
                    onValueChange = { v ->
                        pending = pending.toMutableList().also { list ->
                            list[i] = list[i].copy(groupName = v)
                        }
                    },
                    label = { Text("科目（分组）") },
                    singleLine = true,
                    enabled = !importing,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.bookName,
                    onValueChange = { v ->
                        pending = pending.toMutableList().also { list ->
                            list[i] = list[i].copy(bookName = v)
                        }
                    },
                    label = { Text("书 / 章（可空）") },
                    singleLine = true,
                    enabled = !importing,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.name,
                    onValueChange = { v ->
                        pending = pending.toMutableList().also { list ->
                            list[i] = list[i].copy(name = v)
                        }
                    },
                    label = { Text("章节 / 题库名") },
                    singleLine = true,
                    enabled = !importing,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                HorizontalDivider()
                Spacer(Modifier.height(6.dp))
            }
        }

        if (resultText.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(text = resultText, style = MaterialTheme.typography.bodyMedium)
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    importing = true
                    resultText = ""
                    scope.launch {
                        val summary = withContext(Dispatchers.IO) { doImport(context, pending) }
                        importing = false
                        resultText = "导入完成：成功 ${summary.imported} 个，跳过 ${summary.skipped} 个，失败 ${summary.failed} 个" +
                            if (summary.messages.isEmpty()) "" else "\n" + summary.messages.take(5).joinToString("\n")
                        if (summary.imported > 0) pending = emptyList()
                    }
                },
                enabled = pending.isNotEmpty() && !importing && !loading
            ) { Text(if (importing) "导入中…" else "确认导入（${pending.size}）") }
        }
    }

    if (askLeave) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askLeave = false },
            title = { Text("正在导入") },
            text = { Text("导入尚未完成，离开可能中断本次导入。确定返回吗？") },
            confirmButton = {
                TextButton(onClick = { askLeave = false; onBack() }) { Text("确定返回") }
            },
            dismissButton = {
                TextButton(onClick = { askLeave = false }) { Text("继续等待") }
            }
        )
    }
}

/** 读取并解析用户选中的多个文件；返回（可编辑列表, 错误说明列表）。 */
private fun parsePicked(
    context: android.content.Context,
    uris: List<Uri>
): Pair<List<EditingBank>, List<String>> {
    val out = mutableListOf<EditingBank>()
    val errs = mutableListOf<String>()
    var index = 0
    for (uri in uris) {
        val name = uri.lastPathSegment ?: "未命名文件"
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                errs.add("$name：读取为空")
                continue
            }
            if (bytes.size > MAX_FILE_BYTES) {
                errs.add("$name：文件超过 50MB，已跳过")
                continue
            }
            val texts = extractJsonTexts(name, bytes)
            if (texts.isEmpty()) {
                errs.add("$name：压缩包里没有 .json 文件")
                continue
            }
            for ((entryName, text) in texts) {
                val preview = QuizRepository.parseImportJsonPreview(text)
                if (preview == null || preview.banks.isEmpty()) {
                    errs.add("$entryName：不是可识别的题库 JSON（${preview?.message ?: "解析失败"}）")
                    continue
                }
                preview.banks.forEach { bank ->
                    out.add(
                        EditingBank(
                            index = index++,
                            bank = bank,
                            groupName = bank.groupName,
                            bookName = bank.bookName,
                            name = bank.name
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            errs.add("$name：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
        }
    }
    return out to errs
}

/** 把编辑后的列表交给数据层落库。 */
private fun doImport(
    context: android.content.Context,
    pending: List<EditingBank>
): QuizRepository.BankImportSummary {
    val requests = pending.map { item ->
        QuizRepository.BankImportRequest(
            groupName = item.groupName.trim().ifBlank { "未分组" },
            bookName = item.bookName.trim(),
            name = item.name.trim().ifBlank { "导入题库" },
            questions = item.bank.questions
        )
    }
    return QuizRepository.importBanksBatch(context, requests, skipExisting = true)
}
