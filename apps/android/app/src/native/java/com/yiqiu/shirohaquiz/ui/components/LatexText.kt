package com.yiqiu.shirohaquiz.ui.components

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import com.yiqiu.shirohaquiz.ui.text.latex.LatexWebViewRenderer

@Composable
fun LatexText(
    text: String,
    renderer: LatexWebViewRenderer? = null,
    modifier: Modifier = Modifier,
    heightPx: Int = 22
) {
    val densityInfo = LocalDensity.current
    val density = densityInfo.density
    val px = (heightPx * density).roundToInt()
    val segments = remember(text) { splitLatex(text) }

    // 所有公式预渲染结果：key = tex 字符串，value = 渲染出的位图（失败/未完成不入表）
    val rendered = remember { mutableStateMapOf<String, Bitmap>() }

    LaunchedEffect(text, segments, renderer, density) {
        segments.filterIsInstance<Segment.Formula>().forEach { seg ->
            renderer?.render(seg.tex, px, AndroidColor.BLACK) { bitmap, error ->
                if (bitmap != null && error == null) {
                    rendered[seg.tex] = bitmap
                }
            }
        }
    }

    // 文字内嵌公式：Plain 段原样追加，Formula 段按原位插入 inline content 占位符，保持原顺序、不重排
    val annotated = buildAnnotatedString {
        segments.forEach { seg ->
            when (seg) {
                is Segment.Plain -> append(seg.text)
                is Segment.Formula -> {
                    if (rendered.containsKey(seg.tex)) {
                        appendInlineContent(id = seg.tex, alternateText = seg.tex)
                    } else {
                        append("$${seg.tex}$$")
                    }
                }
            }
        }
    }

    // inlineContent map：把已渲染的位图以固定高度、按原图比例的 Placeholder 插入文字流
    val inlineContent = buildMap {
        segments.filterIsInstance<Segment.Formula>().forEach { seg ->
            val bmp = rendered[seg.tex] ?: return@forEach
            val widthDp = if (bmp.height > 0) heightPx * bmp.width / bmp.height else heightPx * 2
            put(
                seg.tex,
                InlineTextContent(
                    Placeholder(
                        width = with(densityInfo) { widthDp.dp.toSp() },
                        height = with(densityInfo) { heightPx.dp.toSp() },
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                    )
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = seg.tex,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            )
        }
    }

    Text(
        text = annotated,
        modifier = modifier,
        style = TextStyle(fontSize = 14.sp, color = Color(0xFF1A1A2E)),
        inlineContent = inlineContent
    )
}

sealed class Segment {
    data class Plain(val text: String) : Segment()
    data class Formula(val tex: String) : Segment()
}

// Regex patterns for detecting LaTeX commands in plain text
// These are exposed as pattern strings for unit testing
internal val BARE_LATEX_CMD_PATTERN = """\\[A-Za-z]+"""
// Allow base of any length (1+), include Greek letters (U+0391–U+03C9).
// Subscript part: either braced {...} or single char (ASCII alnum or Greek).
// Snake_case (e.g. file_name) is filtered out in wrapBareLatex via isSnakeCase().
internal val BARE_SUBSCRIPT_PATTERN = """(?<![A-Za-z0-9])[A-Za-z0-9\u0391-\u03C9]+(?:\s*[_^](?:\{[^}]*\}|[A-Za-z0-9\u0391-\u03C9]))+"""
internal val BARE_LATEX_MULTI_PATTERN = """\\[A-Za-z]+(?:\s*\{[^{}]*\}|(?:\s*[_^](?:\{[^{}]*\}|[A-Za-z0-9])))+"""

private val BARE_LATEX_CMD = Regex(BARE_LATEX_CMD_PATTERN)
private val BARE_SUBSCRIPT = Regex(BARE_SUBSCRIPT_PATTERN)
// Extended pattern to match LaTeX commands with multiple brace groups like \mathrm{H}_{1}
private val BARE_LATEX_MULTI = Regex(BARE_LATEX_MULTI_PATTERN)

/** True if the match looks like snake_case (e.g. file_name, var_foo) rather than LaTeX.
 *  Criteria: base is 3+ lowercase ASCII letters, subscript is not braced, and subscript is all lowercase ASCII letters. */
private fun isSnakeCase(matched: String): Boolean {
    // matched includes the full pattern e.g. "file_name" or "GABA_{A}"
    val underscoreIdx = matched.indexOf('_')
    if (underscoreIdx <= 0) return false
    val base = matched.substring(0, underscoreIdx)
    val subscriptPart = matched.substring(underscoreIdx + 1)
    // Base: 3+ lowercase ASCII letters only
    if (base.length < 3) return false
    if (!base.all { it in 'a'..'z' }) return false
    // Subscript: not braced, and all lowercase ASCII letters
    if (subscriptPart.startsWith("{")) return false
    if (!subscriptPart.all { it in 'a'..'z' }) return false
    return true
}

private fun wrapBareLatex(src: String): String {
    val sb = StringBuilder(src.length + 16)
    var i = 0
    var inDollar = false
    while (i < src.length) {
        val c = src[i]
        if (c == '$') { inDollar = !inDollar; sb.append(c); i++; continue }
        if (!inDollar) {
            // Try BARE_LATEX_MULTI first (handles multi-brace commands like \mathrm{H}_{1})
            val mMulti = BARE_LATEX_MULTI.find(src, i)
            if (mMulti != null && mMulti.range.first == i) {
                sb.append('$').append(src, i, mMulti.range.last + 1).append('$')
                i = mMulti.range.last + 1
                continue
            }
            // Try BARE_LATEX_CMD first (existing logic for single-brace commands)
            val m = BARE_LATEX_CMD.find(src, i)
            if (m != null && m.range.first == i) {
                var j = i
                var depth = 0
                while (j < src.length) {
                    val ch = src[j]
                    if (ch == '{') { depth++; j++; continue }
                    if (ch == '}') { depth--; j++; continue }
                    if (depth == 0 && (ch == ' ' || ch == '\u3000' || ch == '\n' || ch == '\r' || ch == '$' || ch == ',' || ch == '.' || ch == ';' || ch == ':' || ch == '\uff0c' || ch == '\u3002' || ch == '\uff1b' || ch == '\uff1a' || ch == '\uff08' || ch == '\uff09' || ch in '\u4e00'..'\u9fff')) break
                    j++
                }
                sb.append('$').append(src, i, j).append('$')
                i = j
                continue
            }
            // Try BARE_SUBSCRIPT as fallback (e.g. H_{1}, H_{2}, B_{2}, GABA_{A}, α_{2})
            val m2 = BARE_SUBSCRIPT.find(src, i)
            if (m2 != null && m2.range.first == i) {
                val matched = src.substring(i, m2.range.last + 1)
                // Filter out snake_case (e.g. file_name, var_foo) — not LaTeX
                if (!isSnakeCase(matched)) {
                    sb.append('$').append(matched).append('$')
                    i = m2.range.last + 1
                    continue
                }
            }
        }
        sb.append(c); i++
    }
    return sb.toString()
}

internal fun splitLatex(rawText: String): List<Segment> {
    val text = wrapBareLatex(rawText)
    val result = mutableListOf<Segment>()
    var i = 0
    val len = text.length
    val plainBuf = StringBuilder()

    while (i < len) {
        val ch = text[i]
        if (ch == '$') {
            if (i + 1 < len && text[i + 1] == '$') {
                if (plainBuf.isNotEmpty()) {
                    result.add(Segment.Plain(plainBuf.toString()))
                    plainBuf.clear()
                }
                i += 2
                val texStart = i
                var found = false
                while (i + 1 < len) {
                    if (text[i] == '$' && text[i + 1] == '$') {
                        val tex = text.substring(texStart, i)
                        result.add(Segment.Formula(tex))
                        i += 2
                        found = true
                        break
                    }
                    i++
                }
                if (!found) {
                    plainBuf.append("$$").append(text.substring(texStart))
                    break
                }
            } else {
                if (plainBuf.isNotEmpty()) {
                    result.add(Segment.Plain(plainBuf.toString()))
                    plainBuf.clear()
                }
                i++
                val texStart = i
                var found = false
                while (i < len) {
                    if (text[i] == '$') {
                        val tex = text.substring(texStart, i)
                        result.add(Segment.Formula(tex))
                        i++
                        found = true
                        break
                    }
                    i++
                }
                if (!found) {
                    plainBuf.append("$").append(text.substring(texStart))
                    break
                }
            }
        } else {
            plainBuf.append(ch)
            i++
        }
    }

    if (plainBuf.isNotEmpty()) {
        result.add(Segment.Plain(plainBuf.toString()))
    }

    val merged = mutableListOf<Segment>()
    for (seg in result) {
        if (seg is Segment.Plain) {
            if (merged.lastOrNull() is Segment.Plain) {
                val last = merged.removeAt(merged.lastIndex) as Segment.Plain
                merged.add(Segment.Plain(last.text + seg.text))
            } else {
                merged.add(seg)
            }
        } else {
            merged.add(seg)
        }
    }
    return merged
}
