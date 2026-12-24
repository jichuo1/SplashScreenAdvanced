package com.SplashScreenAdvanced.xposedmodule.utils.update

/** GitHub Release Markdown 有界纯文本预处理（控制字符过滤、安全截断与围栏闭合补齐）。 */
internal object ReleaseNotesSourcePolicy {
    internal const val MAX_MARKDOWN_LENGTH = 32 * 1024
    private const val MIN_LIMIT_LENGTH = 64

    data class Result(val markdown: String, val truncated: Boolean)
    private data class Fence(val character: Char, val length: Int, val hasTrailingContent: Boolean)

    fun prepare(raw: String, maxLength: Int = MAX_MARKDOWN_LENGTH): Result {
        require(maxLength >= MIN_LIMIT_LENGTH)
        val normalized = stripUnsafeControls(raw.replace("\r\n", "\n").replace('\r', '\n')).trim()
        if (normalized.length <= maxLength) return Result(normalized, truncated = false)

        var end = maxLength
        if (end < normalized.length && Character.isHighSurrogate(normalized[end - 1]) && Character.isLowSurrogate(normalized[end])) end--
        val floor = maxLength * 3 / 4
        val para = normalized.lastIndexOf("\n\n", startIndex = end - 1)
        val line = normalized.lastIndexOf('\n', startIndex = end - 1)
        end = when { para >= floor -> para; line >= floor -> line; else -> end }

        val clipped = normalized.substring(0, end).trimEnd()
        val closingFence = findOpenFenceClosingMarker(clipped)
        return Result(if (closingFence != null) "$clipped\n$closingFence" else clipped, truncated = true)
    }

    private fun stripUnsafeControls(value: String): String = buildString(value.length) {
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                Character.isHighSurrogate(c) -> {
                    val next = value.getOrNull(i + 1)
                    if (next != null && Character.isLowSurrogate(next)) { append(c).append(next); i += 2; continue }
                }
                Character.isLowSurrogate(c) -> Unit
                c == '\n' || c == '\t' || !Character.isISOControl(c) -> append(c)
            }
            i++
        }
    }

    private fun findOpenFenceClosingMarker(markdown: String): String? {
        var open: Fence? = null
        markdown.lineSequence().forEach { line ->
            val indent = line.takeWhile { it == ' ' }.length
            if (indent > 3) return@forEach
            val t = line.substring(indent)
            val ch = t.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return@forEach
            val len = t.takeWhile { it == ch }.length
            if (len < 3) return@forEach
            val m = Fence(ch, len, t.drop(len).isNotBlank())
            val cur = open
            open = when {
                cur == null -> m
                cur.character == m.character && m.length >= cur.length && !m.hasTrailingContent -> null
                else -> cur
            }
        }
        return open?.let { it.character.toString().repeat(it.length) }
    }
}
