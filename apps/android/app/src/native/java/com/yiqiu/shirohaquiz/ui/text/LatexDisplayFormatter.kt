package com.yiqiu.shirohaquiz.ui.text

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.withStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ColorScheme

/**
 * UI-only LaTeX text formatter.
 *
 * It keeps the stored question text untouched and only converts a safe subset of
 * common LaTeX fragments into readable plain math text for display.
 *
 * Feature: latexRenderingEnabled (default true). When disabled, returns original text unchanged.
 */
object LatexDisplayFormatter {
    /** Feature flag: when true, render LaTeX; when false, return original text. */
    val latexRenderingEnabled = true

    /** LRU cache for formatted results. Max 300 entries, key=original string, value=converted result. */
    private val formatCache = android.util.LruCache<String, String>(300)

    /** Known LaTeX command → Unicode replacement mappings (original set). */
    private val commandReplacements = linkedMapOf(
        "\\\\leq" to "≤",
        "\\\\le" to "≤",
        "\\\\geq" to "≥",
        "\\\\ge" to "≥",
        "\\\\neq" to "≠",
        "\\\\ne" to "≠",
        "\\\\approx" to "≈",
        "\\\\sim" to "≈",
        "\\\\times" to "×",
        "\\\\cdot" to "·",
        "\\\\div" to "÷",
        "\\\\pm" to "±",
        "\\\\mp" to "∓",
        "\\\\to" to "→",
        "\\\\rightarrow" to "→",
        "\\\\leftarrow" to "←",
        "\\\\infty" to "∞",
        "\\\\sum" to "∑",
        "\\\\prod" to "∏",
        "\\\\int" to "∫",
        "\\\\pi" to "π",
        "\\\\theta" to "θ",
        "\\\\alpha" to "α",
        "\\\\beta" to "β",
        "\\\\gamma" to "γ",
        "\\\\delta" to "δ",
        "\\\\lambda" to "λ",
        "\\\\mu" to "μ",
        "\\\\sigma" to "σ",
        "\\\\omega" to "ω",
        "\\\\Delta" to "Δ",
        "\\\\Omega" to "Ω",
        "\\\\%" to "%"
    )

    /** Additional common LaTeX command conversions for enhanced rendering. */
    private val extraCommandReplacements = linkedMapOf(
        "\\\\rho" to "ρ",
        "\\\\sqrt" to "√",
        "\\\\frac" to "\\frac"
    )

    private val superscriptMap = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
        'n' to 'ⁿ', 'i' to 'ⁱ'
    )

    private val subscriptMap = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎',
        'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ',
        'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ',
        'v' to 'ᵥ', 'x' to 'ₓ'
    )

    private val fencedCodeBlockRegex = Regex("""```[\s\S]*?```""")

    fun format(text: String): String {
        // Feature flag check: when disabled, return original text unchanged
        if (!latexRenderingEnabled) return text

        // Check cache first
        formatCache.get(text)?.let { return it }

        val result = formatInternal(text)
        // Cache already enforces max 300; LruCache evicts oldest when full.
        formatCache.put(text, result)
        return result
    }

    private fun formatInternal(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isEmpty()) return normalized

        val formatted = when {
            fencedCodeBlockRegex.containsMatchIn(normalized) -> formatAroundFencedCodeBlocks(normalized)
            looksLikeIndentedCode(normalized) -> normalized
            !mightContainLatex(normalized) -> normalized
            else -> {
                // Original pipeline: unwrap → environments → fractions/roots → commands → scripts → noise cleanup
                var working = unwrapFormulaDelimiters(normalized)
                working = convertLatexEnvironments(working)
                working = convertFractionsAndRoots(working)
                working = replaceCommands(working)
                working = convertScripts(working)
                working = cleanupLatexNoise(working)
                working
            }
        }
        return formatted
            .replace("\t", "    ")
            .trimOuterWhitespacePreservingIndent()
    }

    /** Uncached internal formatting (bypasses cache for single-call paths). */
    private fun formatInternalUncached(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isEmpty()) return normalized

        val formatted = when {
            fencedCodeBlockRegex.containsMatchIn(normalized) -> formatAroundFencedCodeBlocks(normalized)
            looksLikeIndentedCode(normalized) -> normalized
            !mightContainLatex(normalized) -> normalized
            else -> {
                var working = unwrapFormulaDelimiters(normalized)
                working = convertLatexEnvironments(working)
                working = convertFractionsAndRoots(working)
                working = replaceCommands(working)
                working = convertScripts(working)
                working = cleanupLatexNoise(working)
                working
            }
        }
        return formatted
            .replace("\t", "    ")
            .trimOuterWhitespacePreservingIndent()
    }

    private fun formatAroundFencedCodeBlocks(text: String): String {
        val builder = StringBuilder()
        var cursor = 0
        fencedCodeBlockRegex.findAll(text).forEach { match ->
            if (match.range.first > cursor) {
                builder.append(formatNonCodeText(text.substring(cursor, match.range.first)))
            }
            builder.append(match.value)
            cursor = match.range.last + 1
        }
        if (cursor < text.length) builder.append(formatNonCodeText(text.substring(cursor)))
        return builder.toString()
    }

    private fun formatNonCodeText(text: String): String {
        return if (mightContainLatex(text)) formatInternalUncached(text) else text
    }

    private fun looksLikeIndentedCode(text: String): Boolean {
        if ('\t' in text) return true
        if (text.lineSequence().any { it.startsWith("    ") }) return true
        return text.lineSequence().any { line ->
            val trimmed = line.trimStart()
            trimmed.startsWith("#!") || trimmed.startsWith("//") || trimmed.startsWith("/*")
        }
    }

    private fun mightContainLatex(text: String): Boolean {
        return '$' in text || '\\' in text || "^{" in text || "_{" in text
    }

    /** Unwrap \\[...\\], \\(...\\), $$...$$, and inline $...$$. */
    private fun unwrapFormulaDelimiters(text: String): String {
        var working = text
        working = working.replace(Regex("""\\\[([\s\S]*?)\\\]""")) { match -> formatInternal(match.groupValues[1].trim()) }
        working = working.replace(Regex("""\\\(([\s\S]*?)\\\)""")) { match -> formatInternal(match.groupValues[1].trim()) }
        working = working.replace(Regex("""\$\$([\s\S]*?)\$\$""")) { match -> formatInternal(match.groupValues[1].trim()) }
        working = working.replace(Regex("""(?<!\\)\$([^$\n]+?)\$""")) { match -> formatInternal(match.groupValues[1].trim()) }
        return working
    }

    private fun convertLatexEnvironments(text: String): String {
        var working = text
        working = working.replace(Regex("""\\begin\{cases\}([\s\S]*?)\\end\{cases\}""")) { match ->
            formatCasesEnvironment(match.groupValues[1])
        }
        working = unwrapTextCommands(working)
        return working
    }

    private fun formatCasesEnvironment(content: String): String {
        val rows = splitCasesRows(content)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (rows.isEmpty()) return ""

        val formattedRows = rows.map { row ->
            val columns = splitTopLevelAmpersand(row)
                .map { cleanCasesCell(formatInternal(it.trim())) }
                .filter { it.isNotEmpty() }
            when (columns.size) {
                0 -> ""
                1 -> columns[0]
                else -> {
                    val value = columns.first()
                    val condition = columns.drop(1).joinToString("，")
                    if (condition.isBlank()) value else "$value（$condition）"
                }
            }
        }.filter { it.isNotEmpty() }

        return formattedRows.joinToString("；")
    }

    private fun splitCasesRows(content: String): List<String> {
        val rows = mutableListOf<String>()
        val current = StringBuilder()
        var index = 0
        while (index < content.length) {
            val char = content[index]
            if (char == '\\' && index + 1 < content.length && content[index + 1] == '\\') {
                rows += current.toString()
                current.clear()
                index += 2
                if (index < content.length && content[index] == '[') {
                    index = skipOptionalBracket(content, index)
                }
                continue
            }
            current.append(char)
            index++
        }
        rows += current.toString()
        return rows
    }

    private fun splitTopLevelAmpersand(row: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0
        var index = 0
        while (index < row.length) {
            val char = row[index]
            when (char) {
                '\\' -> {
                    current.append(char)
                    if (index + 1 < row.length) {
                        current.append(row[index + 1])
                        index += 2
                        continue
                    }
                }
                '{' -> {
                    braceDepth++
                    current.append(char)
                }
                '}' -> {
                    if (braceDepth > 0) braceDepth--
                    current.append(char)
                }
                '[' -> {
                    bracketDepth++
                    current.append(char)
                }
                ']' -> {
                    if (bracketDepth > 0) bracketDepth--
                    current.append(char)
                }
                '&' -> {
                    if (braceDepth == 0 && bracketDepth == 0) {
                        parts += current.toString()
                        current.clear()
                    } else {
                        current.append(char)
                    }
                }
                else -> current.append(char)
            }
            index++
        }
        parts += current.toString()
        return parts
    }

    private fun unwrapTextCommands(text: String): String {
        return unwrapSimpleCommand(text, "text")
            .let { unwrapSimpleCommand(it, "mathrm") }
            .let { unwrapSimpleCommand(it, "operatorname") }
            .let { unwrapSimpleCommand(it, "mbox") }
    }

    private fun unwrapSimpleCommand(text: String, command: String): String {
        val prefix = "\\$command"
        val builder = StringBuilder()
        var index = 0
        while (index < text.length) {
            if (text.startsWith(prefix, index)) {
                val start = skipWhitespace(text, index + prefix.length)
                val content = readBraceContent(text, start)
                if (content != null) {
                    builder.append(content.content)
                    index = content.nextIndex
                    continue
                }
            }
            builder.append(text[index])
            index++
        }
        return builder.toString()
    }

    private fun cleanCasesCell(text: String): String {
        return text
            .trim()
            .trimEnd(',', '，', ';', '；')
            .trim()
    }

    private fun convertFractionsAndRoots(text: String): String {
        val builder = StringBuilder()
        var index = 0
        while (index < text.length) {
            when {
                text.startsWith("\\frac", index) -> {
                    val firstStart = skipWhitespace(text, index + "\\frac".length)
                    val numerator = readBraceContent(text, firstStart)
                    val denominator = numerator?.let { readBraceContent(text, skipWhitespace(text, it.nextIndex)) }
                    if (numerator != null && denominator != null) {
                        val top = formatInternal(numerator.content.trim())
                        val bottom = formatInternal(denominator.content.trim())
                        builder.append(formatFraction(top, bottom))
                        index = denominator.nextIndex
                    } else {
                        builder.append(text[index])
                        index++
                    }
                }
                text.startsWith("\\dfrac", index) || text.startsWith("\\tfrac", index) -> {
                    val commandLength = if (text.startsWith("\\dfrac", index)) "\\dfrac".length else "\\tfrac".length
                    val firstStart = skipWhitespace(text, index + commandLength)
                    val numerator = readBraceContent(text, firstStart)
                    val denominator = numerator?.let { readBraceContent(text, skipWhitespace(text, it.nextIndex)) }
                    if (numerator != null && denominator != null) {
                        val top = formatInternal(numerator.content.trim())
                        val bottom = formatInternal(denominator.content.trim())
                        builder.append(formatFraction(top, bottom))
                        index = denominator.nextIndex
                    } else {
                        builder.append(text[index])
                        index++
                    }
                }
                text.startsWith("\\sqrt", index) -> {
                    val contentStart = skipOptionalBracket(text, skipWhitespace(text, index + "\\sqrt".length))
                    val radicand = readBraceContent(text, skipWhitespace(text, contentStart))
                    if (radicand != null) {
                        builder.append("√(").append(formatInternal(radicand.content.trim())).append(')')
                        index = radicand.nextIndex
                    } else {
                        builder.append(text[index])
                        index++
                    }
                }
                else -> {
                    builder.append(text[index])
                    index++
                }
            }
        }
        return builder.toString()
    }

    /** Replace known commands; unknown \\xxx are preserved as-is (no drop, no exception). */
    private fun replaceCommands(text: String): String {
        var working = text
        // Apply known command replacements first
        commandReplacements.forEach { (pattern, replacement) ->
            working = working.replace(Regex(pattern), replacement)
        }
        // Apply extra common command conversions
        extraCommandReplacements.forEach { (pattern, replacement) ->
            working = working.replace(Regex(pattern), replacement)
        }
        // Unknown \\xxx are preserved naturally: we only replace known patterns,
        // and cleanupLatexNoise below does not strip arbitrary \\xxx.
        return working
    }

    /** 
     * Unknown command fallback: ensures any \\xxx not in the known list are preserved.
     * Applied after replaceCommands. Matches backslash followed by command name letters
     * and preserves the fragment unchanged.
     */
    private fun unknownCommandFallback(text: String): String {
        // Match \\<letters> and preserve it.
        // The regex \\\\[a-zA-Z]+ in Kotlin matches backslash + letters.
        return text.replace(Regex("\\\\[a-zA-Z]+")) { match ->
            // Preserve the unknown command fragment as-is
            match.value
        }
    }

    private fun cleanupLatexNoise(text: String): String {
        return text
            .replace(Regex("""\\(?:left|right)"""), "")
            .replace(Regex("""\\[,;:!]"""), " ")
            .replace(Regex("""\\ """), " ")
            .replace("\\{", "{")
            .replace("\\}", "}")
            .replace("\\_", "_")
            .replace("\\$", "$")
    }

    private fun convertScripts(text: String): String {
        val builder = StringBuilder()
        var index = 0
        while (index < text.length) {
            val marker = text[index]
            if (marker == '^' || marker == '_') {
                val isSuperscript = marker == '^'
                val valueStart = index + 1
                val brace = readBraceContent(text, valueStart)
                val raw = when {
                    brace != null -> brace.content
                    valueStart < text.length -> text[valueStart].toString()
                    else -> ""
                }
                if (raw.isNotEmpty()) {
                    val converted = convertScriptContent(formatInternal(raw), isSuperscript)
                    builder.append(converted)
                    index = brace?.nextIndex ?: (valueStart + 1)
                    continue
                }
            }
            builder.append(text[index])
            index++
        }
        return builder.toString()
    }

    private fun convertScriptContent(content: String, superscript: Boolean): String {
        val map = if (superscript) superscriptMap else subscriptMap
        val compact = content.trim()
        if (compact.isEmpty()) return ""
        val converted = compact.map { map[it] }
        return if (converted.all { it != null }) {
            converted.joinToString("")
        } else {
            if (superscript) "^($compact)" else "_($compact)"
        }
    }

    private fun formatFraction(numerator: String, denominator: String): String {
        val top = numerator.trim()
        val bottom = denominator.trim()
        return "${wrapFractionPart(top)}/${wrapFractionPart(bottom)}"
    }

    private fun wrapFractionPart(part: String): String {
        val simple = Regex("""^[A-Za-z0-9.πθαβγδλμσωΔΩ∞²³⁰¹⁴⁵⁶⁷⁸⁹₀-₉ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ]+$""")
        return if (simple.matches(part)) part else "($part)"
    }

    private data class BraceContent(val content: String, val nextIndex: Int)

    private fun readBraceContent(text: String, startIndex: Int): BraceContent? {
        if (startIndex >= text.length || text[startIndex] != '{') return null
        var depth = 0
        val content = StringBuilder()
        var index = startIndex
        while (index < text.length) {
            val char = text[index]
            when (char) {
                '{' -> {
                    if (depth > 0) content.append(char)
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0) return BraceContent(content.toString(), index + 1)
                    if (depth > 0) content.append(char)
                }
                else -> if (depth > 0) content.append(char)
            }
            index++
        }
        return null
    }

    private fun skipWhitespace(text: String, startIndex: Int): Int {
        var index = startIndex
        while (index < text.length && text[index].isWhitespace()) index++
        return index
    }

    private fun skipOptionalBracket(text: String, startIndex: Int): Int {
        if (startIndex >= text.length || text[startIndex] != '[') return startIndex
        var depth = 0
        var index = startIndex
        while (index < text.length) {
            when (text[index]) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return index + 1
                }
            }
            index++
        }
        return startIndex
    }

    private fun String.trimOuterWhitespacePreservingIndent(): String {
        val rows = split('\n')
        val first = rows.indexOfFirst { it.isNotBlank() }
        if (first < 0) return ""
        val last = rows.indexOfLast { it.isNotBlank() }
        return rows.subList(first, last + 1).joinToString("\n")
    }

    /** 渲染为 AnnotatedString：LaTeX 格式化后，对〔…〕与 $…$ 外的标记加粗三色/四色。 */
    fun formatAnnotated(
        text: String,
        termColor: Color,      // **…** 术语/药名
        mechColor: Color,      // __…__ 机制/靶点
        mixColor: Color,       // ~~…~~ 易混易错
        outColor: Color        // ++…++ 书本外
    ): AnnotatedString {
        if (!latexRenderingEnabled) return AnnotatedString(text)
        return applyHighlights(formatInternal(text),
            termColor = termColor,
            mechColor = mechColor,
            mixColor = mixColor,
            outColor = outColor
        )
    }

    private fun applyHighlights(text: String,
                                termColor: Color,
                                mechColor: Color,
                                mixColor: Color,
                                outColor: Color): AnnotatedString {
        val hasMarkers = text.contains("**") || text.contains("__") || text.contains("~~") || text.contains("++")
        if (!hasMarkers) return applyRuleHighlights(text, termColor, mechColor, mixColor)
        
        val protected = mutableListOf<IntRange>()
        var i = 0
        while (true) {
            val s = text.indexOf('〔', i)
            if (s < 0) break
            val e = text.indexOf('〕', s + 1)
            if (e < 0) break
            protected.add(IntRange(s, e))
            i = e + 1
        }
        i = 0
        while (true) {
            val s = text.indexOf('$', i)
            if (s < 0) break
            val e = text.indexOf('$', s + 1)
            if (e < 0) break
            protected.add(IntRange(s, e))
            i = e + 1
        }
        
        return buildAnnotatedString {
            var cursor = 0
            // 四种标记：术语/药名 **x** (primary)、机制/靶点 __x__ (tertiary)、易混/易错 ~~x~~ (error)、书本外 ++x++ (secondary)
            // 按出现顺序排序所有匹配，再按位置处理
            val allMatches = mutableListOf<MatchResult>()
            Regex("""\*\*([^\n]+?)\*\*""").findAll(text).forEach { allMatches.add(it) }
            Regex("""__([^\n]+?)__""").findAll(text).forEach { allMatches.add(it) }
            Regex("""~~([^\n]+?)~~""").findAll(text).forEach { allMatches.add(it) }
            Regex("""\+\+([^\n]+?)\+\+""").findAll(text).forEach { allMatches.add(it) }
            
            allMatches.sortBy { it.range.first }
            
            for (m in allMatches) {
                if (protected.any { it.contains(m.range.first) }) continue
                if (m.range.first > cursor) append(text.substring(cursor, m.range.first))
                
                // 提取标记内的内容
                val content = m.groupValues[1]
                // 若命中黑名单、单字母、长度 <2 或 >16 → 剥掉标记，按普通文字输出
                val isBlacklisted = isBlacklisted(m.groupValues[1])
                val isSingleLetter = m.groupValues[1].length == 1 && m.groupValues[1].all { it.isLetter() }
                val isBadLength = m.groupValues[1].length < 2 || m.groupValues[1].length > 16
                
                if (isBlacklisted || isSingleLetter || isBadLength) {
                    // 剥掉标记，按普通文字输出
                    append(m.groupValues[1])
                } else {
                    val (color, weight) = when {
                        m.value.startsWith("**") -> termColor to FontWeight.Bold
                        m.value.startsWith("__") -> mechColor to FontWeight.Bold
                        m.value.startsWith("~~") -> mixColor to FontWeight.Bold
                        m.value.startsWith("++") -> outColor to FontWeight.Bold
                        else -> termColor to FontWeight.Bold
                    }
                    withStyle(SpanStyle(color = color, fontWeight = weight, background = color.copy(alpha = 0.13f))) {
                        append(m.groupValues[1])
                    }
                }
                cursor = m.range.last + 1
            }
            if (cursor < text.length) append(text.substring(cursor))
        }
    }

    /** 零标记时的规则着色兜底：不依赖模型，给常见关键词加颜色。 */
    private fun applyRuleHighlights(text: String,
                                    termColor: Color,
                                    mechColor: Color,
                                    mixColor: Color): AnnotatedString {
        val protected = mutableListOf<IntRange>()
        var i = 0
        while (true) {
            val s = text.indexOf('〔', i)
            if (s < 0) break
            val e = text.indexOf('〕', s + 1)
            if (e < 0) break
            protected.add(IntRange(s, e))
            i = e + 1
        }
        i = 0
        while (true) {
            val s = text.indexOf('$', i)
            if (s < 0) break
            val e = text.indexOf('$', s + 1)
            if (e < 0) break
            protected.add(IntRange(s, e))
            i = e + 1
        }

        val rules = listOf(
            "μ" to mechColor, "κ" to mechColor, "δ" to mechColor,
            "陈述错误" to mixColor, "非本题答案" to mixColor, "正确答案" to mixColor,
            "常考" to termColor, "易错" to termColor, "口诀" to termColor, "掌握要点" to termColor
        )

        val matches = mutableListOf<Pair<IntRange, Color>>()
        rules.forEach { (kw, color) ->
            var idx = 0
            while (true) {
                val s = text.indexOf(kw, idx)
                if (s < 0) break
                if (!protected.any { it.contains(s) }) {
                    matches.add(IntRange(s, s + kw.length - 1) to color)
                }
                idx = s + kw.length
            }
        }
        matches.sortBy { it.first.first }

        return buildAnnotatedString {
            var cursor = 0
            for ((range, color) in matches) {
                if (range.first > cursor) append(text.substring(cursor, range.first))
                withStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold, background = color.copy(alpha = 0.13f))) {
                    append(text.substring(range.first, range.last + 1))
                }
                cursor = range.last + 1
            }
            if (cursor < text.length) append(text.substring(cursor))
        }
    }

        /** 黑名单：命中即跳过，不加标记。大小写与全半角都命中。 */
    internal val BLACKLIST = setOf(
        "正确答案", "非本题答案", "陈述错误", "掌握要点", "典型原因",
        "漏选", "误选", "作答诊断", "逐项点评", "易混", "口诀",
        "框架一句话", "跨章串联", "延伸", "常考常错", "选项",
        "A", "B", "C", "D", "E"
    )

    /** 通用词排除表：命中即不标，即使有药名后缀也不标。 */
    internal val GENERIC_WORDS = setOf(
        "机制", "作用", "药物", "药理", "受体", "通道", "效应", "浓度", "剂量", "时间",
        "治疗", "应用", "用途", "特点", "性质", "分类", "代表", "典型", "常见",
        "主要", "部分", "明显", "显著"
    )

    /** 过滤黑名单、长度 <2 或 >16、单字母。 */
    internal fun isBlacklisted(word: String): Boolean {
        if (word.length < 2 || word.length > 16) return true
        if (word.length == 1 && word.all { it.isLetter() }) return true
        val normalized = word.toUpperCase()
        return BLACKLIST.any { it.toUpperCase() == normalized }
    }

    /** 选词模式强校验：只有通过校验的词才套标记。 */
    internal fun isAcceptableTerm(w: String, category: String): Boolean {
        if (isBlacklisted(w)) return false
        val len = w.length
        if (w.any { it in "()（）【】[]<>•·" }) return false
        // 通用词排除
        if (GENERIC_WORDS.any { w.contains(it) }) return false
        return when (category) {
            "term" -> {
                if (len < 2 || len > 8) return false
                val drugSuffixes = listOf("地平", "洛尔", "卡因", "霉素", "西林", "沙坦", "普利", "嗪", "醇", "胺", "酮", "酯", "醚", "苷", "碱", "酸", "芬", "定", "平", "烷", "烯", "唑", "他汀", "肝素", "胰岛素")
                drugSuffixes.any { w.endsWith(it) }
            }
            "mech" -> {
                if (len < 2 || len > 14) return false
                val mechMarkers = listOf("受体", "通道", "酶", "极化", "不应期", "传导", "阻滞", "激动", "开放态", "失活态", "内流", "外流", "再摄取")
                mechMarkers.any { w.contains(it) }
            }
            "mix" -> {
                if (len > 16) return false
                val mixMarkers = listOf("首选", "禁用", "不宜", "优于", "不可", "区别", "相反", "急救", "预防")
                val drugSuffixes = listOf("地平", "洛尔", "卡因", "霉素", "西林", "沙坦", "普利", "嗪", "醇", "胺", "酮", "酯", "醚", "苷", "碱", "酸", "芬", "定", "平", "烷", "烯", "唑", "他汀", "肝素", "胰岛素")
                val mechMarkers = listOf("受体", "通道", "酶", "极化", "不应期", "传导", "阻滞", "激动")
                val hasMix = mixMarkers.any { w.contains(it) }
                val hasDrug = drugSuffixes.any { w.endsWith(it) }
                val hasMech = mechMarkers.any { w.contains(it) }
                hasMix && (hasDrug || hasMech)
            }
            "out" -> true
            else -> false
        }
    }

    /** 代码套标记：按清单在 text 中给词加标记，不碰 〔…〕/$…$ 内，同一词最多标 2 次，每段最多标 4 处。 */
    fun applyMarkers(text: String, items: List<Triple<String, String, String>>, preOccupied: List<IntRange> = emptyList()): String {
        val sorted = items.sortedByDescending { it.first.length }
        val edits = mutableListOf<Triple<Int, Int, String>>() // (pos, wordLen, replacement)
        val occupied = preOccupied.toMutableList()
        val markCount = mutableMapOf<String, Int>()
        val segmentMarks = mutableMapOf<Int, Int>()

        val protectedRanges = mutableListOf<IntRange>()
        var i = 0
        while (true) {
            val s = text.indexOf('〔', i)
            if (s < 0) break
            val e = text.indexOf('〕', s + 1)
            if (e < 0) break
            protectedRanges.add(IntRange(s, e))
            i = e + 1
        }
        i = 0
        while (true) {
            val s = text.indexOf('$', i)
            if (s < 0) break
            val e = text.indexOf('$', s + 1)
            if (e < 0) break
            protectedRanges.add(IntRange(s, e))
            i = e + 1
        }

        // 段落边界：以 ①②③④⑤⑥ 或换行分块
        val boundaries = mutableListOf<Int>()
        val segMarkers = listOf("①", "②", "③", "④", "⑤", "⑥")
        for (m in segMarkers) {
            var from = 0
            while (true) {
                val idx = text.indexOf(m, from)
                if (idx < 0) break
                boundaries.add(idx)
                from = idx + 1
            }
        }
        var nlFrom = 0
        while (true) {
            val idx = text.indexOf('\n', nlFrom)
            if (idx < 0) break
            boundaries.add(idx)
            nlFrom = idx + 1
        }
        val sortedBounds = boundaries.sorted()
        fun segmentFor(pos: Int): Int = sortedBounds.count { it <= pos }

        for ((w, category, marker) in sorted) {
            if (!isAcceptableTerm(w, category)) continue
            if (isBlacklisted(w)) continue
            var count = markCount[w] ?: 0
            if (count >= 2) continue
            var searchFrom = 0
            while (true) {
                val idx = text.indexOf(w, searchFrom)
                if (idx < 0) break
                val range = IntRange(idx, idx + w.length - 1)
                val inProtected = protectedRanges.any { pr -> pr.contains(idx) || pr.contains(range.last) }
                val alreadyOccupied = occupied.any { or -> or.contains(idx) || or.contains(range.last) }
                val seg = segmentFor(idx)
                val segCur = segmentMarks[seg] ?: 0
                if (!inProtected && !alreadyOccupied && segCur < 6) {
                    edits.add(Triple(idx, w.length, marker + w + marker))
                    occupied.add(range)
                    markCount[w] = count + 1
                    count += 1
                    segmentMarks[seg] = segCur + 1
                    if (count >= 2) break
                }
                searchFrom = idx + 1
            }
        }

        var result = text
        for ((pos, wlen, replacement) in edits.sortedByDescending { it.first }) {
            result = result.substring(0, pos) + replacement + result.substring(pos + wlen)
        }
        return result
    }

    /** 代码规则直标：不依赖模型清单，直接扫文本上色。最朴素实现，只用 findAll + 倒序插入。 */
    fun ruleBasedMarkers(text: String): String {
        data class Hit(val start: Int, val endExclusive: Int, val open: String, val close: String)
        val patterns = listOf(
            Triple(Regex("[\\u4e00-\\u9fa5]{1,4}(地平|洛尔|卡因|霉素|西林|沙坦|普利|嗪|醇|胺|酮|唑|他汀|肝素)"), "**", "**"),
            Triple(Regex("(α\\d?|β\\d?|γ|δ|M\\d?|N\\d?|D\\d|5-HT\\d?|AT\\d|NCC2?|ENaC|Na\\+|K\\+|Ca2\\+|Cl-|H\\+|ATP酶|ACEI?|ARB)"), "__", "__"),
            Triple(Regex("(抑制|阻断|激动|拮抗|开放|失活|内流|外流|再摄取)([\\u4e00-\\u9fa5]{1,6})"), "__", "__"),
            Triple(Regex("(首选|禁用|不宜|优于|不可|区别|相反|早期|长期|易混|常考|易错)"), "~~", "~~")
        )
        val hits = mutableListOf<Hit>()
        for ((re, open, close) in patterns) {
            for (m in re.findAll(text)) {
                if (hits.any { m.range.first < it.endExclusive && it.start < m.range.last + 1 }) continue
                hits.add(Hit(m.range.first, m.range.last + 1, open, close))
                if (hits.size >= 60) break
            }
        }
        if (hits.isEmpty()) return text
        val sb = StringBuilder(text)
        for (h in hits.sortedByDescending { it.start }) {
            sb.insert(h.endExclusive, h.close)
            sb.insert(h.start, h.open)
        }
        return sb.toString()
    }
}