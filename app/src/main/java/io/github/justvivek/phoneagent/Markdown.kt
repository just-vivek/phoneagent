// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Renders the Markdown Claude writes: paragraphs, headings, bullet and numbered
 * lists, code blocks, tables, and **bold** / *italic* / `code` / [links] inline.
 * Re-parsed on every change, so half-written replies render as they stream in.
 */
@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier) {
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (block in parseBlocks(markdown)) {
                when (block) {
                    is MdBlock.Para -> Text(inlineMd(block.text, codeBg), style = MaterialTheme.typography.bodyLarge)
                    is MdBlock.Heading -> Text(
                        inlineMd(block.text, codeBg),
                        style = if (block.level <= 2) MaterialTheme.typography.titleMedium
                        else MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    is MdBlock.Bullet -> ListRow("•", block.text, block.indent, codeBg)
                    is MdBlock.Numbered -> ListRow("${block.num}.", block.text, block.indent, codeBg)
                    is MdBlock.Code -> MonoBlock(block.text, codeBg)
                    is MdBlock.Table -> MonoBlock(block.text, codeBg)
                }
            }
        }
    }
}

@Composable
private fun ListRow(marker: String, text: String, indent: Int, codeBg: Color) {
    Row(Modifier.padding(start = (indent * 16).dp)) {
        Text("$marker ", style = MaterialTheme.typography.bodyLarge)
        Text(inlineMd(text, codeBg), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun MonoBlock(text: String, background: Color) {
    Surface(color = background, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            text,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            softWrap = false,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(10.dp),
        )
    }
}

private sealed class MdBlock {
    data class Para(val text: String) : MdBlock()
    data class Heading(val text: String, val level: Int) : MdBlock()
    data class Bullet(val text: String, val indent: Int) : MdBlock()
    data class Numbered(val num: String, val text: String, val indent: Int) : MdBlock()
    data class Code(val text: String) : MdBlock()
    data class Table(val text: String) : MdBlock()
}

private val headingRe = Regex("^(#{1,6})\\s+(.*)")
private val bulletRe = Regex("^[-*+]\\s+(.*)")
private val numberedRe = Regex("^(\\d+)[.)]\\s+(.*)")
private val tableSeparatorRe = Regex("^\\|?[\\s:|-]+\\|?$")

private fun parseBlocks(md: String): List<MdBlock> {
    val out = mutableListOf<MdBlock>()
    val lines = md.lines()
    val para = StringBuilder()
    fun flushPara() {
        if (para.isNotBlank()) out.add(MdBlock.Para(para.toString().trim()))
        para.clear()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val t = line.trimStart()
        val indent = (line.length - t.length) / 2
        when {
            t.startsWith("```") -> {
                flushPara()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    code.appendLine(lines[i])
                    i++
                }
                out.add(MdBlock.Code(code.toString().trimEnd()))
            }
            t.startsWith("|") -> {
                flushPara()
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].trimStart().startsWith("|")) {
                    val row = lines[i].trim()
                    if (!tableSeparatorRe.matches(row)) {
                        rows.add(row.trim('|').split('|').map { it.trim().replace("**", "").replace("`", "") })
                    }
                    i++
                }
                out.add(MdBlock.Table(formatTable(rows)))
                continue
            }
            headingRe.matches(t) -> {
                flushPara()
                val m = headingRe.find(t)!!
                out.add(MdBlock.Heading(m.groupValues[2], m.groupValues[1].length))
            }
            bulletRe.matches(t) -> {
                flushPara()
                out.add(MdBlock.Bullet(bulletRe.find(t)!!.groupValues[1], indent))
            }
            numberedRe.matches(t) -> {
                flushPara()
                val m = numberedRe.find(t)!!
                out.add(MdBlock.Numbered(m.groupValues[1], m.groupValues[2], indent))
            }
            t.isEmpty() -> flushPara()
            else -> {
                if (para.isNotEmpty()) para.append('\n')
                para.append(line.trim())
            }
        }
        i++
    }
    flushPara()
    return out
}

/** Lines up table columns for a monospace font. */
private fun formatTable(rows: List<List<String>>): String {
    if (rows.isEmpty()) return ""
    val cols = rows.maxOf { it.size }
    val widths = (0 until cols).map { c -> rows.maxOf { it.getOrElse(c) { "" }.length } }
    return rows.joinToString("\n") { row ->
        (0 until cols).joinToString("  ") { c -> row.getOrElse(c) { "" }.padEnd(widths[c]) }.trimEnd()
    }
}

private fun inlineMd(s: String, codeBg: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < s.length) {
        // **bold**
        if (s.startsWith("**", i)) {
            val end = s.indexOf("**", i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(inlineMd(s.substring(i + 2, end), codeBg)) }
                i = end + 2
                continue
            }
        }
        // `code`
        if (s[i] == '`') {
            val end = s.indexOf('`', i + 1)
            if (end > i + 1) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
                    append(s.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        // *italic* or _italic_ (but not snake_case words or a lone *)
        if ((s[i] == '*' || s[i] == '_') && i + 1 < s.length && !s[i + 1].isWhitespace()) {
            val c = s[i]
            val insideWord = c == '_' && i > 0 && s[i - 1].isLetterOrDigit()
            val end = s.indexOf(c, i + 1)
            if (!insideWord && end > i + 1 && !s[end - 1].isWhitespace()) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(inlineMd(s.substring(i + 1, end), codeBg)) }
                i = end + 1
                continue
            }
        }
        // [text](url): show the text
        if (s[i] == '[') {
            val mid = s.indexOf("](", i)
            val end = if (mid > i) s.indexOf(')', mid) else -1
            if (mid > i && end > mid) {
                withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) { append(s.substring(i + 1, mid)) }
                i = end + 1
                continue
            }
        }
        append(s[i])
        i++
    }
}
