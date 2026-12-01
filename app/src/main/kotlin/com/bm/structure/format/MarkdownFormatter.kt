package com.bm.structure.format

/** 把结构结果渲染成 Markdown：每页一个二级标题，下面按阅读顺序逐行输出文本。 */
object MarkdownFormatter {

    fun format(doc: PdfStructure): String = buildString {
        append("# ").append(escapeInline(doc.fileName)).append("\n\n")
        append("> 页数：").append(doc.pageCount)
            .append(" · 文本行：").append(doc.lineCount)
            .append(" · 字符数：").append(doc.charCount)
            .append(" · 耗时：").append(doc.costMs).append(" ms\n\n")

        doc.pages.forEach { page ->
            append("## 第 ").append(page.page).append(" 页\n\n")
            // PP-Structure 自带版面与表格还原，直接用它生成的 Markdown，避免二次推导破坏表格
            if (!page.markdown.isNullOrBlank()) {
                append(page.markdown.trimEnd()).append("\n\n")
                return@forEach
            }
            if (page.lines.isEmpty()) {
                append("（本页未提取到文字）\n\n")
            } else {
                var prevWasTable = false
                page.lines.forEach { line ->
                    if (!line.cells.isNullOrEmpty()) {
                        append("| ").append(line.cells.joinToString(" | ") { escapeCell(it) }).append(" |\n")
                        // 表格首行后面补分隔行，Markdown 才会把它渲染成表格
                        if (!prevWasTable) {
                            append("| ").append(line.cells.indices.joinToString(" | ") { "---" }).append(" |\n")
                        }
                        prevWasTable = true
                    } else {
                        val level = line.headingLevel
                        append(
                            if (level == null) escapeLine(line.text)
                            else "#".repeat(if (level >= 3) 4 else 3) + " " + escapeInline(line.text.trim()),
                        ).append("\n")
                        prevWasTable = false
                    }
                }
                append("\n")
            }
        }
    }

    /** 行首的 Markdown 结构标记加反斜杠，避免正文被当成标题 / 列表 / 引用。 */
    private fun escapeLine(text: String): String {
        val t = text.trimEnd()
        if (t.isEmpty()) return ""
        val marker = when {
            LEADING_HEADING.containsMatchIn(t) -> true
            LEADING_QUOTE.containsMatchIn(t) -> true
            LEADING_LIST.containsMatchIn(t) -> true
            LEADING_ORDERED.containsMatchIn(t) -> true
            else -> false
        }
        return if (marker) "\\$t" else t
    }

    private fun escapeInline(text: String): String =
        text.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")

    private fun escapeCell(text: String): String =
        escapeInline(text.replace(Regex("\\s+"), " ").trim()).replace("|", "\\|")

    private val LEADING_HEADING = Regex("^#{1,6}\\s")
    private val LEADING_QUOTE = Regex("^>\\s?")
    private val LEADING_LIST = Regex("^[-*+]\\s")
    private val LEADING_ORDERED = Regex("^\\d+\\.\\s")
}
