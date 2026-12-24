package com.SplashScreenAdvanced.xposedmodule.utils.update

import java.net.URI

/** Release notes 有界 Markdown 子集解析器（原生 View 排版）。 */
internal object ReleaseNotesMarkdown {
    enum class Kind { PARAGRAPH, HEADING, LIST, QUOTE, CODE, RULE, TABLE }
    enum class Style { BOLD, ITALIC, STRIKE, CODE, LINK }
    data class Range(val start: Int, val end: Int, val style: Style, val destination: String? = null)
    data class Inline(val text: String, val ranges: List<Range> = emptyList())
    data class Block(
        val kind: Kind,
        val content: Inline = Inline(""),
        val level: Int = 0,
        val centered: Boolean = false,
        val rows: List<List<Inline>> = emptyList(),
    )

    private val centerDiv = Regex("<div\\s+align=[\"']center[\"']\\s*>", RegexOption.IGNORE_CASE)
    private val trailingHashes = Regex("\\s+#+\\s*$")
    private val taskPrefix = Regex("^\\[([ xX])]\\s+")
    private val tableDash = Regex(":?-{3,}:?")
    private val escapable = "\\`*_{}[]()#+-.!|>~".toSet()
    private val emphasisMarkers = listOf("***", "___", "**", "__", "~~", "*", "_")
    private val fence = Regex("^ {0,3}(`{3,}|~{3,})")
    private val heading = Regex("^ {0,3}(#{1,6})\\s+(.+)$")
    private val list = Regex("^(\\s*)([-+*]|\\d+[.)])\\s+(.+)$")
    private val alertMarker = Regex("\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]")

    fun parse(source: String): List<Block> {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').lines()
        val blocks = mutableListOf<Block>()
        var centered = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            val fenceMatch = fence.find(line)
            val headMatch = heading.find(line)
            val listMatch = list.find(line)
            when {
                trimmed.isEmpty() -> i++
                trimmed.matches(centerDiv) -> { centered = true; i++ }
                trimmed.equals("</div>", true) -> { centered = false; i++ }
                trimmed.equals("<details>", true) || trimmed.equals("</details>", true) -> i++
                trimmed.startsWith("<summary>", true) -> {
                    val stripped = trimmed.drop(9).let { body ->
                        if (body.endsWith("</summary>", true)) body.dropLast(10) else body
                    }
                    blocks += Block(Kind.HEADING, inline(stripped), 3); i++
                }
                fenceMatch != null -> {
                    val marker = fenceMatch.groupValues[1]
                    val code = mutableListOf<String>(); i++
                    while (i < lines.size && !closesFence(lines[i], marker)) code += lines[i++]
                    if (i < lines.size) i++
                    blocks += Block(Kind.CODE, Inline(code.joinToString("\n")))
                }
                i + 1 < lines.size && line.contains('|') && tableSeparator(lines[i + 1]) -> {
                    val rows = mutableListOf(tableCells(line).map(::inline)); i += 2
                    while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) rows += tableCells(lines[i++]).map(::inline)
                    blocks += Block(Kind.TABLE, rows = rows)
                }
                headMatch != null -> {
                    blocks += Block(Kind.HEADING, inline(headMatch.groupValues[2].replace(trailingHashes, "")), headMatch.groupValues[1].length, centered); i++
                }
                isRule(trimmed) -> { blocks += Block(Kind.RULE); i++ }
                listMatch != null -> {
                    val marker = listMatch.groupValues[2]
                    var content = listMatch.groupValues[3]
                    val task = taskPrefix.find(content)
                    val prefix = when {
                        task != null -> if (task.groupValues[1].equals("x", true)) "☑ " else "☐ "
                        marker.first().isDigit() -> marker.trimEnd(')', '.') + ". "
                        else -> "• "
                    }
                    if (task != null) content = content.drop(task.value.length)
                    blocks += Block(Kind.LIST, inline(prefix + content), listMatch.groupValues[1].length / 2); i++
                }
                trimmed.startsWith('>') -> {
                    val quote = mutableListOf<String>()
                    while (i < lines.size && lines[i].trimStart().startsWith('>')) quote += lines[i++].trimStart().drop(1).trimStart()
                    alertMarker.matchEntire(quote.first())?.groupValues?.get(1)?.let { alert ->
                        quote[0] = "**${if (alert == "TIP") "💡" else "ℹ"} $alert**"
                    }
                    blocks += Block(Kind.QUOTE, inline(quote.joinToString("\n")))
                }
                else -> {
                    val para = mutableListOf(line); i++
                    while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines, i)) para += lines[i++]
                    blocks += Block(Kind.PARAGRAPH, inline(para.joinToString("\n")), centered = centered)
                }
            }
        }
        return blocks
    }

    fun inline(source: String): Inline = parseInline(source, 0)

    private fun parseInline(source: String, depth: Int): Inline {
        if (depth >= 12) return Inline(source)
        val out = StringBuilder()
        val ranges = mutableListOf<Range>()
        fun append(v: Inline) {
            val off = out.length; out.append(v.text)
            ranges += v.ranges.map { it.copy(start = it.start + off, end = it.end + off) }
        }
        var i = 0
        while (i < source.length) {
            if (source[i] == '\\' && source.getOrNull(i + 1) in escapable) { out.append(source[i + 1]); i += 2; continue }
            var ticks = 0
            while (source.getOrNull(i + ticks) == '`') ticks++
            if (ticks > 0) {
                val m = "`".repeat(ticks); val end = source.indexOf(m, i + ticks)
                if (end >= 0) {
                    val s = out.length; out.append(source, i + ticks, end); ranges += Range(s, out.length, Style.CODE); i = end + ticks; continue
                }
                out.append(m); i += ticks; continue
            }
            val img = source.startsWith("![", i)
            if (source[i] == '[' || img) {
                val ls = i + if (img) 2 else 1
                val le = source.indexOf("](", ls)
                val ue = if (le >= 0) linkEnd(source, le + 2) else -1
                if (ue >= 0) {
                    val s = out.length; append(parseInline(source.substring(ls, le), depth + 1))
                    safeLink(source.substring(le + 2, ue))?.takeIf { !img }?.let { ranges += Range(s, out.length, Style.LINK, it) }
                    i = ue + 1; continue
                }
            }
            val em = emphasisMarkers.firstOrNull { source.startsWith(it, i) && !(it == "_" && source.getOrNull(i - 1)?.isLetterOrDigit() == true) }
            if (em != null) {
                val end = emphasisEnd(source, em, i + em.length)
                if (end > i + em.length && !source[i + em.length].isWhitespace()) {
                    val s = out.length; append(parseInline(source.substring(i + em.length, end), depth + 1))
                    ranges += Range(s, out.length, when (em) { "***", "___", "**", "__" -> Style.BOLD; "~~" -> Style.STRIKE; else -> Style.ITALIC })
                    if (em.length == 3) ranges += Range(s, out.length, Style.ITALIC)
                    i = end + em.length; continue
                }
            }
            if (source[i] == '<') {
                val end = source.indexOf('>', i + 1)
                if (end >= 0) {
                    val tag = source.substring(i + 1, end)
                    safeLink(tag)?.let { dest ->
                        val s = out.length; out.append(tag); ranges += Range(s, out.length, Style.LINK, dest); i = end + 1; continue
                    }
                    if (tag.lowercase() in setOf("sub", "/sub", "br", "br/", "br /")) {
                        if (tag.startsWith("br", true)) out.append('\n'); i = end + 1; continue
                    }
                }
            }
            out.append(source[i++])
        }
        return Inline(out.toString(), ranges.filter { it.end > it.start })
    }

    internal fun safeLink(value: String): String? {
        val candidate = value.trim().removeSurrounding("<", ">")
        return runCatching {
            val uri = URI(candidate)
            candidate.takeIf { uri.scheme?.lowercase() in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null }
        }.getOrNull()
    }

    private fun linkEnd(value: String, start: Int): Int {
        var depth = 0; var escaped = false
        for (i in start until value.length) {
            val c = value[i]
            if (!escaped) when (c) { '(' -> depth++; ')' -> if (depth == 0) return i else depth-- }
            escaped = !escaped && c == '\\'
        }
        return -1
    }

    private fun emphasisEnd(value: String, marker: String, start: Int): Int {
        var i = start
        while (i < value.length) {
            if (value[i] == '\\') { i += 2; continue }
            if (value[i] != marker.first()) { i++; continue }
            var count = 1
            while (value.getOrNull(i + count) == marker.first()) count++
            val end = i + count - marker.length
            val inWord = marker.first() == '_' && value.getOrNull(i - 1)?.isLetterOrDigit() == true && value.getOrNull(i + count)?.isLetterOrDigit() == true
            if (count >= marker.length && !(marker.length == 1 && count == 2) && !inWord && value.getOrNull(end - 1)?.isWhitespace() == false) return end
            i += count
        }
        return -1
    }

    private fun tableCells(line: String): List<String> {
        val cells = mutableListOf<String>(); val cell = StringBuilder(); var code = false; var esc = false
        line.trim().removePrefix("|").removeSuffix("|").forEach { c ->
            if (c == '`' && !esc) code = !code
            if (c == '|' && !code && !esc) { cells += cell.toString().trim(); cell.clear() } else cell.append(c)
            esc = !esc && c == '\\'
        }
        return cells.also { it += cell.toString().trim() }
    }

    private fun tableSeparator(line: String) = tableCells(line).let { it.size >= 2 && it.all(tableDash::matches) }
    private fun closesFence(line: String, marker: String) = line.trim().let { it.length >= marker.length && it.all { c -> c == marker.first() } }
    private fun startsBlock(lines: List<String>, idx: Int): Boolean {
        val line = lines[idx]
        return heading.containsMatchIn(line) || list.containsMatchIn(line) || fence.containsMatchIn(line) ||
            isRule(line.trim()) || line.trimStart().startsWith('>') || line.trimStart().startsWith('<') ||
            (idx + 1 < lines.size && line.contains('|') && tableSeparator(lines[idx + 1]))
    }
    private fun isRule(value: String): Boolean {
        val m = value.firstOrNull() ?: return false
        return m in "-*_" && value.count { it == m } >= 3 && value.all { it == m || it.isWhitespace() }
    }
}
