package com.yiqiu.shirohaquiz.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

private fun readAsset(context: Context, path: String): String = try {
    context.assets.open(path).bufferedReader().use { it.readText() }
} catch (e: Exception) {
    "规则文件未找到：$path"
}

@Composable
fun ImportRulesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var showBrief by remember { mutableStateOf(true) }
    val briefText = remember { readAsset(context, "import_rules/rules_brief.md") }
    val fullText = remember { readAsset(context, "import_rules/rules_full.md") }
    val currentText = if (showBrief) briefText else fullText
    val clipboard = LocalClipboardManager.current

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(currentText.toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("返回") }
            Text(
                text = "题目导入规则",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 4.dp)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { showBrief = true }) {
                Text(if (showBrief) "● 精炼版" else "○ 精炼版")
            }
            TextButton(onClick = { showBrief = false }) {
                Text(if (!showBrief) "● 完整版" else "○ 完整版")
            }
        }

        SelectionContainer(modifier = Modifier.weight(1f)) {
            Text(
                text = currentText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = { clipboard.setText(AnnotatedString(currentText)) }) {
                Text("复制")
            }
            TextButton(
                onClick = {
                    exportLauncher.launch(
                        if (showBrief) "题目导入规则-精炼版.md" else "题目导入格式手册.md"
                    )
                }
            ) {
                Text("导出 .md")
            }
        }
    }
}
