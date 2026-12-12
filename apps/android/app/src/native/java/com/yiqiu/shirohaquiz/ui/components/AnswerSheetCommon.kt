package com.yiqiu.shirohaquiz.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.util.Log
import android.widget.Toast
import com.yiqiu.shirohaquiz.state.QuizRepository
import com.yiqiu.shirohaquiz.state.QuizRepository.ChapterStat
import com.yiqiu.shirohaquiz.ui.theme.ShirohaColors
import com.yiqiu.shirohaquiz.ui.theme.ShirohaDimens
import com.yiqiu.shirohaquiz.ui.theme.ShirohaRadius

internal enum class PracticeAnswerSheetStatus {
    UNANSWERED,
    ANSWERED,
    CORRECT,
    INCORRECT,
    PENDING_REVIEW,
    LOCKED
}

internal data class PracticeAnswerSheetEntry(
    val index: Int,
    val number: Int,
    val current: Boolean,
    val status: PracticeAnswerSheetStatus,
    val enabled: Boolean,
    val displayLabel: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PracticeAnswerSheetDialog(
    entries: List<PracticeAnswerSheetEntry>,
    batchBeforeSubmit: Boolean,
    batchSubmitted: Boolean,
    batchGroupNumber: Int,
    batchGroupCount: Int,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val answeredCount = entries.count {
        it.status == PracticeAnswerSheetStatus.ANSWERED ||
            it.status == PracticeAnswerSheetStatus.CORRECT ||
            it.status == PracticeAnswerSheetStatus.INCORRECT ||
            it.status == PracticeAnswerSheetStatus.PENDING_REVIEW
    }
    val correctCount = entries.count { it.status == PracticeAnswerSheetStatus.CORRECT }
    val incorrectCount = entries.count { it.status == PracticeAnswerSheetStatus.INCORRECT }
    val pendingCount = entries.count { it.status == PracticeAnswerSheetStatus.PENDING_REVIEW }
    val lockedCount = entries.count { it.status == PracticeAnswerSheetStatus.LOCKED }
    val dialogContext = LocalContext.current
    var showWrongOnly by remember { mutableStateOf(false) }
    val entriesForDisplay = if (showWrongOnly) entries.filter { it.status == PracticeAnswerSheetStatus.INCORRECT } else entries
    var showChapterStats by remember { mutableStateOf(false) }
    var chapterStats by remember { mutableStateOf<Map<String, ChapterStat>?>(null) }
    val onlyWrongBg = if (showWrongOnly) ShirohaColors.BrandPrimarySoft else ShirohaColors.CardMuted
    val onlyWrongBorder = if (showWrongOnly) ShirohaColors.LineSelected else ShirohaColors.LineSoft
    val onlyWrongTextColor = if (showWrongOnly) MaterialTheme.colorScheme.primary else ShirohaColors.TextTertiary
    val title = when {
        batchBeforeSubmit -> "第 $batchGroupNumber / $batchGroupCount 组答题卡"
        batchSubmitted -> "第 $batchGroupNumber / $batchGroupCount 组复盘答题卡"
        else -> "练习答题卡"
    }
    val summary = if (batchBeforeSubmit) {
        "已答 $answeredCount / ${entries.size}"
    } else {
        buildString {
            append("已提交 $answeredCount / ${entries.size} · 正确 $correctCount · 错误 $incorrectCount")
            if (pendingCount > 0) append(" · 待自评 $pendingCount")
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (showChapterStats) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "本局统计",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    chapterStats?.entries?.sortedBy { it.key }?.forEach { (chapter, stat) ->
                        Text(
                            text = "$chapter：总${stat.total}，正确${stat.correct}，错误${stat.wrong}，正确率${stat.accuracy}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { showChapterStats = false }) { Text("关闭") }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        PracticeAnswerSheetLegendChip(text = "当前", current = true)
                        if (batchBeforeSubmit) {
                            PracticeAnswerSheetLegendChip(text = "已答", status = PracticeAnswerSheetStatus.ANSWERED)
                            PracticeAnswerSheetLegendChip(text = "未答", status = PracticeAnswerSheetStatus.UNANSWERED)
                        } else {
                            PracticeAnswerSheetLegendChip(text = "正确", status = PracticeAnswerSheetStatus.CORRECT)
                            PracticeAnswerSheetLegendChip(text = "错误", status = PracticeAnswerSheetStatus.INCORRECT)
                            if (pendingCount > 0) {
                                PracticeAnswerSheetLegendChip(text = "待自评", status = PracticeAnswerSheetStatus.PENDING_REVIEW)
                            }
                            PracticeAnswerSheetLegendChip(text = "未答", status = PracticeAnswerSheetStatus.UNANSWERED)
                        }
                        if (lockedCount > 0) {
                            PracticeAnswerSheetLegendChip(text = "锁定", status = PracticeAnswerSheetStatus.LOCKED)
                        }
                    }
                    // 「只看错题」已实现为开关，其余三个预留功能保持置灰
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        reservedActionChip("错题重练", "startWrongQuestionRetry") {
                            val started = QuizRepository.startWrongQuestionRetry()
                            if (!started) {
                                Toast.makeText(dialogContext, "本局暂无错题", Toast.LENGTH_SHORT).show()
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .shirohaNoRippleClickable(enabled = true, onClick = { showWrongOnly = !showWrongOnly }),
                            shape = RoundedCornerShape(ShirohaRadius.Pill),
                            color = onlyWrongBg,
                            border = BorderStroke(ShirohaDimens.Hairline, onlyWrongBorder)
                        ) {
                            Text(
                                text = if (showWrongOnly) "只看错题 ✔" else "只看错题",
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = onlyWrongTextColor,
                                maxLines = 1
                            )
                        }
                        reservedActionChip("导出错题", "exportWrongQuestions") {
                            val result = QuizRepository.exportWrongQuestions()
                            if (result.startsWith("/")) {
                                Toast.makeText(dialogContext, "已导出：$result", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(dialogContext, result, Toast.LENGTH_SHORT).show()
                            }
                        }
                        reservedActionChip("按章节统计", "getChapterStatistics") {
                            val stats = QuizRepository.getChapterStatistics()
                            chapterStats = stats
                            showChapterStats = true
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(5),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(entriesForDisplay, key = { it.index }) { entry ->
                            PracticeAnswerSheetNumberChip(
                                entry = entry,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { onJump(entry.index) }
                            )
                        }
                    }
                    if (showWrongOnly && entriesForDisplay.isEmpty()) {
                        Text(
                            text = "本局暂无错题",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShirohaColors.TextSecondary
                        )
                    }
                    if (lockedCount > 0) {
                        Text(
                            text = "已开启顺序练习限制，灰色题号暂不可跳转。",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShirohaColors.TextSecondary
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
internal fun PracticeAnswerSheetLegendChip(
    text: String,
    current: Boolean = false,
    status: PracticeAnswerSheetStatus = PracticeAnswerSheetStatus.UNANSWERED
) {
    val background = when {
        current -> ShirohaColors.BrandPrimarySoft
        status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccessSoft
        status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDangerSoft
        status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.StateWarningSoft
        status == PracticeAnswerSheetStatus.ANSWERED -> ShirohaColors.CardWhite86
        else -> ShirohaColors.CardMuted
    }
    val borderColor = when {
        current -> ShirohaColors.LineSelected
        status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccess
        status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDanger
        status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.StateWarning
        status == PracticeAnswerSheetStatus.ANSWERED -> ShirohaColors.LineStrong
        else -> ShirohaColors.LineSoft
    }
    val textColor = when {
        current -> MaterialTheme.colorScheme.primary
        status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccess
        status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDanger
        status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.TextWarning
        status == PracticeAnswerSheetStatus.LOCKED -> ShirohaColors.TextTertiary
        else -> ShirohaColors.TextSecondary
    }
    Surface(
        shape = RoundedCornerShape(ShirohaRadius.Pill),
        color = background,
        border = BorderStroke(ShirohaDimens.Hairline, borderColor)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = textColor,
            maxLines = 1
        )
    }
}

@Composable
internal fun PracticeAnswerSheetNumberChip(
    entry: PracticeAnswerSheetEntry,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val background = when {
        entry.current -> ShirohaColors.BrandPrimarySoft
        entry.status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccessSoft
        entry.status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDangerSoft
        entry.status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.StateWarningSoft
        entry.status == PracticeAnswerSheetStatus.ANSWERED -> ShirohaColors.CardWhite86
        else -> ShirohaColors.CardMuted
    }
    val borderColor = when {
        entry.current -> ShirohaColors.LineSelected
        entry.status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccess
        entry.status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDanger
        entry.status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.StateWarning
        entry.status == PracticeAnswerSheetStatus.ANSWERED -> ShirohaColors.LineStrong
        else -> ShirohaColors.LineSoft
    }
    val textColor = when {
        entry.current -> MaterialTheme.colorScheme.primary
        entry.status == PracticeAnswerSheetStatus.CORRECT -> ShirohaColors.StateSuccess
        entry.status == PracticeAnswerSheetStatus.INCORRECT -> ShirohaColors.StateDanger
        entry.status == PracticeAnswerSheetStatus.PENDING_REVIEW -> ShirohaColors.TextWarning
        entry.status == PracticeAnswerSheetStatus.LOCKED -> ShirohaColors.TextTertiary
        else -> MaterialTheme.colorScheme.onSurface
    }
    val stateLabel = when (entry.status) {
        PracticeAnswerSheetStatus.UNANSWERED -> "未答"
        PracticeAnswerSheetStatus.ANSWERED -> "已答"
        PracticeAnswerSheetStatus.CORRECT -> "正确"
        PracticeAnswerSheetStatus.INCORRECT -> "错误"
        PracticeAnswerSheetStatus.PENDING_REVIEW -> "待自评"
        PracticeAnswerSheetStatus.LOCKED -> "暂不可跳转"
    }
    val description = buildString {
        append("${entry.displayLabel}，")
        if (entry.current) append("当前题，")
        append(stateLabel)
    }
    Surface(
        modifier = modifier
            .height(38.dp)
            .alpha(if (entry.enabled) 1f else 0.56f)
            .semantics { contentDescription = description }
            .practiceNoRipplePillClick(enabled = entry.enabled, onClick = onClick),
        shape = RoundedCornerShape(ShirohaRadius.Pill),
        color = background,
        border = BorderStroke(ShirohaDimens.Hairline, borderColor)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = entry.displayLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = textColor,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun Modifier.practiceNoRipplePillClick(
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier {
    val shape = RoundedCornerShape(ShirohaRadius.Pill)
    return this
        .clip(shape)
        .clickable(
            enabled = enabled,
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick
        )
}

@Composable
internal fun reservedActionChip(label: String, logTag: String, onClick: (() -> Unit)? = null) {
    val clickHandler: () -> Unit
    if (onClick != null) {
        clickHandler = onClick
    } else {
        clickHandler = { android.util.Log.w("AnswerSheetCommon", "$logTag not implemented") }
    }
    Surface(
        modifier = Modifier
            .shirohaNoRippleClickable(
                enabled = true,
                onClick = clickHandler
            ),
        shape = RoundedCornerShape(ShirohaRadius.Pill),
        color = ShirohaColors.CardMuted,
        border = BorderStroke(ShirohaDimens.Hairline, ShirohaColors.LineSoft)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = ShirohaColors.TextTertiary,
            maxLines = 1
        )
    }
}
