package com.yiqiu.shirohaquiz.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.yiqiu.shirohaquiz.importer.model.QuestionImage
import com.yiqiu.shirohaquiz.ui.theme.ShirohaColors
import com.yiqiu.shirohaquiz.ui.theme.ShirohaRadius
import java.io.File
import kotlin.math.roundToInt

@Composable
fun QuestionImagesBlock(
    images: List<QuestionImage>,
    modifier: Modifier = Modifier,
    maxPreviewHeight: Dp = 480.dp,
    showMeta: Boolean = true
) {
    if (images.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        images.forEach { image ->
            QuestionImagePreview(
                image = image,
                maxPreviewHeight = maxPreviewHeight,
                showMeta = showMeta
            )
        }
    }
}

@Composable
private fun QuestionImagePreview(
    image: QuestionImage,
    maxPreviewHeight: Dp,
    showMeta: Boolean
) {
    var expanded by remember(image.localPath) { mutableStateOf(false) }
    val bitmap = remember(image.localPath) {
        BitmapFactory.decodeFile(image.localPath)
            ?.let { decoded -> decoded.trimWhiteBorders() ?: decoded }
            ?.asImageBitmap()
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(ShirohaRadius.Lg),
        color = Color.White.copy(alpha = 0.82f),
        border = androidx.compose.foundation.BorderStroke(1.dp, ShirohaColors.LineStrong)
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp)) {
            if (bitmap == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "图片文件无法读取，请在沉浸核对中检查。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            } else {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val (displayWidthDp, displayHeightDp) = computeImageSize(
                        maxWidth, bitmap.width, bitmap.height, maxPreviewHeight
                    )
                    Image(
                        bitmap = bitmap,
                        contentDescription = image.sourceName.ifBlank { "题目图片" },
                        modifier = Modifier
                            .width(displayWidthDp)
                            .height(displayHeightDp)
                            .shirohaNoRippleClickable { expanded = true },
                        contentScale = ContentScale.Fit
                    )
                }
            }

            if (showMeta) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = imageMetaText(image),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }

    if (expanded && bitmap != null) {
        Dialog(onDismissRequest = { expanded = false }) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Color.Black.copy(alpha = 0.92f)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.92f))
                        .shirohaNoRippleClickable { expanded = false }
                        .padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = image.sourceName.ifBlank { "题目图片大图" },
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                }
            }
        }
    }
}

private fun imageMetaText(image: QuestionImage): String {
    val size = if (image.sizeBytes > 0) formatBytes(image.sizeBytes) else File(image.localPath).length().takeIf { it > 0 }?.let(::formatBytes) ?: "未知大小"
    val dimension = if (image.width != null && image.height != null) "${image.width}×${image.height}" else "尺寸未知"
    return "图片 ${image.order.takeIf { it > 0 } ?: ""} · $dimension · $size · 点击放大"
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "${bytes}B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${kb.roundToInt()}KB"
    val mb = kb / 1024.0
    return "${String.format("%.1f", mb)}MB"
}

/** 裁掉四周空白边，保留 8px 内边距；省宽度 ≤10%、全白/全透明时返回 null（走原图）。 */
private fun Bitmap.trimWhiteBorders(): Bitmap? {
    val w = width
    val h = height
    if (w <= 0 || h <= 0) return null
    val isBackground = { c: Int ->
        android.graphics.Color.alpha(c) < 16 ||
            (android.graphics.Color.red(c) >= 240 && android.graphics.Color.green(c) >= 240 && android.graphics.Color.blue(c) >= 240)
    }
    // 粗扫：最多约 400 步，避免大图在主线程逐像素卡顿
    val step = maxOf(1, minOf(w, h) / 400)
    var left = w; var right = -1; var top = h; var bottom = -1
    var y = 0
    while (y < h) {
        var x = 0
        while (x < w) {
            if (!isBackground(getPixel(x, y))) {
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
            x += step
        }
        y += step
    }
    if (right < 0) return null
    val pad = 8
    val cropLeft = maxOf(0, left - pad)
    val cropTop = maxOf(0, top - pad)
    val cropRight = minOf(w - 1, right + pad)
    val cropBottom = minOf(h - 1, bottom + pad)
    val cropW = cropRight - cropLeft + 1
    val cropH = cropBottom - cropTop + 1
    if (cropW <= 0 || cropH <= 0) return null
    if ((w - cropW).toFloat() / w <= 0.10f && (h - cropH).toFloat() / h <= 0.10f) return null
    return runCatching { Bitmap.createBitmap(this, cropLeft, cropTop, cropW, cropH) }.getOrNull()
}

/** 按容器宽度自适应：宽度 = 容器宽度(dp)，高度按原图比例，上限 maxPreviewHeight(dp)。返回 (widthDp, heightDp)。 */
internal fun computeImageSize(
    availableWidthDp: Dp,
    bitmapWidth: Int,
    bitmapHeight: Int,
    maxPreviewHeightDp: Dp
): Pair<Dp, Dp> {
    val aw = availableWidthDp.value
    val mph = maxPreviewHeightDp.value
    val ratio = if (bitmapHeight > 0) bitmapWidth.toFloat() / bitmapHeight else 1f
    val desiredHeightDp = aw / ratio
    return Pair(Dp(aw), Dp(minOf(desiredHeightDp, mph)))
}
